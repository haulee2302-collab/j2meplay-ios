import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Arrays;
import java.util.Locale;

public final class HostCheck {
    public static void main(String[] args) throws Exception {
        check("hp:40:60".split(":", 2), "hp", "40:60");
        check("hp:".split(":", 0), "hp");
        check("hp:".split(":", -1), "hp", "");
        check("hp:".split(":", 1), "hp:");
        check("".split(":", 0), "");
        check("ab".split("", 0), "a", "b");
        if (!"en".equals(Locale.US.getLanguage()) || !"US".equals(Locale.US.getCountry())) {
            throw new AssertionError("Locale.US");
        }
        if (!"login.example".equals("LOGIN.Example".toLowerCase(Locale.ROOT)) ||
                !"\u0131i".equals("I\u0130".toLowerCase(new Locale("tr", "TR")))) {
            throw new AssertionError("Locale-aware lowercase");
        }
        if (System.getenv("J2MEPLAY_MISSING") != null ||
                !"42".equals(String.format(Locale.US, "%d", 42)) ||
                !"127.0.0.1".equals(InetAddress.getLocalHost().getHostAddress())) {
            throw new AssertionError("Legacy Java runtime compatibility");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] table = {99, 0, 1, 0, 65, 0, (byte) 0xc3, (byte) 0xa9, 0, 99};
        String decoded = new String(table, 1, 8, "UTF-8");
        if (!"\0\1\0A\0é\0".equals(decoded) ||
                !Arrays.equals(Arrays.copyOfRange(table, 1, 9), decoded.getBytes("UTF-8"))) {
            throw new AssertionError("UTF-8 preserves zero bytes in packed Java strings");
        }
        bytes.write("Tiếng Việt".getBytes("UTF-8"));
        if (!"Tiếng Việt".equals(bytes.toString("UTF-8")) ||
                !Arrays.equals(Base64.getDecoder().decode("TUlEUA=="), new byte[] {77, 73, 68, 80}) ||
                !Arrays.equals(Base64.getUrlDecoder().decode("_w"), new byte[] {-1})) {
            throw new AssertionError("Text and Base64 compatibility");
        }
        File file = File.createTempFile("jp-test", ".bin");
        try {
            FileOutputStream first = new FileOutputStream(file, false);
            first.write(9);
            first.close();
            FileOutputStream appended = new FileOutputStream(file, true);
            appended.write(8);
            appended.close();
            FileInputStream data = new FileInputStream(file);
            if (data.read() != 9 || data.read() != 8 || data.read() != -1) {
                throw new AssertionError("FileOutputStream append");
            }
            data.close();
        } finally {
            file.delete();
        }
        checkSignature();
        System.out.println("J2ME Play miniJVM OK");
    }

    private static void checkSignature() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] expectedHash = Base64.getDecoder().decode("ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=");
        digest.update((byte) 'a');
        if (!Arrays.equals(expectedHash, digest.digest(new byte[] {'b', 'c'}))) {
            throw new AssertionError("SHA-256 digest");
        }
        byte[] encodedKey = Base64.getDecoder().decode(
                "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuWgzh+w6n5JyKiTld+kzikSTpFrwSIeM" +
                "ynfC3AZX4OIBItmwhCGKl3UOQ2fZkNJOnvK0O0SvOHDbDSp3bicRDlNS80vBBfzAS6TxcqrNS2Qk" +
                "E80MTaejrh/tjTfsGRxBU3CPOIV5HF9veAmPLz8LV/LFDkU993InBs8o8mWU1NZp5NtZpcunySTI" +
                "KutyDXZYxFTrmQuoyazAYGOT01Zv4lpXmM5EEoCZXcwwVOW6wHkFZiQMQ1iyB5yR/tcRxoQorB+6" +
                "cN5mIVlpNcGRnofR7YUYDsYxU6jz9q79Rz7tWiq+RbYtpjB48aOIpzvvO7JNJERAtSpiNuTP4VGx" +
                "q+R5mwIDAQAB");
        byte[] signature = Base64.getDecoder().decode(
                "M9H+GSt/fcH6fnVU8+x88KpNzlNgL+oKPwJTA/hMYBq6q+rcqOKXlpo74Np4k4aYCjuMgZSM/6Sa" +
                "qNNzifzP0csvk11+mWKtBPj7wiGAtfc6TCtt7YKsVPvruAJWMHoWvwxw3/8opDbfAbHeejj8ERFV" +
                "iY/THKGqA2CB5mXrzw0/Eq1fabsNvCXTb+1mal6BgUxuKTC8OR++X7UVSRQ1lRTWmKgEKMCd1vj5" +
                "5Chp9JQMVtkKNp57/OrvseH5T2+nw6Ro97fWv55rbaQ2wBp4yAXNzgHxoWpIt/b4w9qk8T0XWyk7" +
                "7Dss7L2RV5Cf+loBDfTf36ZeF16p52c+ift6lA==");
        KeyFactory factory = KeyFactory.getInstance("RSA");
        PublicKey key = factory.generatePublic(new X509EncodedKeySpec(encodedKey));
        try {
            factory.generatePublic(new X509EncodedKeySpec(new byte[] {1, 2, 3}));
            throw new AssertionError("Invalid RSA key accepted");
        } catch (InvalidKeySpecException expected) {
        }

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key);
        verifier.update("J2ME Play ".getBytes("UTF-8"));
        verifier.update("signature check".getBytes("UTF-8"));
        if (!verifier.verify(signature)) throw new AssertionError("Valid signature rejected");
        byte[] message = "J2ME Play signature check".getBytes("UTF-8");
        verifier.update(message);
        if (!verifier.verify(signature)) throw new AssertionError("Signature state was not reset");
        message[0] ^= 1;
        verifier.update(message);
        if (verifier.verify(signature)) throw new AssertionError("Modified message accepted");
    }

    private static void check(String[] actual, String... expected) {
        if (!Arrays.equals(actual, expected)) {
            throw new AssertionError(Arrays.toString(actual));
        }
    }
}
