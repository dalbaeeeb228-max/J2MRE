package vxp;

/**
 * PNG decoder for guest images (CLDC subset, uses the in-tree ZInflate). Supports non-interlaced
 * images with colour types 0, 2, 3, 4, 6 and bit depths 1/2/4/8 (8 bits for non-palette types).
 * Output is the same shape as GifDecoder.Result: RGB565 pixels and a 0/255 alpha mask, or null when
 * the mask has no transparent pixel (same rule as GIF). Anything unsupported returns null.
 */
public final class PngDecoder {
    private PngDecoder() {}

    static final int MAX_PIXELS = 4194304;

    public static boolean isPng(byte[] d) {
        return d.length >= 8 && (d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G';
    }

    public static GifDecoder.Result decode(byte[] d) {
        if (!isPng(d)) return null;
        int p = 8;
        int w = 0, h = 0, depth = 0, ctype = -1, interlace = 0;
        int[] pal = null;          // RGB triples as packed ints
        byte[] trns = null;
        byte[] idat = new byte[0];
        boolean sawIend = false;
        while (p + 8 <= d.length) {
            int len = be32(d, p);
            if (len < 0 || p + 12 + len > d.length) return null;
            String type = new String(new char[] { (char) d[p + 4], (char) d[p + 5], (char) d[p + 6], (char) d[p + 7] });
            int data = p + 8;
            if (type.equals("IHDR")) {
                if (len < 13) return null;
                w = be32(d, data);
                h = be32(d, data + 4);
                depth = d[data + 8] & 0xFF;
                ctype = d[data + 9] & 0xFF;
                interlace = d[data + 12] & 0xFF;
            } else if (type.equals("PLTE")) {
                pal = new int[len / 3];
                for (int i = 0; i < pal.length; i++) {
                    int r = d[data + 3 * i] & 0xFF, g = d[data + 3 * i + 1] & 0xFF, b = d[data + 3 * i + 2] & 0xFF;
                    pal[i] = (r << 16) | (g << 8) | b;
                }
            } else if (type.equals("tRNS")) {
                trns = new byte[len];
                System.arraycopy(d, data, trns, 0, len);
            } else if (type.equals("IDAT")) {
                byte[] grown = new byte[idat.length + len];
                System.arraycopy(idat, 0, grown, 0, idat.length);
                System.arraycopy(d, data, grown, idat.length, len);
                idat = grown;
            } else if (type.equals("IEND")) {
                sawIend = true;
                break;
            }
            p = data + len + 4;   // skip CRC
        }
        if (!sawIend || w <= 0 || h <= 0 || w > 4096 || h > 4096 || (long) w * h > MAX_PIXELS) return null;
        if (idat.length == 0) return null;
        int channels;
        switch (ctype) {
            case 0: channels = 1; break;
            case 2: channels = 3; break;
            case 3: channels = 1; break;
            case 4: channels = 2; break;
            case 6: channels = 4; break;
            default: return null;
        }
        if (ctype == 3 && (pal == null || pal.length == 0)) return null;
        if (ctype != 3 && depth != 8 && !(ctype == 0 && (depth == 1 || depth == 2 || depth == 4 || depth == 16))) {
            if (depth != 8) return null;
        }
        if (ctype == 3 && depth != 1 && depth != 2 && depth != 4 && depth != 8) return null;
        int bitsPerPixel = channels * depth;
        int bpp = Math.max(1, bitsPerPixel / 8);
        // Non-interlaced: one pass covering the whole image. Interlaced: Adam7 passes {xStart, yStart, dx, dy}.
        int[][] passes = interlace != 0 ? ADAM7 : new int[][] { {0, 0, 1, 1} };
        long maxOutL = 0;
        for (int[] ps : passes) {
            int pw = passSize(w, ps[0], ps[2]), ph = passSize(h, ps[1], ps[3]);
            if (pw > 0 && ph > 0) maxOutL += (long) ph * ((pw * (long) bitsPerPixel + 7) / 8 + 1);
        }
        if (maxOutL > Integer.MAX_VALUE / 2) return null;
        int maxOut = (int) maxOutL;
        byte[] raw;
        try {
            raw = ZInflate.inflateZlib(idat, 0, maxOut, new int[1]);
        } catch (ZInflate.ZInflateException e) {
            return null;
        }
        if (raw == null || raw.length < maxOut) return null;

        int[] px = new int[w * h];
        byte[] alpha = new byte[w * h];
        boolean[] anyT = new boolean[1];
        int off = 0;
        for (int[] ps : passes) {
            int pw = passSize(w, ps[0], ps[2]), ph = passSize(h, ps[1], ps[3]);
            if (pw == 0 || ph == 0) continue;
            off = decodePass(raw, off, pw, ph, ps[0], ps[1], ps[2], ps[3], w, bitsPerPixel, bpp, depth, ctype,
                    pal, trns, px, alpha, anyT);
            if (off < 0) return null;
        }
        return new GifDecoder.Result(w, h, px, anyT[0] ? alpha : null);
    }

    /** Adam7 pass layout: {xStart, yStart, xStep, yStep}. */
    private static final int[][] ADAM7 = {
        {0, 0, 8, 8}, {4, 0, 8, 8}, {0, 4, 4, 8}, {2, 0, 4, 4}, {0, 2, 2, 4}, {1, 0, 2, 2}, {0, 1, 1, 2}
    };

    /** Number of pixels a pass covers along one axis. */
    private static int passSize(int size, int start, int step) {
        return size <= start ? 0 : (size - start + step - 1) / step;
    }

    /** Unfilters one pass starting at raw[off] and writes its pixels; returns the offset after it, or -1 on error. */
    private static int decodePass(byte[] raw, int off, int pw, int ph, int xs, int ys, int dx, int dy, int w,
                                  int bitsPerPixel, int bpp, int depth, int ctype, int[] pal, byte[] trns,
                                  int[] px, byte[] alpha, boolean[] anyT) {
        int stride = (pw * bitsPerPixel + 7) / 8;
        byte[] cur = new byte[stride];
        byte[] prev = new byte[stride];
        for (int y = 0; y < ph; y++) {
            int filter = raw[off++] & 0xFF;
            for (int x = 0; x < stride; x++) {
                int v = raw[off + x] & 0xFF;
                int a = x >= bpp ? cur[x - bpp] & 0xFF : 0;
                int b = prev[x] & 0xFF;
                int c = x >= bpp ? prev[x - bpp] & 0xFF : 0;
                int r;
                switch (filter) {
                    case 0: r = v; break;
                    case 1: r = v + a; break;
                    case 2: r = v + b; break;
                    case 3: r = v + ((a + b) >> 1); break;
                    case 4: r = v + paeth(a, b, c); break;
                    default: return -1;
                }
                cur[x] = (byte) r;
            }
            off += stride;
            for (int x = 0; x < pw; x++) {
                int i = (ys + y * dy) * w + (xs + x * dx);
                int r, g, b, al = 255;
                if (ctype == 3) {
                    int idx = sample(cur, x, depth);
                    if (idx >= pal.length) idx = pal.length - 1;
                    int col = pal[idx];
                    r = (col >> 16) & 0xFF; g = (col >> 8) & 0xFF; b = col & 0xFF;
                    if (trns != null && idx < trns.length) al = trns[idx] & 0xFF;
                } else if (ctype == 0 || ctype == 4) {
                    int gray = sample(cur, x * (ctype == 4 ? 2 : 1), depth);
                    if (depth < 8) gray = gray * 255 / ((1 << depth) - 1);
                    r = g = b = (depth == 16 ? gray >> 8 : gray) & 0xFF;
                    if (ctype == 4) al = cur[x * 2 + 1] & 0xFF;
                } else {
                    int base = x * (ctype == 6 ? 4 : 3);
                    r = cur[base] & 0xFF; g = cur[base + 1] & 0xFF; b = cur[base + 2] & 0xFF;
                    if (ctype == 6) al = cur[base + 3] & 0xFF;
                    if (ctype == 2 && trns != null && trns.length >= 6) {
                        int tr = ((trns[0] & 0xFF) << 8) | (trns[1] & 0xFF);
                        int tg = ((trns[2] & 0xFF) << 8) | (trns[3] & 0xFF);
                        int tb = ((trns[4] & 0xFF) << 8) | (trns[5] & 0xFF);
                        if (r == tr && g == tg && b == tb) al = 0;
                    }
                }
                px[i] = ((r & 0xF8) << 8) | ((g & 0xFC) << 3) | ((b & 0xF8) >> 3);
                alpha[i] = (byte) (al >= 128 ? 255 : 0);
                if (al < 128) anyT[0] = true;
            }
            byte[] t = prev; prev = cur; cur = t;
        }
        return off;
    }

    /** Sample i of a row packed at the given bit depth (MSB first). */
    private static int sample(byte[] row, int i, int depth) {
        if (depth == 8) return row[i] & 0xFF;
        if (depth == 16) return ((row[2 * i] & 0xFF) << 8) | (row[2 * i + 1] & 0xFF);
        int bit = i * depth;
        int shift = 8 - depth - (bit & 7);
        return (row[bit >> 3] >> shift) & ((1 << depth) - 1);
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        if (pb <= pc) return b;
        return c;
    }

    private static int be32(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }
}
