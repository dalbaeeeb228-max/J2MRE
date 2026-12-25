package vxp;

/**
 * GIF decoder, a line-by-line port of engine.js fn_105 (GIF87a/GIF89a, first image only) with its
 * helpers fn_106 (LZW), fn_107 (palette), fn_108 (sub-block join), fn_109 (skip extension), fn_112/fn_89
 * (palette entry to RGB565).
 *
 * Output (source-confirmed): pixels are RGB565 (fn_112 applied to every palette entry); the
 * alpha mask is 0 for the GCE transparent index and for pixels the image data does not cover,
 * 255 otherwise; the mask is dropped (null) when it contains no 0. transparentColor565 is always -1.
 * Decoding fails (null) on any malformed block, exactly where engine.js returns null.
 */
public final class GifDecoder {
    public static final class Result {
        public final int width, height;
        public final int[] pixels;      // RGB565, row-major
        public final byte[] alpha;      // 0/255 per pixel, or null
        public final int transparentColor565;
        Result(int w, int h, int[] px, byte[] alpha) {
            this.width = w; this.height = h; this.pixels = px; this.alpha = alpha; this.transparentColor565 = -1;
        }
    }

    static final int MAX_PIXELS = 4194304;

    private GifDecoder() {}

    static int u8(byte[] a, int i) { return a[i] & 0xFF; }
    static int u16(byte[] a, int i) { return (a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8); }

    /** fn_105. Returns null when the data is not a valid GIF. */
    public static Result decode(byte[] a) {
        if (a == null || a.length < 13) return null;
        char[] sc = new char[6];
        for (int i = 0; i < 6; i++) sc[i] = (char) (a[i] & 0xFF);
        String sig = new String(sc);
        if (!sig.equals("GIF87a") && !sig.equals("GIF89a")) return null;
        int W = u16(a, 6), H = u16(a, 8);
        if (W <= 0 || H <= 0 || W > 4096 || H > 4096 || (long) W * H > MAX_PIXELS) return null;
        int packed = u8(a, 10);
        boolean gFlag = (packed & 128) != 0;
        int gSize = 1 << ((packed & 7) + 1);
        int pos = 13;
        int[] global = null;
        if (gFlag) {
            global = palette(a, pos, gSize);
            if (global == null) return null;
            pos += gSize * 3;
        }
        int transparent = -1;
        while (pos < a.length) {
            int b = u8(a, pos++);
            if (b == 59) return null;                       // trailer before any image
            if (b == 33) {                                   // extension introducer
                if (pos >= a.length) return null;
                int label = u8(a, pos++);
                if (label == 249) {                          // graphic control extension
                    if (pos >= a.length) return null;
                    int blk = u8(a, pos++);
                    if (blk < 4 || pos + blk > a.length) return null;
                    transparent = (a[pos] & 1) != 0 ? u8(a, pos + 3) : -1;
                    pos += blk;
                    if (pos >= a.length) return null;
                    if (u8(a, pos++) != 0) return null;
                } else {
                    int next = skipSubBlocks(a, pos);
                    if (next < 0) return null;
                    pos = next;
                }
                continue;
            }
            if (b == 0) continue;
            if (b != 44 || pos + 9 > a.length) return null;  // image separator
            int ix = u16(a, pos); pos += 2;
            int iy = u16(a, pos); pos += 2;
            int iw = u16(a, pos); pos += 2;
            int ih = u16(a, pos); pos += 2;
            int flags = u8(a, pos++);
            if (iw <= 0 || ih <= 0 || ix + iw > W || iy + ih > H) return null;
            boolean lct = (flags & 128) != 0, interlace = (flags & 64) != 0;
            int lctSize = 1 << ((flags & 7) + 1);
            int[] pal;
            if (lct) {
                pal = palette(a, pos, lctSize);
                if (pal == null) return null;
                pos += lctSize * 3;
            } else {
                pal = global;
            }
            if (pal == null || pos >= a.length) return null;
            int minCode = u8(a, pos++);
            if (minCode < 2 || minCode > 8) return null;
            byte[] data = joinSubBlocks(a, pos);
            if (data == null) return null;
            int[] idx = lzw(data, minCode, iw * ih);
            if (idx == null) return null;
            int[] px = new int[W * H];
            byte[] alpha = transparent >= 0 ? new byte[W * H] : null;
            int count = 0;
            int[] rows;
            if (interlace) {
                int n = 0;
                rows = new int[ih];
                for (int r = 0; r < ih; r += 8) rows[n++] = r;
                for (int r = 4; r < ih; r += 8) rows[n++] = r;
                for (int r = 2; r < ih; r += 4) rows[n++] = r;
                for (int r = 1; r < ih; r += 2) rows[n++] = r;
            } else {
                rows = new int[ih];
                for (int r = 0; r < ih; r++) rows[r] = r;
            }
            for (int row : rows) {
                int dst = (iy + row) * W + ix;
                for (int c = 0; c < iw; c++) {
                    if (count >= idx.length) break;
                    int v = idx[count++];
                    int color = v < pal.length ? pal[v] : 0;
                    px[dst + c] = Gfx.rgb565((color >> 16) & 255, (color >> 8) & 255, color & 255);
                    if (alpha != null) alpha[dst + c] = (byte) (v == transparent ? 0 : 255);
                }
            }
            // fn_105 tail: data shorter than the image, so remaining pixels get palette entry 0.
            int firstColor = pal.length > 0 ? pal[0] : 0;
            while (count < iw * ih) {
                int dst = (iy + count / iw) * W + ix + (count % iw);
                if (dst >= 0 && dst < px.length) px[dst] = Gfx.rgb565((firstColor >> 16) & 255, (firstColor >> 8) & 255, firstColor & 255);
                count++;
            }
            boolean anyZero = false;
            if (alpha != null) for (byte b2 : alpha) if (b2 == 0) { anyZero = true; break; }
            return new Result(W, H, px, anyZero ? alpha : null);
        }
        return null;
    }

