import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.InetAddress;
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
        System.out.println("J2ME Play miniJVM OK");
    }

    private static void check(String[] actual, String... expected) {
        if (!Arrays.equals(actual, expected)) {
            throw new AssertionError(Arrays.toString(actual));
        }
    }
}
