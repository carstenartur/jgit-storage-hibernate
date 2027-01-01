import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription;
import org.eclipse.jgit.internal.storage.dfs.InMemoryRepository;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

/** Small linear histories. Each record contains raw Git objects in blob/tree/commit order. */
final class Snapshots {
    private static final String HEAD = "refs/heads/main";
    private static final String FILE = "document.txt";
    private static final String VERSION = "JGT1";
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final int[] TYPES = {Constants.OBJ_BLOB, Constants.OBJ_TREE, Constants.OBJ_COMMIT};

    private static InMemoryRepository open() {
        return new InMemoryRepository(new DfsRepositoryDescription("documents"));
    }

    private static void point(Repository repo, ObjectId id, ObjectId old) throws IOException {
        var ref = repo.updateRef(HEAD);
        ref.setExpectedOldObjectId(old == null ? ObjectId.zeroId() : old);
        ref.setNewObjectId(id);
        var status = ref.update();
        if (status != RefUpdate.Result.NEW && status != RefUpdate.Result.FAST_FORWARD)
            throw new IOException("Unexpected ref update " + status);
    }

    static String append(String previous, String text, String message, int seconds) throws IOException {
        try (var repo = open(); var out = repo.newObjectInserter()) {
            var parent = previous.isEmpty() ? null : restore(repo, previous);
            var blob = out.insert(Constants.OBJ_BLOB, text.getBytes(UTF_8));
            var tree = new TreeFormatter();
            tree.append(FILE, FileMode.REGULAR_FILE, blob);
            var treeId = out.insert(tree);
            var commit = new CommitBuilder();
            var who = new PersonIdent("Browser", "local@example.org", Instant.ofEpochSecond(seconds), ZoneOffset.UTC);
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage(message);
            if (parent != null) commit.setParentId(parent);
            commit.setTreeId(treeId);
            var id = out.insert(commit);
            out.flush();
            point(repo, id, parent);
            var result = new StringBuilder(parent == null ? VERSION : previous);
            result.append('\n').append(id.name());
            for (var object : new ObjectId[]{blob, treeId, id}) {
                result.append(':').append(Base64.getEncoder().encodeToString(repo.open(object).getBytes()));
            }
            if (result.length() > LIMIT) throw new IOException("Snapshot too large");
            return result.toString();
        }
    }

    private static ObjectId restore(Repository repo, String data) throws IOException {
        if (data.length() > LIMIT || !data.startsWith(VERSION + "\n")) throw new IOException("Invalid snapshot");
        ObjectId parent = null;
        try (var out = repo.newObjectInserter(); var walk = new RevWalk(repo)) {
            for (var record : data.substring(VERSION.length()+1).split("\n",-1)) {
                var fields = record.split(":",-1);
                if (fields.length != 4) throw new IOException("Invalid record");
                var ids = new ObjectId[3];
                for (int i = 0; i < 3; i++)
                    ids[i] = out.insert(TYPES[i], Base64.getDecoder().decode(fields[i+1]));
                if (!ids[2].name().equals(fields[0])) throw new IOException("Invalid commit ID");
                out.flush();
                var commit = walk.parseCommit(ids[2]);
                if (!commit.getTree().equals(ids[1]) || commit.getParentCount() != (parent == null ? 0 : 1)
                        || (parent != null && !commit.getParent(0).equals(parent)))
                    throw new IOException("Invalid history");
                try (var tree = TreeWalk.forPath(repo, FILE, commit.getTree())) {
                    if (tree == null || !tree.getObjectId(0).equals(ids[0])) throw new IOException("Invalid blob");
                }
                parent = ids[2];
            }
        }
        point(repo, parent, null);
        return parent;
    }

    static String read(String data, int back) throws IOException {
        try (var repo = open(); var walk = new RevWalk(repo)) {
            restore(repo, data);
            walk.markStart(walk.parseCommit(repo.resolve(HEAD)));
            for (var commit : walk) {
                if (back-- == 0) {
                    try (var tree = TreeWalk.forPath(repo, FILE, commit.getTree())) {
                        return new String(repo.open(tree.getObjectId(0)).getBytes(), UTF_8);
                    }
                }
            }
            return null;
        }
    }
}
