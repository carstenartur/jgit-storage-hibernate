import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.*;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import org.eclipse.jgit.internal.storage.dfs.*;
import org.eclipse.jgit.internal.storage.pack.PackExt;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.RefList;
import org.teavm.jso.JSBody;

/** One synchronous DFS transaction. The worker publishes the catalog after flushing data. */
public final class OpfsRepository extends DfsRepository {
    static final int BLOCK = 65536;
    interface Blocks {
        byte[] read(String file, double position, int length) throws IOException;
        void append(String file, byte[] data) throws IOException;
        double size(String file);
    }
    static final class Browser implements Blocks {
        @JSBody(params={"file","position","length"}, script="return self.blocks.read(file,position,length);")
        private static native byte[] readBlock(String file, double position, int length);
        @JSBody(params={"file","data"}, script="self.blocks.append(file,new Int8Array(data));")
        private static native void appendBlock(String file, byte[] data);
        @JSBody(params={"file"}, script="return self.blocks.size(file);")
        private static native double fileSize(String file);
        public byte[] read(String file,double position,int length) { return readBlock(file,position,length); }
        public void append(String file,byte[] data) { appendBlock(file,data); }
        public double size(String file) { return fileSize(file); }
    }

    private static final class Builder extends DfsRepositoryBuilder<Builder,OpfsRepository> {
        @Override public OpfsRepository build() { throw new UnsupportedOperationException(); }
    }
    private final Blocks blocks;
    private final Packs objects;
    private final Names names;
    private final List<DfsPackDescription> packs = new ArrayList<>();
    private final Map<String,Ref> refs = new TreeMap<>();
    private int sequence;

    OpfsRepository(String identity, Blocks blocks, String catalog) throws IOException {
        super(new Builder().setRepositoryDescription(new DfsRepositoryDescription(identity)));
        this.blocks = blocks;
        objects = new Packs();
        names = new Names();
        if (catalog.isEmpty()) return;
        String[] rows = catalog.split("\n");
        sequence = Integer.parseInt(rows[0]);
        for (int i = 1; i < rows.length; i++) {
            String[] part = rows[i].split(" ");
            if (part[0].equals("P")) {
                var pack = new DfsPackDescription(getDescription(), part[1], DfsObjDatabase.PackSource.INSERT);
                pack.setObjectCount(Long.parseLong(part[2]));
                pack.setIndexVersion(Integer.parseInt(part[3]));
                for (var ext : new PackExt[]{PackExt.PACK, PackExt.INDEX}) {
                    long size = (long)blocks.size(pack.getFileName(ext));
                    if (size <= 0) throw new IOException("Missing pack component");
                    pack.addFileExt(ext);
                    pack.setFileSize(ext,size);
                    pack.setBlockSize(ext,BLOCK);
                }
                packs.add(pack);
            } else if (part[0].equals("R")) {
                refs.put(part[1],new ObjectIdRef.Unpeeled(Ref.Storage.PACKED,part[1],ObjectId.fromString(part[2])));
            } else throw new IOException("Unknown catalog record");
        }
    }

    String catalog() {
        var result = new StringBuilder().append(sequence);
        for (var pack : packs) {
            String file = pack.getFileName(PackExt.PACK);
            result.append("\nP ").append(file,0,file.lastIndexOf('.')).append(' ')
                  .append(pack.getObjectCount()).append(' ').append(pack.getIndexVersion());
        }
        for (var ref : refs.values())
            result.append("\nR ").append(ref.getName()).append(' ').append(ref.getObjectId().name());
        return result.toString();
    }

    @Override public DfsObjDatabase getObjectDatabase() { return objects; }
    @Override public RefDatabase getRefDatabase() { return names; }

