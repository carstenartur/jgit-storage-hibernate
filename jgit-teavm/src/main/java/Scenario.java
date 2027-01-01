import static java.nio.charset.StandardCharsets.UTF_8;
import org.eclipse.jgit.internal.storage.dfs.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

public final class Scenario {
    static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }
    public static String run() throws Exception {
        try (var repo = new InMemoryRepository(new DfsRepositoryDescription("test"));
             var out = repo.newObjectInserter(); var walk = new RevWalk(repo)) {
            var blob = out.insert(Constants.OBJ_BLOB, "Hello\n".getBytes(UTF_8));
            assertEquals("e965047ad7c57865823c7d992b1d046ea66edf78", blob.name());
            var tree = new TreeFormatter();
            tree.append("hello.txt", FileMode.REGULAR_FILE, blob);
            var commit = new CommitBuilder();
            commit.setTreeId(out.insert(tree));
            var author = new PersonIdent("Tester", "test@example.org", java.time.Instant.ofEpochSecond(1700000000), java.time.ZoneOffset.UTC);
            commit.setAuthor(author);
            commit.setCommitter(author);
            commit.setMessage("first");
            var first = out.insert(commit);
            commit.setParentId(first);
            commit.setMessage("second");
            var second = out.insert(commit);
            out.flush();
            for (String branch : new String[]{"main", "topic"}) {
                var ref = repo.updateRef("refs/heads/" + branch);
                ref.setNewObjectId(branch.equals("main") ? first : second);
                assertEquals(RefUpdate.Result.NEW, ref.update());
            }
            walk.markStart(walk.parseCommit(repo.resolve("refs/heads/topic")));
            var tip = walk.next();
            assertEquals(second, tip);
            assertEquals(repo.resolve("refs/heads/main"), walk.next());
            if (walk.next() != null) throw new AssertionError();
            try (var entry = TreeWalk.forPath(repo, "hello.txt", tip.getTree())) {
                if (entry == null) throw new AssertionError();
                assertEquals("Hello\n", new String(repo.open(entry.getObjectId(0)).getBytes(), UTF_8));
                return first.name() + " " + second.name();
            }
        }
    }
}
