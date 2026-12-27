package vxp;

/**
 * Decoder for uncompressed Windows BMP images (BI_RGB and BI_BITFIELDS), 1, 4, 8, 16, 24 and 32 bits per pixel.
 * Output has the same shape as GifDecoder.Result: RGB565 pixels, row-major, top row first, alpha null.
 * Returns null for anything else (RLE compression, malformed headers, oversized images).
 * Written from the public BMP file format description; no third-party code.
 */
final class BmpDecoder {
    private BmpDecoder() {}

    static boolean isBmp(byte[] d) {
        return d != null && d.length >= 26 && d[0] == 'B' && d[1] == 'M';
    }

    static GifDecoder.Result decode(byte[] d) {
        if (!isBmp(d)) return null;
        int pixOffset = le32(d, 10);
        int dibSize = le32(d, 14);
        if (dibSize < 12 || dibSize > 124 || 14 + dibSize > d.length) return null;

        int w, h, bpp, compression, clrUsed;
        boolean topDown = false;
        int maskR = 0, maskG = 0, maskB = 0;
        if (dibSize == 12) {                       // BITMAPCOREHEADER
            w = le16(d, 18);
            h = le16(d, 20);
            bpp = le16(d, 24);
            compression = 0;
            clrUsed = 0;
        } else {
            w = le32(d, 18);
            h = le32(d, 22);
            if (h < 0) { topDown = true; h = -h; }
            bpp = le16(d, 28);
            compression = le32(d, 30);
            clrUsed = le32(d, 46);
            if (compression == 3 && dibSize >= 52 && 14 + 52 <= d.length) {   // BITFIELDS masks
                maskR = le32(d, 54);
                maskG = le32(d, 58);
                maskB = le32(d, 62);
            } else if (compression == 3) {
                return null;
            }
        }
        if (w <= 0 || h <= 0 || (long) w * h > GifDecoder.MAX_PIXELS) return null;
        if (compression != 0 && compression != 3) return null;   // RLE and others not supported
        if (bpp != 1 && bpp != 4 && bpp != 8 && bpp != 16 && bpp != 24 && bpp != 32) return null;

        int paletteOff = 14 + dibSize;
        int palEntries = 0;
        int palBytes = 0;
        if (bpp <= 8) {
            palEntries = clrUsed > 0 ? clrUsed : (1 << bpp);
            if (palEntries > (1 << bpp)) palEntries = 1 << bpp;
            palBytes = (dibSize == 12) ? 3 : 4;
        }
        if (pixOffset < paletteOff + palEntries * palBytes || pixOffset >= d.length) return null;

        int stride = ((w * bpp + 31) / 32) * 4;
        if ((long) pixOffset + (long) stride * h > d.length) return null;

        int[] pal = null;
        if (bpp <= 8) {
            pal = new int[palEntries];
            for (int i = 0; i < palEntries; i++) {
                int p = paletteOff + i * palBytes;
                int b = d[p] & 255, g = d[p + 1] & 255, r = d[p + 2] & 255;
                pal[i] = rgb565(r, g, b);
            }
        }

        int[] px = new int[w * h];
        for (int row = 0; row < h; row++) {
            int srcRow = topDown ? row : (h - 1 - row);
            int base = pixOffset + srcRow * stride;
            int dst = row * w;
            for (int x = 0; x < w; x++) {
                int c;
                switch (bpp) {
                    case 1:
                        c = (d[base + (x >> 3)] >> (7 - (x & 7))) & 1;
                        px[dst + x] = pal[c];
                        break;
                    case 4: {
                        int by = d[base + (x >> 1)] & 255;
                        c = (x & 1) == 0 ? (by >> 4) : (by & 15);
                        px[dst + x] = pal[c];
                        break;
                    }
                    case 8:
                        c = d[base + x] & 255;
                        px[dst + x] = pal[c];
                        break;
                    case 16: {
                        int v = (d[base + 2 * x] & 255) | ((d[base + 2 * x + 1] & 255) << 8);
                        if (compression == 3) {
                            px[dst + x] = fromMask(v, maskR, maskG, maskB);
                        } else {
                            int r5 = (v >> 10) & 31, g5 = (v >> 5) & 31, b5 = v & 31;
                            int g6 = (g5 << 1) | (g5 >> 4);             // 5 -> 6 bit green
                            px[dst + x] = (r5 << 11) | (g6 << 5) | b5;
                        }
                        break;
                    }
                    case 24: {
                        int p = base + 3 * x;
                        px[dst + x] = rgb565(d[p + 2] & 255, d[p + 1] & 255, d[p] & 255);
                        break;
                    }
                    default: {               // 32
                        int p = base + 4 * x;
                        px[dst + x] = rgb565(d[p + 2] & 255, d[p + 1] & 255, d[p] & 255);
                        break;
                    }
                }
            }
        }
        return new GifDecoder.Result(w, h, px, null);
    }

    static int rgb565(int r, int g, int b) {
        return ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
    }

    /** Extracts 5/6/5 channels from a 16-bit value using BITFIELDS masks (any bit layout). */
    static int fromMask(int v, int mr, int mg, int mb) {
        int r = scale(v & mr, mr, 5);
        int g = scale(v & mg, mg, 6);
        int b = scale(v & mb, mb, 5);
        return (r << 11) | (g << 5) | b;
    }

    /** Scales the bits selected by mask to the given width. */
    static int scale(int bits, int mask, int width) {
        if (mask == 0) return 0;
        int shift = 0;
        while (((mask >> shift) & 1) == 0) shift++;
        int maxv = mask >>> shift;
        int val = (bits & mask) >>> shift;
        if (maxv == 0) return 0;
        return (val * ((1 << width) - 1) + maxv / 2) / maxv;
    }

    static int le16(byte[] d, int p) {
        return (d[p] & 255) | ((d[p + 1] & 255) << 8);
    }

    static int le32(byte[] d, int p) {
        return (d[p] & 255) | ((d[p + 1] & 255) << 8) | ((d[p + 2] & 255) << 16) | ((d[p + 3] & 255) << 24);
    }
}
