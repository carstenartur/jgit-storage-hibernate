import java.io.*;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.util.sha1.BrowserDigest;
import org.slf4j.Logger;
import org.slf4j.helpers.NOPLogger;

/** No operation here may suspend or call into user JS while a lock is held. */
public final class Platform {
    // Never ask the stream for another zero-length read after filling a block.
    public static int readNBytes(InputStream in, byte[] bytes, int off, int len) throws IOException {
        java.util.Objects.checkFromIndexSize(off,len,bytes.length);
        int total = 0;
        while (total < len) {
            int n = in.read(bytes,off + total,len - total);
            if (n < 0) break;
            if (n == 0) throw new IOException("No progress while reading pack");
            total += n;
        }
        return total;
    }
    public static final class Timeout extends Exception {
        private static final long serialVersionUID = 1L;
        public Timeout() {}
        public Timeout(String message) { super(message); }
    }
    public static final class Host {
        public static Host getLocalHost() { return new Host(); }
        public String getCanonicalHostName() { return "localhost"; }
        public String getHostName() { return "localhost"; }
    }
    public static final class Log {
        public static Logger getLogger(Class<?> type) { return NOPLogger.NOP_LOGGER; }
        public static Logger getLogger(String name) { return NOPLogger.NOP_LOGGER; }
    }
    public static StoredConfig config() {
        return new StoredConfig() {
            @Override public void load() {}
            @Override public void save() { throw new UnsupportedOperationException(); }
        };
    }
    public static long parseUnsignedLong(String value) {
        if (value.isEmpty() || value.startsWith("-")) throw new NumberFormatException();
        var n = new java.math.BigInteger(value);
        if (n.bitLength() > 64) throw new NumberFormatException();
        return n.longValue();
    }
    public interface Mutex { void lock(); void unlock(); }
    public static final class Lock implements Mutex {
        public boolean isLocked() { return depth > 0; }
        private int depth;
        public Lock() {}
        public Lock(boolean fair) {}
        public void lock() { depth++; }
        public boolean tryLock() { lock(); return true; }
        public void unlock() {
            if (depth == 0) throw new IllegalMonitorStateException();
            depth--;
        }
    }
    public static final class RW {
        private final Lock lock = new Lock();
        public Lock readLock() { return lock; }
        public Lock writeLock() { return lock; }
    }
    public static final class Cells {
        private final Object[] cells;
        public Cells(int size) { cells = new Object[size]; }
        public int length() { return cells.length; }
        public Object get(int index) { return cells[index]; }
        public void set(int index,Object value) { cells[index] = value; }
        public boolean compareAndSet(int index,Object expected,Object value) {
            if (cells[index] != expected) return false;
            cells[index] = value;
            return true;
        }
    }
    public static final class DigestStream extends FilterOutputStream {
        private final BrowserDigest digest;
        private boolean enabled = true;
        public void on(boolean enabled) { this.enabled = enabled; }
        public DigestStream(OutputStream out,BrowserDigest digest) { super(out); this.digest = digest; }
        public BrowserDigest getMessageDigest() { return digest; }
        @Override public void write(int b) throws IOException { out.write(b); if (enabled) digest.update((byte)b); }
        @Override public void write(byte[] b,int off,int len) throws IOException {
            out.write(b,off,len);
            if (enabled) digest.update(b,off,len);
        }
    }
    public static InputStream newInputStream(java.nio.channels.ReadableByteChannel channel) {
        return new InputStream() {
            @Override public int read(byte[] b,int off,int len) throws IOException {
                return channel.read(java.nio.ByteBuffer.wrap(b,off,len));
            }
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                return read(b,0,1) < 0 ? -1 : b[0] & 255;
            }
            @Override public void close() throws IOException { channel.close(); }
        };
    }
    // DFS resets the Deflater between objects. TeaVM keeps a finished flag in the stream too.
    public static final class Compressor extends OutputStream {
        private final OutputStream target;
        private final java.util.zip.Deflater deflater;
        private final int size;
        private java.util.zip.DeflaterOutputStream stream;
        public Compressor(OutputStream target, java.util.zip.Deflater deflater) {
            this(target,deflater,512);
        }
        public Compressor(OutputStream target, java.util.zip.Deflater deflater, int size) {
            this.target = target;
            this.deflater = deflater;
            this.size = size;
        }
        private java.util.zip.DeflaterOutputStream current() {
            if (stream == null) stream = new java.util.zip.DeflaterOutputStream(target,deflater,size);
            return stream;
        }
        @Override public void write(int b) throws IOException { current().write(b); }
        @Override public void write(byte[] b,int off,int len) throws IOException { current().write(b,off,len); }
        public void finish() throws IOException { current().finish(); stream = null; }
    }
}
