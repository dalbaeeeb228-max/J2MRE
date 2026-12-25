package vxp;

/**
 * Port of KaiMRE class Cls_800 (engine.js ~2144-2238): font state, scale,
 * metrics, 5x7 glyph rasterization and drawing with clip (drawTextSurface).
 * Pixels are RGB565 ints. Alpha per glyph pixel is 0 or 255 (source).
 */
public final class BitmapFont {
    public int fontId = 0;
    public int explicitSize = 0;

    static int clamp(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

    public void setFont(int id) { fontId = id & 255; explicitSize = 0; }
    public void setFontSize(int size) { explicitSize = clamp(size, 0, 64); }
    public int currentFontId() { return fontId; }

    public int scale() {
        if (explicitSize > 0) return clamp((explicitSize + 7) / 8, 1, 8);
        switch (fontId) {
            case 0: case 7: return 1;
            case 1: case 2: case 3: return 2;
            case 4: case 5: case 6: return 3;
            default: return clamp((clamp(fontId, 8, 32) + 7) / 8, 1, 4);
        }
    }
    public int scaleFor(int h) { return h <= 0 ? scale() : clamp((h + 7) / 8, 1, 8); }

    /** Cls_800.measure: {width, height} for a string of UCS-2 chars. */
    public int[] measure(String s) {
        int sc = scale();
        return s.length() == 0 ? new int[] {0, 8 * sc} : new int[] {s.length() * 6 * sc, 8 * sc};
    }
    public int charWidth(int c) { return 6 * scale(); }
    public int height() { return 8 * scale(); }
    public int baseline(int h) { return 7 * scaleFor(h); }
    public int inkWidth(int h) { return 5 * scaleFor(h); }
    public int cellHeight(int h) { return 8 * scaleFor(h); }
    public int advance(int h) { return 6 * scaleFor(h); }

    /** Cls_800.glyph: uppercase lookup in CYRILLIC, then control/space, then LATIN, then FALLBACK. */
    public static int[] glyph(int c) {
        if (c >= 0 && c <= 0xFFFF) {
            int[] low = FontLower.find(String.valueOf((char) c));   // lowercase Latin / Cyrillic, when drawn
            if (low != null) return low;
        }
        String up = String.valueOf(Character.toUpperCase((char) c));
        int[] g = lookup(FontData.CYRILLIC, up);
        if (g != null) return g;
        if (c < 32 || c == 127) return lookup(FontData.LATIN, " ") != null ? lookup(FontData.LATIN, " ") : FontData.FALLBACK;
        g = lookup(FontData.LATIN, up);
        return g != null ? g : FontData.FALLBACK;
    }

    private static int[] lookup(Object[][] table, String key) {
        for (int i = 0; i < table.length; i++) {
            if (key.equals(table[i][0])) return (int[]) table[i][1];
        }
        return null;
    }

    /** Result of rasterize: width x height alpha mask (0 or 255), baseline. */
    public static final class Raster {
        public int width, height, baseline;
        public int[] alpha;
    }

    public Raster rasterize(String s, int maxW) {
        int sc = scale();
        int fullW = Math.max(s.length() * 6 * sc, 1);
        int w = Math.min(fullW, Math.max(maxW, 1));
        int h = 8 * sc;
        int[] a = new int[w * h];
        int x0 = 0;
        for (int i = 0; i < s.length() && !(x0 >= w); i++) {
            int[] g = glyph(s.charAt(i));
            for (int row = 0; row < 7; row++) {
                int bits = g[row];
                for (int col = 0; col < 5; col++) {
                    if ((bits & (1 << (4 - col))) == 0) continue;
                    for (int sy = 0; sy < sc; sy++) {
                        for (int sx = 0; sx < sc; sx++) {
                            int px = x0 + col * sc + sx;
                            int py = row * sc + sy;
                            if (px >= 0 && px < w && py >= 0 && py < h) a[py * w + px] = 255;
                        }
                    }
                }
            }
            x0 += 6 * sc;
        }
        Raster r = new Raster();
        r.width = w; r.height = h; r.baseline = 7 * sc; r.alpha = a;
        return r;
    }

    /**
     * drawTextSurface: draws into an RGB565 buffer of size w x h.
     * clip = {x, y, cw, ch} or null for the whole surface. Returns 0 (source).
     */
    public int drawText(int[] dst, int w, int h, int[] clip, int x, int y, String s, int maxW, int color) {
        if (s.length() == 0) return 0;
        int cx = clip != null ? clip[0] : 0, cy = clip != null ? clip[1] : 0;
        int cw = clip != null ? clip[2] : w, ch = clip != null ? clip[3] : h;
        Raster r = rasterize(s, maxW);
        int top = y - (r.baseline * 2) / 3;
        int start = top < cy ? y : top;
        int avail = cy + ch - start;
        int drawH = (r.height > avail && avail >= r.height / 2) ? avail : r.height;
        int color565 = color & 0xFFFF;
        int clipBottom = cy + ch, clipRight = cx + cw;
        for (int row = 0; row < drawH; row++) {
            int srcRow = (row * r.height) / drawH;
            int dy = start + row;
            if (dy < 0 || dy >= h || dy < cy || dy >= clipBottom) continue;
            for (int col = 0; col < r.width; col++) {
                int al = r.alpha[srcRow * r.width + col];
                if (al == 0) continue;
                int dx = x + col;
                if (dx < 0 || dx >= w || dx < cx || dx >= clipRight) continue;
                int idx = dy * w + dx;
                dst[idx] = al >= 248 ? color565 : Gfx.blend(dst[idx], color565, al);
            }
        }
        return 0;
    }

    /**
     * Same drawing as drawText, but into a real Gfx surface in guest memory:
     * pixels at buf + (y*w + x)*2, RGB565 little-endian via RawMem.
     */
    public int drawTextMem(RawMem mem, int buf, int w, int h, int[] clip, int x, int y, String s, int maxW, int color) {
        if (s.length() == 0) return 0;
        int cx = clip != null ? clip[0] : 0, cy = clip != null ? clip[1] : 0;
        int cw = clip != null ? clip[2] : w, ch = clip != null ? clip[3] : h;
        Raster r = rasterize(s, maxW);
        int top = y - (r.baseline * 2) / 3;
        int start = top < cy ? y : top;
        int avail = cy + ch - start;
        int drawH = (r.height > avail && avail >= r.height / 2) ? avail : r.height;
        int color565 = color & 0xFFFF;
        int clipBottom = cy + ch, clipRight = cx + cw;
        for (int row = 0; row < drawH; row++) {
            int srcRow = (row * r.height) / drawH;
            int dy = start + row;
            if (dy < 0 || dy >= h || dy < cy || dy >= clipBottom) continue;
            for (int col = 0; col < r.width; col++) {
                int al = r.alpha[srcRow * r.width + col];
                if (al == 0) continue;
                int dx = x + col;
                if (dx < 0 || dx >= w || dx < cx || dx >= clipRight) continue;
                int addr = buf + (dy * w + dx) * 2;
                int dst = mem.r16(addr) & 0xFFFF;
                mem.w16(addr, al >= 248 ? color565 : Gfx.blend(dst, color565, al));
            }
        }
        return 0;
    }
}
