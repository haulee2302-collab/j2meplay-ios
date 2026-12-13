package java.security;

import java.security.spec.InvalidKeySpecException;
import java.security.spec.KeySpec;
import java.security.spec.X509EncodedKeySpec;

public class KeyFactory {
    private KeyFactory() {}

    public static KeyFactory getInstance(String algorithm) throws NoSuchAlgorithmException {
        if (algorithm == null) throw new NullPointerException("algorithm");
        if (!"RSA".equalsIgnoreCase(algorithm)) throw new NoSuchAlgorithmException(algorithm);
        return new KeyFactory();
    }

    public final PublicKey generatePublic(KeySpec spec) throws InvalidKeySpecException {
        if (!(spec instanceof X509EncodedKeySpec)) {
            throw new InvalidKeySpecException("Expected an X.509 RSA public key");
        }
        byte[] encoded = ((X509EncodedKeySpec) spec).getEncoded();
        if (!validPublicKey(encoded)) throw new InvalidKeySpecException("Invalid RSA public key");
        return new RsaPublicKey(encoded);
    }

    static native boolean validPublicKey(byte[] encoded);

    private static final class RsaPublicKey implements PublicKey {
        private final byte[] encoded;

        RsaPublicKey(byte[] encoded) { this.encoded = encoded; }

        public String getAlgorithm() { return "RSA"; }
        public String getFormat() { return "X.509"; }
        public byte[] getEncoded() { return encoded.clone(); }
    }
}
