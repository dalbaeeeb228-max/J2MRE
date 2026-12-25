package vxp;

/**
 * Game title and author from the VXP tag table at the end of the file (12-byte trailer points to a list of
 * records: u32 id, u32 length, value). Tag 4 is the title; tag 25 holds the title as UTF-16LE or ASCII when
 * tag 4 is absent; tag 1 is the author / publisher.
 */
public final class GameInfo {
    private GameInfo() { }

    /** {title, author}; either may be null. Never throws. */
    public static String[] read(byte[] b) {
        String[] out = new String[2];
        try {
            int len = b.length, end = len - 12;
            if (end < 4) return out;
            int pos = u32(b, end);
            if (pos < 0 || pos >= end) return out;
            String tag25 = null;
            while (pos + 8 <= len) {
                int id = u32(b, pos), n = u32(b, pos + 4);
                pos += 8;
                if (id == 0) break;
                if (n < 0 || pos > len - n) break;
                if (id == 4 && out[0] == null) out[0] = text(b, pos, n);
                else if (id == 25 && tag25 == null) tag25 = text(b, pos, n);
                else if (id == 1 && out[1] == null) out[1] = text(b, pos, n);
                pos += n;
            }
            if (out[0] == null) out[0] = tag25;
        } catch (RuntimeException e) {
            // malformed trailer: keep whatever was read
        }
        return out;
    }

    static int u32(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    /** UTF-16LE when every second byte is NUL, else one byte per char. Stops at the first NUL, drops control chars. */
    static String text(byte[] b, int p, int n) {
        boolean wide = n >= 2;
        for (int i = 1; i < n && i < 16; i += 2) if (b[p + i] != 0) { wide = false; break; }
        StringBuffer sb = new StringBuffer();
        int step = wide ? 2 : 1;
        for (int i = 0; i + (wide ? 1 : 0) < n; i += step) {
            int c = wide ? ((b[p + i] & 0xFF) | ((b[p + i + 1] & 0xFF) << 8)) : (b[p + i] & 0xFF);
            if (c == 0) { if (sb.length() > 0) break; continue; }   // leading NUL padding is skipped, a NUL after text ends it
            if (c >= 32 && c != 127 && !(c >= 0xFFF0)) sb.append((char) c);
            if (sb.length() >= 120) break;
        }
        String s = sb.toString().trim();
        return s.length() == 0 ? null : s;
    }

    /** Declared memory of the game in KB (tag 15), or 0 when the file does not say. */
    public static int memoryKb(byte[] b) {
        try {
            int len = b.length, end = len - 12;
            int pos = u32(b, end);
            if (pos < 0 || pos >= end) return 0;
            while (pos + 8 <= len) {
                int id = u32(b, pos), n = u32(b, pos + 4);
                pos += 8;
                if (id == 0 || n < 0 || pos > len - n) break;
                if (id == 15 && n == 4) return u32(b, pos);
                pos += n;
            }
        } catch (Exception e) {
            return 0;
        }
        return 0;
    }
}
