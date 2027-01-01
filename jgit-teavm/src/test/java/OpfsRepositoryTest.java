import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpfsRepositoryTest {
    @TempDir Path dir;
    private String catalog = "";
    private final OpfsRepository.Blocks files = new OpfsRepository.Blocks() {
        public double size(String name) {
            var f = dir.resolve(name).toFile();
            return f.exists() ? f.length() : -1;
        }
        public void append(String file,byte[] bytes) throws IOException {
            assertTrue(bytes.length <= OpfsRepository.BLOCK);
            Files.write(dir.resolve(file), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        public byte[] read(String file,double position,int size) throws IOException {
            assertTrue(size <= OpfsRepository.BLOCK);
            try (var in = new RandomAccessFile(dir.resolve(file).toFile(),"r")) {
                in.seek((long)position);
                byte[] result = new byte[size];
                in.readFully(result);
                return result;
            }
        }
    };
    private String call(String op,String ref,String source,String text) throws IOException {
        try (var repo = new OpfsRepository(UUID.randomUUID().toString(),files,catalog)) {
            var result = repo.execute(op,ref,source,"architecture.taxdsl",text,"change",1700000000);
            catalog = repo.catalog();
            return result;
        }
    }
    @Test void reopenAndDiverge() throws IOException {
        String main = "refs/heads/main", draft = "refs/heads/draft/a";
        String base = call("commit",main,"","first");
        assertEquals(base,call("create",draft,main,""));
        assertEquals(base,call("create","refs/tags/base",main,""));
        String draftId = call("commit",draft,base,"changed");
        var tag = call("annotate","refs/tags/review",draft,"");
        assertNotEquals(draftId,tag);
        call("commit",main,base,"published");
        assertThrows(IOException.class,()->call("commit",main,base,"stale"));
        assertEquals("published",call("read",main,"",""));
        assertEquals("changed",call("read",draft,"",""));
        assertEquals("first",call("read","refs/tags/base","",""));
        assertEquals("changed",call("read","refs/tags/review","",""));
    }
    @Test void missingIndexFailsClosed() throws IOException {
        call("commit","refs/heads/main","","initial");
        try (var files = Files.list(dir)) {
            Files.delete(files.filter(p -> p.toString().endsWith(".idx")).findFirst().orElseThrow());
        }
        assertThrows(IOException.class,()->call("read","refs/heads/main","",""));
    }
}
