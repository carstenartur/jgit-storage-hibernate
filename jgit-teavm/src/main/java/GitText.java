import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.eclipse.jgit.diff.HistogramDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.merge.MergeAlgorithm;
import org.teavm.jso.JSExport;

public final class GitText {
    private GitText() {}

    private static RawText lines(String text) {
        return new RawText(text.getBytes(UTF_8));
    }

    @JSExport
    public static String diff(String before, String after) {
        var edits = new HistogramDiff().diff(RawTextComparator.DEFAULT, lines(before), lines(after));
        var result = new StringBuilder("[");
        for (var edit : edits) {
            if (result.length() > 1) result.append(',');
            result.append('[').append(edit.getBeginA()).append(',').append(edit.getEndA())
                  .append(',').append(edit.getBeginB()).append(',').append(edit.getEndB()).append(']');
        }
        return result.append(']').toString();
    }

    @JSExport
    public static String merge(String base, String ours, String theirs) throws IOException {
        if (base.equals(ours)) return theirs;
        if (base.equals(theirs)) return ours;
        var result = new MergeAlgorithm().merge(RawTextComparator.DEFAULT,
                lines(base), lines(ours), lines(theirs));
        if (result.containsConflicts()) return null;
        var out = new ByteArrayOutputStream();
        for (var chunk : result) {
            var text = result.getSequences().get(chunk.getSequenceIndex());
            for (int i = chunk.getBegin(); i < chunk.getEnd(); i++) {
                text.writeLine(out, i);
                if (i + 1 < text.size() || !text.isMissingNewlineAtEnd()) out.write('\n');
            }
        }
        return new String(out.toByteArray(), UTF_8);
    }

    @JSExport
    public static String normalizeId(String hex) {
        if (hex.length() != 40 || !hex.matches("[0-9a-fA-F]+")) return null;
        return org.eclipse.jgit.lib.ObjectId.fromString(hex.getBytes(UTF_8), 0).name();
    }

    @JSExport
    public static String rawId() { return RawProbe.rawId(); }

    @JSExport
    public static int delta() { return RawProbe.delta(); }

    @JSExport
    public static String repository() throws Exception { return Scenario.run(); }
    @JSExport
    public static String append(String previous, String text, String message, int seconds) throws IOException {
        return Snapshots.append(previous, text, message, seconds);
    }
    @JSExport
    public static String readRevision(String data, int back) throws IOException {
        return Snapshots.read(data, back);
    }
    public static void main(String[] args) {}

    @JSExport
    public static String dfs(String identity, String catalog, String op, String ref, String source,
                             String path, String text, String message, int seconds) throws IOException {
        try (var repo = new OpfsRepository(identity,new OpfsRepository.Browser(),catalog)) {
            var result = repo.execute(op,ref,source,path,text,message,seconds);
            String next = repo.catalog();
            return next.length() + ":" + next + result;
        }
    }
}