    /** fn_107: palette of n RGB triples as 0x00RRGGBB, or null when the data is too short. */
    static int[] palette(byte[] a, int p, int n) {
        if (p < 0 || n <= 0 || p + n * 3 > a.length) return null;
        int[] out = new int[n];
        for (int i = 0; i < n; i++, p += 3) out[i] = (u8(a, p) << 16) | (u8(a, p + 1) << 8) | u8(a, p + 2);
        return out;
    }

    /** fn_109: returns the position after the terminating zero-length block, or -1. */
    static int skipSubBlocks(byte[] a, int p) {
        while (true) {
            if (p >= a.length) return -1;
            int n = u8(a, p++);
            if (n == 0) return p;
            if (p + n > a.length) return -1;
            p += n;
        }
    }

    /** fn_108: concatenation of the sub-blocks starting at p, or null. */
    static byte[] joinSubBlocks(byte[] a, int p) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        while (true) {
            if (p >= a.length) return null;
            int n = u8(a, p++);
            if (n == 0) break;
            if (p + n > a.length || out.size() > 33554432 - n) return null;
            out.write(a, p, n);
            p += n;
        }
        return out.toByteArray();
    }

    /** fn_106: LZW decode of outLen indices. Returns null on malformed codes or a short stream. */
    static int[] lzw(byte[] data, int minCode, int outLen) {
        int clear = 1 << minCode, eoi = clear + 1;
        int[] prefix = new int[4096];
        int[] suffix = new int[4096];
        int[] stack = new int[4097];
        for (int i = 0; i < clear; i++) { prefix[i] = -1; suffix[i] = i; }
        int codeSize = minCode + 1, nextCode = eoi + 1, prev = -1, firstChar = 0, bit = 0, outPos = 0;
        int[] out = new int[outLen];
        int dataBits = data.length * 8;
        while (outPos < outLen) {
            if (bit + codeSize > dataBits) break;
            int code = 0;
            for (int i = 0; i < codeSize; i++) {
                int b = bit + i;
                code |= ((data[b >>> 3] >>> (b & 7)) & 1) << i;
            }
            bit += codeSize;
            if (code == clear) { codeSize = minCode + 1; nextCode = eoi + 1; prev = -1; continue; }
            if (code == eoi) break;
            if (prev < 0) {
                if (code >= clear) return null;
                out[outPos++] = suffix[code];
                firstChar = suffix[code];
                prev = code;
                continue;
            }
            int incode = code, cur = code, top = 0, guard = 0;
            if (cur >= nextCode) {
                if (cur != nextCode) return null;
                stack[top++] = firstChar;
                cur = prev;
            }
            while (cur >= clear) {
                if (cur >= 4096 || guard++ > 4096) return null;
                stack[top++] = suffix[cur];
                cur = prefix[cur];
            }
            if (cur < 0 || cur >= clear) return null;
            firstChar = suffix[cur];
            stack[top++] = firstChar;
            while (top > 0 && outPos < outLen) out[outPos++] = stack[--top];
            if (nextCode < 4096) {
                prefix[nextCode] = prev;
                suffix[nextCode] = firstChar;
                nextCode++;
                if (nextCode == (1 << codeSize) && codeSize < 12) codeSize++;
            }
            prev = incode;
        }
        return outPos == outLen ? out : null;
    }
}