    private final class Names extends DfsRefDatabase {
        Names() { super(OpfsRepository.this); }
        @Override public ReflogReader getReflogReader(Ref ref) { return null; }
        @Override protected RefCache scanAllRefs() {
            var list = new RefList.Builder<Ref>();
            for (var ref : refs.values()) list.add(ref);
            list.sort();
            return new RefCache(list.toRefList(), RefList.emptyList());
        }
        private boolean matches(Ref old) {
            var current = refs.get(old.getName());
            return Objects.equals(current == null ? null : current.getObjectId(),old.getObjectId());
        }
        @Override protected boolean compareAndPut(Ref old, Ref next) {
            if (next.isSymbolic() || !matches(old)) return false;
            refs.put(next.getName(),next);
            return true;
        }
        @Override protected boolean compareAndRemove(Ref old) {
            return matches(old) && refs.remove(old.getName()) != null;
        }
    }

    private final class Packs extends DfsObjDatabase {
        Packs() { super(OpfsRepository.this,new DfsReaderOptions()); }
        @Override public long getApproximateObjectCount() {
            long n = 0;
            for (var pack : packs) n += pack.getObjectCount();
            return n;
        }
        @Override protected DfsPackDescription newPack(PackSource source) throws IOException {
            if (source != PackSource.INSERT) throw new IOException("Only inserted packs are supported");
            return new DfsPackDescription(getDescription(),"pack-"+(++sequence),source);
        }
        @Override protected List<DfsPackDescription> listPacks() { return new ArrayList<>(packs); }
        @Override protected void commitPackImpl(Collection<DfsPackDescription> add, Collection<DfsPackDescription> remove) {
            if (remove != null) packs.removeAll(remove);
            packs.addAll(add);
        }
        @Override protected void rollbackPack(Collection<DfsPackDescription> pending) {
            // Unpublished bytes are discarded by the worker on the next open.
        }
        @Override protected ReadableChannel openFile(DfsPackDescription pack, PackExt ext) throws IOException {
            String file = pack.getFileName(ext);
            long length = (long)blocks.size(file);
            if (length < 0) throw new FileNotFoundException(file);
            return new ReadableChannel() {
                long cursor;
                boolean open = true;
                public int blockSize() { return BLOCK; }
                public boolean isOpen() { return open; }
                public void close() { open = false; }
                public long size() { return length; }
                public long position() { return cursor; }
                public void position(long offset) {
                    if (offset < 0) throw new IllegalArgumentException();
                    cursor = offset;
                }
                public void setReadAheadBytes(int bytes) {}
                public int read(ByteBuffer dst) throws IOException {
                    if (!open) throw new IOException("Closed");
                    int n = transfer(file,cursor,length,dst);
                    if (n > 0) cursor += n;
                    return n;
                }
            };
        }
        @Override protected DfsOutputStream writeFile(DfsPackDescription pack, PackExt ext) throws IOException {
            String file = pack.getFileName(ext);
            if (blocks.size(file) >= 0) throw new IOException("Pack is immutable");
            return new DfsOutputStream() {
                final byte[] buffer = new byte[BLOCK];
                int used;
                public int blockSize() { return BLOCK; }
                public void write(byte[] bytes,int off,int len) throws IOException {
                    Objects.checkFromIndexSize(off,len,bytes.length);
                    while (len > 0) {
                        int n = Math.min(BLOCK-used,len);
                        System.arraycopy(bytes,off,buffer,used,n);
                        off += n;
                        used += n;
                        len -= n;
                        if (used == BLOCK) flush();
                    }
                }
                public void flush() throws IOException {
                    if (used == 0) return;
                    blocks.append(file, Arrays.copyOf(buffer,used));
                    used = 0;
                }
                public void close() throws IOException { flush(); }
                public int read(long pos,ByteBuffer dst) throws IOException {
                    flush();
                    return transfer(file,pos,(long)blocks.size(file),dst);
                }
            };
        }
    }

    private int transfer(String file,long pos,long length,ByteBuffer dst) throws IOException {
        if (!dst.hasRemaining()) return 0;
        if (pos >= length) return -1;
        int n = (int)Math.min(Math.min(BLOCK,dst.remaining()),length-pos);
        byte[] data = blocks.read(file,pos,n);
        if (data.length != n) throw new EOFException(file);
        dst.put(data);
        return n;
    }

