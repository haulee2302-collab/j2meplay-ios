package org.mini.crypt;

import java.io.ByteArrayOutputStream;
import java.security.DigestException;
import java.security.MessageDigest;

public final class Sha256 extends MessageDigest {
    private static final int DIGEST_LENGTH = 32;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    public Sha256() { super("SHA-256"); }

    @Override
    public void update(byte value) {
        bytes.write(value);
        state = IN_PROGRESS;
    }

    @Override
    public void update(byte[] input, int offset, int length) {
        bytes.write(input, offset, length);
        state = IN_PROGRESS;
    }

    @Override
    public void update(byte[] input) { update(input, 0, input.length); }

    @Override
    public byte[] digest() {
        byte[] result = hash(bytes.toByteArray());
        reset();
        if (result == null) throw new IllegalStateException("SHA-256 failed");
        return result;
    }

    @Override
    public int digest(byte[] output, int offset, int length) throws DigestException {
        if (offset < 0 || length < DIGEST_LENGTH || offset > output.length - length) {
            throw new DigestException("Insufficient digest output space");
        }
        System.arraycopy(digest(), 0, output, offset, DIGEST_LENGTH);
        return DIGEST_LENGTH;
    }

    @Override
    public byte[] digest(byte[] input) {
        update(input);
        return digest();
    }

    @Override
    public void reset() {
        bytes.reset();
        state = INITIAL;
    }

    @Override
    protected int getDigestLengthImpl() { return DIGEST_LENGTH; }

    private static native byte[] hash(byte[] bytes);
}
