import java.util.Arrays;
import java.util.Locale;

public final class HostCheck {
    public static void main(String[] args) {
        check("hp:40:60".split(":", 2), "hp", "40:60");
        check("hp:".split(":", 0), "hp");
        check("hp:".split(":", -1), "hp", "");
        check("hp:".split(":", 1), "hp:");
        check("".split(":", 0), "");
        check("ab".split("", 0), "a", "b");
        if (!"en".equals(Locale.US.getLanguage()) || !"US".equals(Locale.US.getCountry())) {
            throw new AssertionError("Locale.US");
        }
        System.out.println("J2ME Play miniJVM OK");
    }

    private static void check(String[] actual, String... expected) {
        if (!Arrays.equals(actual, expected)) {
            throw new AssertionError(Arrays.toString(actual));
        }
    }
}