    private static void validate(String ref) {
        if (!ref.matches("refs/(heads|tags)/[A-Za-z0-9_][A-Za-z0-9_./-]*")
                || !Repository.isValidRefName(ref)) throw new IllegalArgumentException("Invalid ref");
    }
    private ObjectId tip(String name) throws IOException {
        validate(name);
        Ref ref = exactRef(name);
        if (ref == null) throw new IOException("Unknown reference " + name);
        return ref.getObjectId();
    }
    private String publish(String name,ObjectId id,ObjectId previous) throws IOException {
        if (names.isNameConflicting(name)) throw new IOException("Name conflict");
        var update = updateRef(name);
        update.setExpectedOldObjectId(previous == null ? ObjectId.zeroId() : previous);
        update.setNewObjectId(id);
        var status = update.update();
        if (status != RefUpdate.Result.NEW && status != RefUpdate.Result.FAST_FORWARD)
            throw new IOException("Update rejected " + status);
        return id.name();
    }
    private static void checkPath(String path) {
        if (!path.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*")) throw new IllegalArgumentException("Invalid filename");
    }
    String execute(String op,String ref,String source,String path,String text,String message,int seconds) throws IOException {
        if ("list".equals(op)) {
            var result = new StringBuilder();
            for (Ref r : refs.values()) result.append(r.getName()).append(' ').append(r.getObjectId().name()).append('\n');
            return result.toString();
        }
        validate(ref);
        var person = new PersonIdent("Browser","local@example.org",Instant.ofEpochSecond(seconds),ZoneOffset.UTC);
        try (var walk = new RevWalk(this)) {
            if ("read".equals(op)) {
                checkPath(path);
                var commit = walk.parseCommit(tip(ref));
                try (var entry = TreeWalk.forPath(this,path,commit.getTree())) {
                    if (entry == null) throw new FileNotFoundException(path);
                    return new String(open(entry.getObjectId(0)).getBytes(),UTF_8);
                }
            }
            if ("create".equals(op) || "annotate".equals(op)) {
                if (exactRef(ref) != null) throw new IOException("Reference already exists");
                var id = walk.parseCommit(tip(source)).copy();
                if ("annotate".equals(op)) {
                    if (!ref.startsWith(Constants.R_TAGS)) throw new IOException("Expected tag");
                    var tag = new TagBuilder();
                    tag.setObjectId(id,Constants.OBJ_COMMIT);
                    tag.setTag(ref.substring(Constants.R_TAGS.length()));
                    tag.setTagger(person);
                    tag.setMessage(message);
                    try (var out = newObjectInserter()) {
                        id = out.insert(tag);
                        out.flush();
                    }
                }
                return publish(ref,id,null);
            }
            if (!"commit".equals(op) || !ref.startsWith(Constants.R_HEADS)) throw new IOException("Expected branch");
            checkPath(path);
            ObjectId parent = exactRef(ref) == null ? null : tip(ref);
            if (!source.equals(parent == null ? "" : parent.name())) throw new IOException("Stale branch");
            var entries = new TreeMap<String,ObjectId>();
            if (parent != null) {
                try (var tree = new TreeWalk(this)) {
                    tree.addTree(walk.parseCommit(parent).getTree());
                    while (tree.next()) entries.put(tree.getPathString(),tree.getObjectId(0));
                }
            }
            try (var out = newObjectInserter()) {
                entries.put(path,out.insert(Constants.OBJ_BLOB,text.getBytes(UTF_8)));
                var tree = new TreeFormatter();
                for (var entry : entries.entrySet()) tree.append(entry.getKey(),FileMode.REGULAR_FILE,entry.getValue());
                var commit = new CommitBuilder();
                commit.setTreeId(out.insert(tree));
                commit.setAuthor(person);
                commit.setCommitter(person);
                if (parent != null) commit.setParentId(parent);
                commit.setMessage(message);
                var id = out.insert(commit);
                out.flush();
                return publish(ref,id,parent);
            }
        }
    }
}
