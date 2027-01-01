import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.internal.storage.pack.BinaryDelta;
import org.teavm.jso.JSExport;

public class RawProbe {
    @JSExport
    public static String rawId() {
        byte[] raw = new byte[20];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) i;
        return ObjectId.fromRaw(raw).name();
    }
    @JSExport
    public static int delta() {
        byte[] result = BinaryDelta.apply(new byte[]{1, 2, 3}, new byte[]{3, 4, (byte) 0x90, 3, 1, 42});
        if (result.length != 4 || result[0] != 1 || result[1] != 2 || result[2] != 3) throw new AssertionError();
        return result[3];
    }
    public static void main(String[] args) {}
}
