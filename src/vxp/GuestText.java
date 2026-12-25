package vxp;

/**
 * Guest string decoding, as engine.js fn_150 in the default "auto" mode:
 * ASCII as is; otherwise strict UTF-8 when the bytes are valid; otherwise Windows-1251.
 * The GBK mode of the web page is not used by default and is not ported here.
 */
public final class GuestText {
    private GuestText() { }

    /** Windows-1251 code points for bytes 0x80..0xBF (engine.js CP1251_HIGH). */
    static final int[] CP1251_HIGH = {
        0x0402, 0x0403, 0x201a, 0x0453, 0x201e, 0x2026, 0x2020, 0x2021, 0x20ac, 0x2030, 0x0409,
        0x2039, 0x040a, 0x040c, 0x040b, 0x040f, 0x0452, 0x2018, 0x2019, 0x201c, 0x201d, 0x2022,
        0x2013, 0x2014, 0xfffd, 0x2122, 0x0459, 0x203a, 0x045a, 0x045c, 0x045b, 0x045f, 0x00a0,
        0x040e, 0x045e, 0x0408, 0x00a4, 0x0490, 0x00a6, 0x00a7, 0x0401, 0x00a9, 0x0404, 0x00ab,
        0x00ac, 0x00ad, 0x00ae, 0x0407, 0x00b0, 0x00b1, 0x0406, 0x0456, 0x0491, 0x00b5, 0x00b6,
        0x00b7, 0x0451, 0x2116, 0x0454, 0x00bb, 0x0458, 0x0405, 0x0455, 0x0457
    };

    static int cp1251Char(int b) {
        if (b < 0x80) return b;
        if (b < 0xc0) return CP1251_HIGH[b - 0x80];
        if (b < 0xe0) return 0x0410 + (b - 0xc0);
        return 0x0430 + (b - 0xe0);
    }

    /** Decodes raw guest bytes (no terminator) into UTF-16 text. Supplementary code points become surrogate pairs. */
    public static String decode(byte[] b) {
        boolean high = false;
        for (int i = 0; i < b.length; i++) if ((b[i] & 0xFF) >= 0x80) { high = true; break; }
        StringBuffer sb = new StringBuffer(b.length);
        if (!high) {
            for (int i = 0; i < b.length; i++) sb.append((char) (b[i] & 0xFF));
            return sb.toString();
        }
        if (utf8Strict(b, sb)) return sb.toString();
        sb = new StringBuffer(b.length);
        for (int i = 0; i < b.length; i++) sb.append((char) cp1251Char(b[i] & 0xFF));
        return sb.toString();
    }

    /** Strict UTF-8: rejects overlong forms, surrogates and code points above U+10FFFF. */
    static boolean utf8Strict(byte[] b, StringBuffer out) {
        int i = 0;
        while (i < b.length) {
            int c = b[i] & 0xFF;
            int cp, need;
            if (c < 0x80) { cp = c; need = 0; }
            else if (c >= 0xC2 && c <= 0xDF) { cp = c & 0x1F; need = 1; }
            else if (c >= 0xE0 && c <= 0xEF) { cp = c & 0x0F; need = 2; }
            else if (c >= 0xF0 && c <= 0xF4) { cp = c & 0x07; need = 3; }
            else return false;
            if (need > 0 && i + need > b.length - 1) return false;   // truncated sequence
            for (int k = 1; k <= need; k++) {
                int cc = b[i + k] & 0xFF;
                if ((cc & 0xC0) != 0x80) return false;
                cp = (cp << 6) | (cc & 0x3F);
            }
            if ((need == 2 && cp < 0x800) || (need == 3 && (cp < 0x10000 || cp > 0x10FFFF))) return false;
            if (need == 1 && cp < 0x80) return false;
            if (cp >= 0xD800 && cp <= 0xDFFF) return false;
            if (cp >= 0x10000) {
                int v = cp - 0x10000;
                out.append((char) (0xD800 + (v >> 10)));
                out.append((char) (0xDC00 + (v & 0x3FF)));
            } else {
                out.append((char) cp);
            }
            i += need + 1;
        }
        return true;
    }
}
