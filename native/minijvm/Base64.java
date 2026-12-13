package java.util;

/** Base64 decoders used by Java 8 applications on the miniJVM runtime. */
public final class Base64 {
    private static final Decoder BASIC = new Decoder(false, false);
    private static final Decoder URL = new Decoder(true, false);
    private static final Decoder MIME = new Decoder(false, true);

    private Base64() {}
    public static Decoder getDecoder() { return BASIC; }
    public static Decoder getUrlDecoder() { return URL; }
    public static Decoder getMimeDecoder() { return MIME; }

    public static final class Decoder {
        private final boolean url;
        private final boolean mime;
        private Decoder(boolean url, boolean mime) {
            this.url = url;
            this.mime = mime;
        }

        private int digit(int c) {
            if (c >= 'A' && c <= 'Z') return c - 'A';
            if (c >= 'a' && c <= 'z') return c - 'a' + 26;
            if (c >= '0' && c <= '9') return c - '0' + 52;
            if (c == (url ? '-' : '+')) return 62;
            if (c == (url ? '_' : '/')) return 63;
            return -1;
        }

        public byte[] decode(String value) {
            byte[] source = new byte[value.length()];
            for (int i = 0; i < source.length; ++i) {
                char c = value.charAt(i);
                source[i] = (byte)(c <= 255 ? c : '?');
            }
            return decode(source);
        }

        public byte[] decode(byte[] source) {
            byte[] result = new byte[source.length - source.length / 4];
            int acc = 0, count = 0, out = 0, padding = 0;
            for (byte ch : source) {
                int c = ch & 255;
                if (c == '=') {
                    if (count < 2 || ++padding > 4 - count) invalid();
                    continue;
                }
                int value = digit(c);
                if (value < 0 && mime) continue;
                if (value < 0 || padding != 0) invalid();
                acc = (acc << 6) | value;
                if (++count == 4) {
                    result[out++] = (byte)(acc >> 16);
                    result[out++] = (byte)(acc >> 8);
                    result[out++] = (byte)acc;
                    count = acc = 0;
                }
            }
            if (count == 1 || (padding != 0 && count + padding != 4)) invalid();
            if (count >= 2) result[out++] = (byte)(acc >> (count == 2 ? 4 : 10));
            if (count == 3) result[out++] = (byte)(acc >> 2);
            return Arrays.copyOf(result, out);
        }

        private static void invalid() {
            throw new IllegalArgumentException("Invalid Base64 input");
        }
    }
}
