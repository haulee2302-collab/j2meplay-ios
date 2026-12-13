package java.security;

public class Signature {
    private final MessageDigest digest;
    private byte[] key;

    private Signature(MessageDigest digest) { this.digest = digest; }

    public static Signature getInstance(String algorithm) throws NoSuchAlgorithmException {
        if (algorithm == null) throw new NullPointerException("algorithm");
        if (!"SHA256withRSA".equalsIgnoreCase(algorithm)) throw new NoSuchAlgorithmException(algorithm);
        return new Signature(MessageDigest.getInstance("SHA-256"));
    }

    public final void initVerify(PublicKey publicKey) throws InvalidKeyException {
        byte[] encoded = publicKey == null ? null : publicKey.getEncoded();
        if (encoded == null || !"RSA".equalsIgnoreCase(publicKey.getAlgorithm()) ||
                !KeyFactory.validPublicKey(encoded)) {
            throw new InvalidKeyException("Invalid RSA public key");
        }
        key = encoded.clone();
        digest.reset();
    }

    public final void update(byte[] bytes) throws SignatureException {
        if (key == null) throw new SignatureException("Signature is not initialized");
        digest.update(bytes);
    }

    public final boolean verify(byte[] signature) throws SignatureException {
        if (key == null) throw new SignatureException("Signature is not initialized");
        return verifySha256Rsa(key, digest.digest(), signature);
    }

    private static native boolean verifySha256Rsa(byte[] key, byte[] digest, byte[] signature);
}
