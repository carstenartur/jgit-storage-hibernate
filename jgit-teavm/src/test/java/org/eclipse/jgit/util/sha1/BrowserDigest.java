package org.eclipse.jgit.util.sha1;

import java.security.NoSuchAlgorithmException;

/** Synchronous SHA-1 provider for the browser compiler only. */
public final class BrowserDigest {
    private SHA1 hash;
    private SHA1 engine() {
        if (hash == null) hash = new SHA1Java();
        return hash;
    }
    public static BrowserDigest getInstance(String name) throws NoSuchAlgorithmException {
        if (!"SHA-1".equalsIgnoreCase(name) && !"SHA1".equalsIgnoreCase(name))
            throw new NoSuchAlgorithmException(name);
        return new BrowserDigest();
    }
    public int getDigestLength() { return 20; }
    public void update(byte value) { engine().update(value); }
    public void update(byte[] bytes) { engine().update(bytes); }
    public void update(byte[] bytes, int off, int len) { engine().update(bytes, off, len); }
    public void reset() { engine().reset(); }
    public byte[] digest() {
        try { return engine().digest(); } finally { reset(); }
    }
    public byte[] digest(byte[] bytes) { update(bytes); return digest(); }
}
