import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class JGitTest {
    @Test void diff() {
        assertEquals("[[1,2,1,2]]", GitText.diff("a\nb\n", "a\nc\n"));
    }

    @Test void merge() throws Exception {
        assertEquals("x\nb\nz\n", GitText.merge("a\nb\nc\n", "x\nb\nc\n", "a\nb\nz\n"));
        assertNull(GitText.merge("a", "x", "z"));
    }

    @Test void repository() throws Exception {
        assertEquals("ccb39635e68548774ad3dfd8e2b0f03333eb9247 f96b1ece8e001f6f5ebce9e7acc14d922f4b3eb6",
                GitText.repository());
    }

    @Test void history() throws Exception {
        String one = GitText.append("", "ä🌍", "first", 1700000000);
        String two = GitText.append(one, "two", "second", 1700000001);
        assertEquals("two", GitText.readRevision(two,0));
        assertEquals("ä🌍", GitText.readRevision(two,1));
        assertNull(GitText.readRevision(two,2));
        assertThrows(java.io.IOException.class, () -> GitText.readRevision(two.replace("dHdv","eHdv"),0));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/reference.snapshot"),two);
    }
}
