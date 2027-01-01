package vxp;

import java.util.Vector;

/**
 * Graphics subsystem, ported from MRE runtime (class v_124 graphics runtime, lines ~2988-4000 and 6814-7060):
 *   arena  : num_118 = 0x60000000 base, v_119 = 8 MiB size (2990-2991); allocBytes 3028, releaseBytes 3044
 *   layers : createLayer 3050 (handle from nextHandle=1), deleteLayer 3117 area, getLayerBuffer, activeLayer, ensureScreenLayer
 *   canvas : createCanvas (header num_123=32 bytes + pixels), canvasBuffer returns header address
 *   fill   : fillRect 3442 (clip rect, RGB565, no alpha)
 *   flush  : flushLayer 3970 (row/column clip to screen, transparent key, opacity 100 copy), flushLayers 3955
 *   fn_218 : flush handle list parser (8570)
 * Pixel format: RGB565 little-endian, row-major, stride = layer width (no padding).
 * Not ported (must throw): opacity != 100 blend (fn_92 helpers), set_clip/reset_clip, create_layer_ex with external buffer,
 *   canvas delete, alpha canvases, text, images, blt.
 */
public final class Gfx {
    public static final int ARENA_BASE = 0x60000000;
    public static final int ARENA_SIZE = 8 * 1024 * 1024;
    public static final int HEADER = 32;
    public static final int NONE = -1;
    public static final int MAX_DIM = 4096;

    public static final class Layer {
        public final int handle, x, y, w, h, buf, bytes;
        public int transparent;           // mutable: vm_graphic_layer_set_trans_color
        public final int[] clip;          // x, y, w, h
        public int opacity = 100;
        /** true when the pixel buffer belongs to the guest (vm_graphic_create_layer_ex): never freed here. */
        public boolean external;
        Layer(int handle, int x, int y, int w, int h, int buf, int transparent, int bytes) {
            this.handle = handle; this.x = x; this.y = y; this.w = w; this.h = h;
            this.buf = buf; this.transparent = transparent; this.bytes = bytes;
            this.clip = new int[]{0, 0, w, h};
        }
    }
    public static final class Canvas {
        public final int header, buf, w, h, bytes;
        public int transparent;           // transparentColor (-1 = none); set by setCanvasTransparentColor
        public byte[] alpha;              // per-pixel 0/255 mask from a decoded image, or null
        Canvas(int header, int buf, int w, int h, int bytes, int transparent) {
            this.header = header; this.buf = buf; this.w = w; this.h = h; this.bytes = bytes; this.transparent = transparent;
        }
    }

    public final RawMem mem;
    public final int sw, sh;
    public final int[] fb565;             // host framebuffer, RGB565 values
    private int arenaTop = ARENA_BASE;
    private final Vector freeBlocks = new Vector();   // of int[] {addr, bytes}
    public final IntMap layers = new IntMap();        // handle to Layer
    public final IntMap layersByBuf = new IntMap();   // buffer address to Layer
    public final IntMap canvases = new IntMap();      // header address to Canvas
    private int active = NONE, nextHandle = 1, screenLayerHandle = NONE;
    public int flushCount;
    /** size of the handle list of each vm_graphic_flush_layer call (flushCount counts layers, not calls) */
    public final IntList flushListSizes = new IntList();
    public boolean dirty;
    public int currentColor = 65535;
    public long bytesAllocated, bytesReleased;

    /** Size of the graphics arena in bytes (layers, canvases, images). */
    public final int arenaSize;

    public Gfx(RawMem mem, int sw, int sh) { this(mem, sw, sh, ARENA_SIZE); }

    public Gfx(RawMem mem, int sw, int sh, int arenaBytes) {
        if (arenaBytes < 4096 || arenaBytes > ARENA_SIZE) throw new IllegalArgumentException(Str.of("arena bytes ", Str.i(arenaBytes)));
        this.mem = mem;
        this.sw = sw;
        this.sh = sh;
        this.arenaSize = arenaBytes;
        this.fb565 = new int[sw * sh];
        mem.map(ARENA_BASE, arenaBytes, false);
    }

    /** Bytes of the arena handed out so far (bump pointer). */
    public int arenaUsed() { return arenaTop - ARENA_BASE; }

    // ---- arena (allocBytes 3028 / releaseBytes 3044) ----
    /** Returns the block address, or throws "graphics arena exhausted" like MRE runtime. */
    public int allocBytes(int n) {
        int need = (n + 3) & ~3;
        if (need <= 0) throw new IllegalStateException("graphics arena exhausted");
        // best fit among free blocks; the remainder of a larger block goes back to the free list
        int best = -1, bestBytes = Integer.MAX_VALUE;
        for (int i = 0; i < freeBlocks.size(); i++) {
            int[] b = (int[]) freeBlocks.elementAt(i);
            if (b[1] >= need && b[1] < bestBytes) { best = i; bestBytes = b[1]; }
        }
        if (best >= 0) {
            bytesAllocated += need;
            int[] taken = (int[]) freeBlocks.elementAt(best);
            freeBlocks.removeElementAt(best);
            if (taken[1] > need) insertFree(taken[0] + need, taken[1] - need);
            return taken[0];
        }
        int top = arenaTop;
        long end = (long) top + need;
        if (end - ARENA_BASE > arenaSize) throw new IllegalStateException("graphics arena exhausted");
        arenaTop = (int) end;
        bytesAllocated += need;
        return top;
    }

    /** Frees a block; neighbours are merged, and a block touching arenaTop gives its space back to the bump pointer. */
    public void releaseBytes(int addr, int bytes) {
        if (bytes <= 0 || addr < ARENA_BASE) return;
        int need = (bytes + 3) & ~3;
        bytesReleased += need;
        insertFree(addr, need);
        // return trailing free space to the bump pointer
        while (freeBlocks.size() > 0) {
            int[] last = (int[]) freeBlocks.elementAt(freeBlocks.size() - 1);
            if (last[0] + last[1] != arenaTop) break;
            arenaTop = last[0];
            freeBlocks.removeElementAt(freeBlocks.size() - 1);
        }
    }

    /** Inserts a free block sorted by address and merges it with adjacent free blocks. */
    private void insertFree(int addr, int bytes) {
        int idx = 0;
        while (idx < freeBlocks.size() && ((int[]) freeBlocks.elementAt(idx))[0] < addr) idx++;
        int[] blk = new int[]{addr, bytes};
        // merge with the previous block
        if (idx > 0) {
            int[] prev = (int[]) freeBlocks.elementAt(idx - 1);
            if (prev[0] + prev[1] == blk[0]) {
                prev[1] += blk[1];
                blk = prev;
                idx--;
                freeBlocks.removeElementAt(idx);
            }
        }
        // merge with the next block
        if (idx < freeBlocks.size()) {
            int[] next = (int[]) freeBlocks.elementAt(idx);
            if (blk[0] + blk[1] == next[0]) {
                blk[1] += next[1];
                freeBlocks.removeElementAt(idx);
            }
        }
        freeBlocks.insertElementAt(blk, idx);
    }

    /** Bytes currently held by free blocks (for tests and diagnostics). */
    public int freeBytesInList() {
        int t = 0;
        for (int i = 0; i < freeBlocks.size(); i++) t += ((int[]) freeBlocks.elementAt(i))[1];
        return t;
    }

    public int arenaTop() { return arenaTop; }
    public int freeBlockCount() { return freeBlocks.size(); }

    /** Layer by handle, or null. */
    public Layer layer(int h) { return (Layer) layers.get(h); }
    /** Canvas by header address, or null. */
    /** imageWidth: canvas width, else layer width; 0 when unknown. */
    public int imageWidth(int h) { Canvas c = canvas(h); if (c != null) return c.w; Layer l = layer(h); return l != null ? l.w : 0; }
    /** imageHeight: canvas height, else layer height; 0 when unknown. */
    public int imageHeight(int h) { Canvas c = canvas(h); if (c != null) return c.h; Layer l = layer(h); return l != null ? l.h : 0; }
        public Canvas canvas(int h) { return (Canvas) canvases.get(h); }
    /** All layers in creation order. */
    public Layer[] layerArray() {
        Layer[] r = new Layer[layers.size()];
        for (int i = 0; i < r.length; i++) r[i] = (Layer) layers.valueAt(i);
        return r;
    }
    /** All canvases in creation order. */
    public Canvas[] canvasArray() {
        Canvas[] r = new Canvas[canvases.size()];
        for (int i = 0; i < r.length; i++) r[i] = (Canvas) canvases.valueAt(i);
        return r;
    }

    // ---- layers ----
    /** createLayer 3050: returns handle (starts at 1) or -1. */
    public int createLayer(int x, int y, int w, int h, int transparent) {
        if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM || (long) w * h * 2 > arenaSize) return NONE;
        int bytes = (w * h * 2 + 3) & ~3;
        int buf = allocBytes(bytes);
        int handle = nextHandle++;
        Layer l = new Layer(handle, x, y, w, h, buf, transparent, bytes);
        layers.put(handle, l);
        layersByBuf.put(buf, l);
        if (active == NONE) active = handle;
        return handle;
    }

    /** deleteLayer (MRE runtime): -1 if absent; releases the arena block; screen and active handles updated. */
    public int deleteLayer(int handle) {
        Layer l = (Layer) layers.remove(handle);
        if (l == null) return NONE;
        layersByBuf.remove(l.buf);
        if (!l.external) releaseBytes(l.buf, l.bytes);
        if (screenLayerHandle == handle) screenLayerHandle = NONE;
        if (active == handle) active = layers.isEmpty() ? NONE : layers.firstKey();
        return 0;
    }

    public int activeLayer(int handle) {
        if (handle != NONE && !layers.containsKey(handle)) return NONE;
        active = handle;
        return 0;
    }

    public int activeHandle() { return active; }

    public int drawTarget() { return layers.containsKey(active) ? active : screenLayerHandle; }

    /** ensureScreenLayer 3150-ish: creates the full-screen layer when needed. */
    public int ensureScreenLayer() {
        if (screenLayerHandle != NONE) return screenLayerHandle;
        int prevActive = active;
        if (layers.containsKey(prevActive)) { screenLayerHandle = prevActive; return screenLayerHandle; }
        int v = createLayer(0, 0, sw, sh, NONE);
        if (v != NONE) {
            screenLayerHandle = v;
            if (prevActive == NONE) active = NONE;
        }
        return v;
    }

    public int screenBufferAddress() {
        Layer l = layer(screenLayerHandle);
        return l != null ? l.buf : 0;
    }

    /** getLayerBuffer: layer buffer address, or 0. Handle 0 means the draw target. */
    public int getLayerBuffer(int handle) {
        Layer l = layer(handle);
        if (l != null) return l.buf;
        if (handle == 0) {
            Layer t = layer(drawTarget());
            if (t != null) return t.buf;
        }
        return 0;
    }

    // ---- canvas (createCanvas) ----
    /** createCanvas: header (32 bytes) followed by w*h*2 pixels; returns the header address or -1. */
    public int createCanvas(int w, int h, int transparent) {
        if (w <= 0 || h <= 0 || ((long) w * h + 16) * 2 > arenaSize) return NONE;
        int bytes = (HEADER + w * h * 2 + 3) & ~3;
        int header = allocBytes(bytes);
        int buf = header + HEADER;
        canvases.put(header, new Canvas(header, buf, w, h, bytes, transparent));
        return header;
    }

    /** canvasBuffer: returns the canvas header address (MRE runtime returns header ?? buf), or 0. */
    /** Canvas found by header address or by pixel-buffer address (surfacesByHandle / surfacesByAddr). */
    public Canvas canvasAny(int handle) {
        Canvas c = canvas(handle);
        if (c != null) return c;
        for (Canvas x : canvasArray()) if (x.buf == handle) return x;
        return null;
    }

    /**
     * setCanvasTransparentColor: stores color & 0xFFFF (or -1) as the canvas's key colour.
     * The alpha mask is left untouched; per-pixel alpha from loadImage still applies.
     * Returns 0, or -1 when no canvas has the handle.
     */
    public int setCanvasTransparentColor(int handle, int color) {
        Canvas c = canvasAny(handle);
        if (c == null) return NONE;
        c.transparent = color < 0 ? NONE : color & 0xFFFF;
        return 0;
    }

    /** fn_89: RGB888 -> RGB565 (clamp each channel, scale with rounding). */
    public static int rgb565(int r, int g, int b) {
        int rr = (clamp8(r) * 31 + 127) / 255, gg = (clamp8(g) * 63 + 127) / 255, bb = (clamp8(b) * 31 + 127) / 255;
        return ((rr << 11) | (gg << 5) | bb) & 0xFFFF;
    }

    static int clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : v & 255; }

    /**
     * loadImage: decodes an image, creates a canvas of its size, uploads RGB565,
     * copies the alpha mask. Returns the canvas handle, or 0 when decoding or allocation fails.
     */
    public int loadImage(byte[] data) {
        GifDecoder.Result r = PngDecoder.isPng(data) ? PngDecoder.decode(data)
                : BmpDecoder.isBmp(data) ? BmpDecoder.decode(data) : GifDecoder.decode(data);
        if (r == null) {
            // MediaTek AB2 (signature 34 01) is not decoded yet. Return an empty fully transparent 16x16 canvas
            // instead of 0, so the game does not dereference NULL. The picture is missing; undecodedAb2 counts it.
            if (data.length >= 2 && (data[0] & 0xFF) == 0x34 && (data[1] & 0xFF) == 0x01) return placeholderAb2();
            return 0;
        }
        int h = createCanvas(r.width, r.height, NONE);
        if (h == NONE) return 0;
        Canvas c = canvas(h);
        for (int i = 0; i < r.pixels.length; i++) mem.w16(c.buf + 2 * i, r.pixels[i]);
        if (r.transparentColor565 >= 0) c.transparent = r.transparentColor565;
        // A decoded mask wins. Without one, magenta pixels (the MRE transparent key) become transparent.
        byte[] alpha = r.alpha != null ? r.alpha : magentaKeyAlpha(r.pixels);
        if (alpha == null) {
            c.alpha = null;
        } else {
            c.alpha = new byte[alpha.length];
            System.arraycopy(alpha, 0, c.alpha, 0, alpha.length);
        }
        dirty = true;
        return h;
    }

    /** The MRE transparent key in RGB565: magenta (255, 0, 255). */
    public static final int MAGENTA_565 = 0xF81F;

    /**
     * Alpha mask for a decoded image with no mask of its own: 0 where the pixel is the magenta key, 255 elsewhere.
     * Null when no pixel has the key, so opaque images keep no mask.
     */
    public static byte[] magentaKeyAlpha(int[] px) {
        boolean any = false;
        for (int p : px) {
            if ((p & 0xFFFF) == MAGENTA_565) {
                any = true;
                break;
            }
        }
        if (!any) {
            return null;
        }
        byte[] a = new byte[px.length];
        for (int i = 0; i < px.length; i++) {
            a[i] = (byte) ((px[i] & 0xFFFF) == MAGENTA_565 ? 0 : 255);
        }
        return a;
    }

    /** Number of AB2 images replaced by the empty placeholder (not decoded). */
    public static int undecodedAb2;

    private int placeholderAb2() {
        int h = createCanvas(16, 16, NONE);
        if (h == NONE) return 0;
        Canvas c = canvas(h);
        c.alpha = new byte[16 * 16];      // all zero: fully transparent
        undecodedAb2++;
        dirty = true;
        return h;
    }

    /** getImageBuffer: buffer of a canvas handle (header key) or of a layer; 0 otherwise. */
    public int getImageBuffer(int handle) {
        Canvas c = canvas(handle);
        if (c != null) return c.buf;
        Layer l = layer(handle);
        return l != null ? l.buf : 0;
    }

    /** releaseCanvas: removes the canvas and frees its block. */
    public int releaseCanvas(int handle) {
        Canvas c = canvasAny(handle);
        if (c == null) return NONE;
        canvases.remove(c.header);
        releaseBytes(c.header, c.bytes);
        return 0;
    }

    // ---- clip ----
    /** resolveLayerHandle (3172): 0, -1 or NONE map to the draw target. */
    public int resolveLayerHandle(int h) { return (h == 0 || h == NONE) ? drawTarget() : h; }

    private static void setClipRect(Layer l, int x1, int y1, int x2, int y2) {
        if (x2 <= x1 || y2 <= y1) { l.clip[0] = 0; l.clip[1] = 0; l.clip[2] = l.w; l.clip[3] = l.h; return; }
        int vx = Math.min(Math.max(x1, 0), l.w - 1);
        int vy = Math.min(Math.max(y1, 0), l.h - 1);
        l.clip[0] = vx;
        l.clip[1] = vy;
        l.clip[2] = Math.min(Math.max(x2 - vx + 1, 1), l.w - vx);
        l.clip[3] = Math.min(Math.max(y2 - vy + 1, 1), l.h - vy);
    }

    private static void resetClipRect(Layer l) { l.clip[0] = 0; l.clip[1] = 0; l.clip[2] = l.w; l.clip[3] = l.h; }

    public int setClip(int x1, int y1, int x2, int y2) {
        Layer l = layer(drawTarget());
        if (l == null) return NONE;
        setClipRect(l, x1, y1, x2, y2);
        return 0;
    }

    public int resetClip() {
        Layer l = layer(drawTarget());
        if (l == null) return NONE;
        resetClipRect(l);
        return 0;
    }

    public int setLayerClip(int handle, int x1, int y1, int x2, int y2) {
        Layer l = layer(resolveLayerHandle(handle));
        if (l == null) return NONE;
        setClipRect(l, x1, y1, x2, y2);
        return 0;
    }

    public int resetLayerClip(int handle) {
        Layer l = layer(resolveLayerHandle(handle));
        if (l == null) return NONE;
        resetClipRect(l);
        return 0;
    }

    // ---- blend and blt ----
    /** fn_90: RGB565 -> expanded 8-bit channels {r, g, b}. */
    static int[] expand565(int c) {
        int v = c & 0xFFFF;
        int r5 = (v >>> 11) & 31, g6 = (v >>> 5) & 63, b5 = v & 31;
        return new int[] {(r5 << 3) | (r5 >>> 2), (g6 << 2) | (g6 >>> 4), (b5 << 3) | (b5 >>> 2)};
    }

    /** fn_92: alpha blend of src over dst, alpha clamped to 0..255; 0 keeps dst, 255 takes src. */
    public static int blend(int dst, int src, int alpha) {
        int a = alpha < 0 ? 0 : alpha > 255 ? 255 : alpha;
        if (a <= 0) return dst & 0xFFFF;
        if (a >= 255) return src & 0xFFFF;
        int inv = 255 - a;
        int[] s = expand565(src), d = expand565(dst);
        return rgb565((s[0] * a + d[0] * inv + 127) / 255, (s[1] * a + d[1] * inv + 127) / 255, (s[2] * a + d[2] * inv + 127) / 255);
    }

    /** Surface fields used by blt, read from a Layer or a Canvas (null when the handle is unknown). */
    private static final class Surf {
        final int buf, w, h, trans;
        final int[] clip;   // null for a canvas (MRE runtime canvas.clip is null): full surface
        final byte[] alpha;
        Surf(int buf, int w, int h, int trans, int[] clip, byte[] alpha) {
            this.buf = buf; this.w = w; this.h = h; this.trans = trans; this.clip = clip; this.alpha = alpha;
        }
    }

    private Surf surf(int handle) {
        Object o = surface(handle);
        if (o instanceof Layer) { Layer l = (Layer) o; return new Surf(l.buf, l.w, l.h, l.transparent, l.clip, null); }
        if (o instanceof Canvas) { Canvas c = (Canvas) o; return new Surf(c.buf, c.w, c.h, c.transparent, null, c.alpha); }
        return null;
    }

    /**
     * vm_graphic_mirror / vm_graphic_rotate, ported from the uploaded fpmre-based MreGfx.turn.
     * mode 1 = mirror left-right, 2 = flip top-bottom, 90/180/270 = rotate clockwise.
     * Source pixels equal to the source transparent colour are skipped. Source is copied first, so dst may equal src.
     */
    /** Pixel read (RGB565). -1 for a missing surface or an out-of-bounds point. Clip is not applied to reads. */
    public int getPixel(int handle, int x, int y) {
        Object s = surface(handle);
        int buf, w, h;
        if (s instanceof Layer) { Layer l = (Layer) s; buf = l.buf; w = l.w; h = l.h; }
        else if (s instanceof Canvas) { Canvas c = (Canvas) s; buf = c.buf; w = c.w; h = c.h; }
        else return NONE;
        if (x < 0 || y < 0 || x >= w || y >= h) return NONE;
        return mem.r16(buf + (y * w + x) * 2) & 0xFFFF;
    }

    /** Sets the transparent colour of a layer. -1 for a missing layer. */
    public int setLayerTransparent(int handle, int color) {
        Layer l = layer(handle);
        if (l == null) return NONE;
        l.transparent = color;
        return 0;
    }

    /** Byte size of a layer pixel buffer (w*h*2 rounded to 4). -1 for a missing layer. */
    public int layerBufferSize(int handle) { Layer l = layer(handle); return l == null ? NONE : l.bytes; }

    /** Byte size of a canvas pixel data (w*h*2, header excluded). -1 for a missing canvas. */
    public int canvasBufferSize(int handle) { Canvas c = canvasAny(handle); return c == null ? NONE : c.w * c.h * 2; }

    /** Surface bytes for a layer or canvas handle, with the clip rectangle (full surface for canvases). Returns null when missing. */
    private Object[] target(int handle) {
        Object s = surface(handle);
        if (s instanceof Layer) { Layer l = (Layer) s; return new Object[]{ new Integer(l.buf), new Integer(l.w), new Integer(l.h), l.clip }; }
        if (s instanceof Canvas) { Canvas c = (Canvas) s; return new Object[]{ new Integer(c.buf), new Integer(c.w), new Integer(c.h), null }; }
        return null;
    }

    /** cleanSurface: fills the whole surface with one 16-bit colour; -1 for a missing surface. */
    public int cleanSurface(int handle, int color) {
        Object[] tg = target(handle);
        if (tg == null) return NONE;
        int buf = ((Integer) tg[0]).intValue(), w = ((Integer) tg[1]).intValue(), h = ((Integer) tg[2]).intValue();
        int c16 = color & 0xFFFF, n = w * h;
        for (int i = 0; i < n; i++) mem.w16(buf + i * 2, c16);
        return 0;
    }

    /** fillEllipseBuffer: ellipse inscribed in (x,y,w,h), clipped; pixel centres tested as in MRE runtime. */
    public int fillEllipse(int handle, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return 0;
        Object[] tg = target(handle);
        if (tg == null) return NONE;
        int buf = ((Integer) tg[0]).intValue(), sw = ((Integer) tg[1]).intValue(), sh = ((Integer) tg[2]).intValue();
        int[] c = (int[]) tg[3];
        if (c == null) c = new int[]{0, 0, sw, sh};
        int c16 = color & 0xFFFF;
        double rx = w / 2.0, ry = h / 2.0;
        int y0 = Math.max(Math.max(y, c[1]), 0), y1 = Math.min(Math.min(y + h - 1, c[1] + c[3] - 1), sh - 1);
        int x0 = Math.max(Math.max(x, c[0]), 0), x1 = Math.min(Math.min(x + w - 1, c[0] + c[2] - 1), sw - 1);
        for (int yy = y0; yy <= y1; yy++) {
            double dy = yy + 0.5 - (y + ry);
            for (int xx = x0; xx <= x1; xx++) {
                double dx = xx + 0.5 - (x + rx);
                if (dx * dx / (rx * rx) + dy * dy / (ry * ry) > 1) continue;
                mem.w16(buf + (yy * sw + xx) * 2, c16);
            }
        }
        return 0;
    }

    /** gradientPaintRect: linear / radial blend between two 16-bit colours, mode = low 3 bits. */
    public int gradientPaintRect(int handle, int x1, int y1, int x2, int y2, int c1, int c2, int mode) {
        Object[] tg = target(handle);
        if (tg == null) return NONE;
        int buf = ((Integer) tg[0]).intValue(), sw = ((Integer) tg[1]).intValue(), sh = ((Integer) tg[2]).intValue();
        int[] c = (int[]) tg[3];
        if (c == null) c = new int[]{0, 0, sw, sh};
        int d = Math.max(Math.max(Math.min(x1, x2), 0), c[0]);
        int yTop = Math.max(Math.max(Math.min(y1, y2), 0), c[1]);
        int x = Math.min(Math.min(Math.max(x1, x2), sw - 1), c[0] + c[2] - 1);
        int p = Math.min(Math.min(Math.max(y1, y2), sh - 1), c[1] + c[3] - 1);
        if (d > x || yTop > p) return 0;
        int[] g = ie(c1 & 0xFFFF), m = ie(c2 & 0xFFFF);
        double yy = Math.max(x - d, 1), vv = Math.max(p - yTop, 1);
        for (int M = yTop; M <= p; M++) {
            for (int L = d; L <= x; L++) {
                double R = L - d, E = M - yTop, B;
                switch (mode & 7) {
                    case 0: B = R / yy; break;
                    case 1: B = E / vv; break;
                    case 2: B = (R + E) / (yy + vv); break;
                    case 3: B = (yy - R + E) / (yy + vv); break;
                    default: B = Math.max(Math.abs(R - yy / 2), Math.abs(E - vv / 2)) / Math.max(yy, vv) / 2;
                }
                if (B >= 0) { if (B > 1) B = 1; } else B = 0;
                int cr = clampTrunc(g[0] + (m[0] - g[0]) * B), cg = clampTrunc(g[1] + (m[1] - g[1]) * B), cb = clampTrunc(g[2] + (m[2] - g[2]) * B);
                mem.w16(buf + (M * sw + L) * 2, rgb565(cr, cg, cb));
            }
        }
        return 0;
    }

    /** Ie: RGB565 to 8-bit channels, bit-replicated. */
    static int[] ie(int e) {
        int r = (e >>> 11) & 31, gr = (e >>> 5) & 63, b = e & 31;
        return new int[]{ (r << 3) | (r >>> 2), (gr << 2) | (gr >>> 4), (b << 3) | (b >>> 2) };
    }

    /** Mt: clamp to 0..255 then truncate. */
    static int clampTrunc(double v) { return v < 0 ? 0 : v > 255 ? 255 : (int) v; }

    /** canvasFrameCount: 1 when the address is a canvas buffer, else 0. */
    public int canvasFrameCount(int buf) {
        for (int i = 0; i < canvases.size(); i++) {
            Canvas c = (Canvas) canvases.valueAt(i);
            if (c != null && c.buf == buf) return 1;
        }
        return 0;
    }

    /** drawImageFromMemory: decode the bytes into a temporary image, blit it, release it. */
    public int drawImageFromMemory(int dst, int x, int y, byte[] data) {
        if (data == null || data.length == 0) return -1;
        int img = loadImage(data);
        if (img == 0 || img == NONE) return -1;
        try {
            Canvas src = canvasAny(img);
            if (src == null) return -1;
            return blt(dst, x, y, img, 0, 0, src.w, src.h);
        } finally {
            releaseCanvas(img);
        }
    }

    /** Number of live layers (IntMap size). */
    public int layerCount() { return layers.size(); }

    public int turn(int dstH, int dx, int dy, int srcH, int mode) {
        Surf d = surf(dstH), t = surf(srcH);
        if (d == null || t == null || t.w <= 0 || t.h <= 0) return NONE;
        int w = t.w, h = t.h;
        int[] src = new int[w * h];
        for (int i = 0; i < src.length; i++) src[i] = mem.r16(t.buf + i * 2) & 0xFFFF;
        boolean key = t.trans >= 0;
        int k = t.trans & 0xFFFF;
        int cx = 0, cy = 0, cw = d.w, ch = d.h;
        if (d.clip != null) { cx = d.clip[0]; cy = d.clip[1]; cw = d.clip[2]; ch = d.clip[3]; }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = src[y * w + x];
                if (key && c == k) continue;
                int u = x, v = y;
                if (mode == 1) u = w - 1 - x;
                else if (mode == 2) v = h - 1 - y;
                else if (mode == 90) { u = h - 1 - y; v = x; }
                else if (mode == 180) { u = w - 1 - x; v = h - 1 - y; }
                else if (mode == 270) { u = y; v = w - 1 - x; }
                int px = dx + u, py = dy + v;
                if (px < cx || py < cy || px >= cx + cw || py >= cy + ch || px >= d.w || py >= d.h) continue;
                mem.w16(d.buf + (py * d.w + px) * 2, c);
            }
        }
        return 0;
    }

    /**
     * vm_graphic_blt. Arguments: dst handle, dst x, dst y, src handle, src x, src y,
     * width, height (the ninth argument is unused by the body and not passed here).
     * Returns 0, or -1 for unknown surfaces or non-positive size.
     */
    public int blt(int dstH, int dstX, int dstY, int srcH, int srcX, int srcY, int w, int h) {
        Surf d = surf(dstH), t = surf(srcH);
        if (d == null || t == null || w <= 0 || h <= 0) return NONE;
        int cx = 0, cy = 0, cw = d.w, ch = d.h;
        if (d.clip != null) { cx = d.clip[0]; cy = d.clip[1]; cw = d.clip[2]; ch = d.clip[3]; }
        int y0 = Math.max(0, Math.max(-srcY, Math.max(-dstY, cy - dstY)));
        int y1 = Math.min(h, Math.min(t.h - srcY, Math.min(d.h - dstY, cy + ch - dstY)));
        int x0 = Math.max(0, Math.max(-srcX, Math.max(-dstX, cx - dstX)));
        int x1 = Math.min(w, Math.min(t.w - srcX, Math.min(d.w - dstX, cx + cw - dstX)));
        if (y0 >= y1 || x0 >= x1) return 0;
        boolean sameBuf = t.buf == d.buf;
        int rowsN = y1 - y0;
        boolean vOverlap = sameBuf && dstY < srcY + rowsN && srcY < dstY + rowsN;
        int[] rows = new int[rowsN];
        for (int i = 0; i < rowsN; i++) rows[i] = y0 + i;
        if (vOverlap && dstY > srcY) for (int i = 0; i < rowsN / 2; i++) { int tmp = rows[i]; rows[i] = rows[rowsN - 1 - i]; rows[rowsN - 1 - i] = tmp; }
        for (int ri = 0; ri < rows.length; ri++) {
            int row = rows[ri];
            int srcRow = (srcY + row) * t.w;
            int dstRow = (dstY + row) * d.w;
            for (int col = x0; col < x1; col++) {
                int sIdx = srcRow + srcX + col;
                int px = mem.r16(t.buf + sIdx * 2) & 0xFFFF;
                int a;
                if (t.alpha != null) {
                    a = t.alpha[sIdx] & 0xFF;
                    if (a == 0) continue;
                } else {
                    a = 255;
                    if (t.trans >= 0 && px == (t.trans & 0xFFFF)) continue;
                }
                int dAddr = d.buf + (dstRow + dstX + col) * 2;
                mem.w16(dAddr, a >= 255 ? px : blend(mem.r16(dAddr) & 0xFFFF, px, a));
            }
        }
        dirty = true;
        return 0;
    }

    public int canvasBuffer(int handle) {
        Canvas c = canvas(handle);
        return c != null ? c.header : 0;
    }

    // ---- surface lookup (surface 3090-ish) ----
    public Object surface(int handle) {
        if (handle == 0 || handle == NONE) return layer(drawTarget());
        Layer l = (Layer) layersByBuf.get(handle);
        if (l != null) return l;
        Canvas c = canvas(handle);
        if (c != null) return c;
        return layer(handle);
    }

    // ---- drawing ----
    /** fillRect 3442: clip to the surface clip and bounds; writes RGB565 with no alpha. Returns 0 or -1. */
    /** createLayer with a guest-supplied buffer (layer_ex; MRE runtime createLayer k != -1). Falls back to allocation. */
    public int createLayerExternal(int x, int y, int w, int h, int transparent, int ext) {
        if (ext == 0 || w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM || !mem.mapped(ext, w * h * 2))
            return createLayer(x, y, w, h, transparent);
        int handle = nextHandle++;
        Layer l = new Layer(handle, x, y, w, h, ext, transparent, 0);
        l.external = true;
        layers.put(handle, l);
        layersByBuf.put(ext, l);
        if (active == NONE) active = handle;
        return handle;
    }

    /** drawLineBuffer / drawLineOnSurface: Bresenham, same clip rule and stop rule as MRE runtime. */
    public int drawLine(int handle, int x1, int y1, int x2, int y2, int color) {
        int hd = (handle == 0 || handle == NONE) ? drawTarget() : handle;
        Object s = surface(hd);
        int buf, sw_, sh_, cx, cy, cw, ch;
        if (s instanceof Layer) {
            Layer l = (Layer) s;
            buf = l.buf; sw_ = l.w; sh_ = l.h;
            cx = l.clip[0]; cy = l.clip[1]; cw = l.clip[2]; ch = l.clip[3];
        } else if (s instanceof Canvas) {
            Canvas c0 = (Canvas) s;
            buf = c0.buf; sw_ = c0.w; sh_ = c0.h;
            cx = 0; cy = 0; cw = c0.w; ch = c0.h;
        } else {
            return NONE;
        }
        int l = x1, u = y1, c = x2, yEnd = y2;
        int d = Math.abs(c - l), sx = l < c ? 1 : -1;
        int x = -Math.abs(yEnd - u), sy = u < yEnd ? 1 : -1;
        int g = d + x;
        int px = color & 0xFFFF;
        while (l >= cx && u >= cy && l < cx + cw && u < cy + ch && l >= 0 && u >= 0 && l < sw_ && u < sh_) {
            mem.w16(buf + (u * sw_ + l) * 2, px);
            if (l == c && u == yEnd) break;
            int v = 2 * g;
            if (v >= x) { g += x; l += sx; }
            if (v <= d) { g += d; u += sy; }
        }
        return 0;
    }

    /** setPixelOnSurface: -1 for a missing surface or an out-of-bounds point; clipped points return 0 untouched. */
    public int setPixel(int handle, int x, int y, int color) {
        Object s = surface(handle);
        int buf, sw_, sh_;
        int[] clip = null;
        if (s instanceof Layer) { Layer l = (Layer) s; buf = l.buf; sw_ = l.w; sh_ = l.h; clip = l.clip; }
        else if (s instanceof Canvas) { Canvas c0 = (Canvas) s; buf = c0.buf; sw_ = c0.w; sh_ = c0.h; }
        else return NONE;
        if (x < 0 || y < 0 || x >= sw_ || y >= sh_) return NONE;
        if (clip != null && (x < clip[0] || y < clip[1] || x >= clip[0] + clip[2] || y >= clip[1] + clip[3])) return 0;
        mem.w16(buf + (y * sw_ + x) * 2, color & 0xFFFF);
        return 0;
    }

    /** drawRectBuffer: four 1-pixel fills. Early return for an empty rect is 1 (MRE runtime returns true). */
    public int drawRect(int handle, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return 1;
        fillRect(handle, x, y, w, 1, color);
        fillRect(handle, x, y + h - 1, w, 1, color);
        fillRect(handle, x, y, 1, h, color);
        return fillRect(handle, x + w - 1, y, 1, h, color);
    }

    /** drawRoundRectBuffer: outline of a rounded rectangle, clipped per pixel. */
    public int drawRoundRect(int handle, int x, int y, int w, int h, int rad, int color) {
        if (w <= 0 || h <= 0) return 0;
        Object s = surface(handle);
        int buf, sw_, sh_, hx, hy, hw, hh;
        if (s instanceof Layer) {
            Layer l = (Layer) s; buf = l.buf; sw_ = l.w; sh_ = l.h;
            hx = l.clip[0]; hy = l.clip[1]; hw = l.clip[2]; hh = l.clip[3];
        } else if (s instanceof Canvas) {
            Canvas c0 = (Canvas) s; buf = c0.buf; sw_ = c0.w; sh_ = c0.h;
            hx = 0; hy = 0; hw = c0.w; hh = c0.h;
        } else return NONE;
        int c = Math.min(Math.max(rad, 0), Math.min(w, h) >> 1);
        if (c == 0) return drawRect(handle, x, y, w, h, color);
        int px = color & 0xFFFF;
        for (int g = x + c; g < x + w - c; g++) { plot(buf, sw_, sh_, hx, hy, hw, hh, g, y, px); plot(buf, sw_, sh_, hx, hy, hw, hh, g, y + h - 1, px); }
        for (int g = y + c; g < y + h - c; g++) { plot(buf, sw_, sh_, hx, hy, hw, hh, x, g, px); plot(buf, sw_, sh_, hx, hy, hw, hh, x + w - 1, g, px); }
        int cc = c * c, pp = (c - 1) * (c - 1);
        for (int gg = 1; gg <= c; gg++)
            for (int mm = 1; mm <= c; mm++) {
                int d2 = mm * mm + gg * gg;
                if (d2 > cc || d2 <= pp) continue;
                plot(buf, sw_, sh_, hx, hy, hw, hh, x + c - mm, y + c - gg, px);
                plot(buf, sw_, sh_, hx, hy, hw, hh, x + w - 1 - c + mm, y + c - gg, px);
                plot(buf, sw_, sh_, hx, hy, hw, hh, x + c - mm, y + h - 1 - c + gg, px);
                plot(buf, sw_, sh_, hx, hy, hw, hh, x + w - 1 - c + mm, y + h - 1 - c + gg, px);
            }
        return 0;
    }

    private void plot(int buf, int sw_, int sh_, int hx, int hy, int hw, int hh, int gx, int gy, int px) {
        if (gx < hx || gy < hy || gx >= hx + hw || gy >= hy + hh || gx < 0 || gy < 0 || gx >= sw_ || gy >= sh_) return;
        mem.w16(buf + (gy * sw_ + gx) * 2, px);
    }

    /** fillPolygonOnSurface: even-odd scanline fill at pixel centres, clipped. */
    public int fillPolygon(int handle, int[] xs, int[] ys, int color) {
        Object s = surface(handle);
        int buf, sw_, sh_, cx, cy, cw, ch;
        if (s instanceof Layer) {
            Layer l = (Layer) s; buf = l.buf; sw_ = l.w; sh_ = l.h;
            cx = l.clip[0]; cy = l.clip[1]; cw = l.clip[2]; ch = l.clip[3];
        } else if (s instanceof Canvas) {
            Canvas c0 = (Canvas) s; buf = c0.buf; sw_ = c0.w; sh_ = c0.h;
            cx = 0; cy = 0; cw = c0.w; ch = c0.h;
        } else return NONE;
        int n = Math.min(xs.length, ys.length);
        if (n < 3) return 0;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) { if (ys[i] < minY) minY = ys[i]; if (ys[i] > maxY) maxY = ys[i]; }
        int y0 = Math.max(minY, cy);
        int y1 = Math.min(Math.min(maxY, cy + ch - 1), sh_ - 1);
        int px = color & 0xFFFF;
        double[] cross = new double[n];
        for (int yy = y0; yy <= y1; yy++) {
            double p = yy + 0.5;
            int k = 0;
            for (int m = 0; m < n; m++) {
                int j = (m + 1) % n;
                double v = ys[m], big = ys[j];
                if ((v <= p && big > p) || (big <= p && v > p)) {
                    cross[k++] = xs[m] + (p - v) / (big - v) * (xs[j] - xs[m]);
                }
            }
            for (int a = 1; a < k; a++) {                       // insertion sort of the crossings
                double key = cross[a]; int b = a - 1;
                while (b >= 0 && cross[b] > key) { cross[b + 1] = cross[b]; b--; }
                cross[b + 1] = key;
            }
            for (int q = 0; q + 1 < k; q += 2) {
                int xa = Math.max(Math.max((int) cross[q], cx), 0);
                int xb = Math.min(Math.min((int) cross[q + 1], cx + cw), sw_);
                for (int xx = xa; xx < xb; xx++) mem.w16(buf + (yy * sw_ + xx) * 2, px);
            }
        }
        return 0;
    }

    /** strokePolygonOnSurface: closed outline using drawLine. */
    public int strokePolygon(int handle, int[] xs, int[] ys, int color) {
        int n = Math.min(xs.length, ys.length);
        if (n < 2) return 0;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            drawLine(handle, xs[i], ys[i], xs[j], ys[j], color);
        }
        return 0;
    }

    public int fillRect(int handle, int x, int y, int w, int h, int color) {
        Object s = surface(handle);
        if (w <= 0 || h <= 0) return NONE;
        int buf, sw_, sh_, cx, cy, cw, ch;
        if (s instanceof Layer) {
            Layer l = (Layer) s;
            buf = l.buf; sw_ = l.w; sh_ = l.h;
            cx = l.clip[0]; cy = l.clip[1]; cw = l.clip[2]; ch = l.clip[3];
        } else if (s instanceof Canvas) {
            Canvas c0 = (Canvas) s;
            buf = c0.buf; sw_ = c0.w; sh_ = c0.h;
            cx = 0; cy = 0; cw = c0.w; ch = c0.h;
        } else {
            return NONE;
        }
        int x0 = Math.max(Math.max(x, 0), cx);
        int y0 = Math.max(Math.max(y, 0), cy);
        int x1 = Math.min(Math.min(sw_, x + w), cx + cw);
        int y1 = Math.min(Math.min(sh_, y + h), cy + ch);
        int c = color & 0xFFFF;
        for (int yy = y0; yy < y1; yy++) {
            int base = buf + (yy * sw_ + x0) * 2;
            for (int xx = x0; xx < x1; xx++) mem.w16(base + (xx - x0) * 2, c);
        }
        return 0;
    }


    // ---- flush (flushLayer 3970) ----
    /** flushLayer: copies a layer into the host RGB565 framebuffer, clipped to the screen; transparent key skipped. */
    public final Vector flushTrace = new Vector();
    public void flushLayer(int handle) {
        Layer l = layer(handle);
        if (l == null) return;
        int flushChanged = 0;
        if (l.opacity != 100) {
            throw new IllegalStateException(Str.of("layer opacity ", Str.i(l.opacity), " (blend helpers fn_92) not ported"));
        }
        for (int row = 0; row < l.h; row++) {
            int sy = l.y + row;
            if (sy < 0 || sy >= sh) continue;
            for (int col = 0; col < l.w; col++) {
                int sx = l.x + col;
                if (sx < 0 || sx >= sw) continue;
                int px = mem.r16(l.buf + (row * l.w + col) * 2) & 0xFFFF;
                if (l.transparent >= 0 && px == (l.transparent & 0xFFFF)) continue;
                if (fb565[sy * sw + sx] != px) flushChanged++;
                fb565[sy * sw + sx] = px;
            }
        }
        flushTrace.addElement(new StringBuffer("flush layer=").append(handle).append(" xywh=").append(l.x).append(',')
            .append(l.y).append(',').append(l.w).append(',').append(l.h).append(" buf=0x").append(Integer.toHexString(l.buf))
            .append(" transparent=").append(l.transparent).append(" changedFb=").append(flushChanged).toString());
        flushCount++;
        dirty = true;
    }

    public int flushLayers(int[] handles) {
        flushListSizes.add(handles.length);
        StringBuffer hs = new StringBuffer("[");
        for (int i = 0; i < handles.length; i++) { if (i > 0) hs.append(", "); hs.append(handles[i]); }
        flushTrace.addElement(hs.append(']').insert(0, "flushLayers handles=").toString());
        for (int i = 0; i < handles.length; i++) flushLayer(handles[i]);
        return 0;
    }

    public int flushActiveLayer() {
        int t = drawTarget();
        return t == NONE ? NONE : flushLayers(new int[] { t });
    }

    /** fn_218: handles for vm_graphic_flush_layer(list, count). Reads count handles from guest memory. */
    public int[] layerList(int listAddr, int count) {
        if (count <= 0) return active != NONE ? new int[] { active } : new int[0];
        int n = Math.min(count, 64);
        if (n == 1 && layers.containsKey(listAddr)) return new int[] { listAddr };
        if (!mem.mapped(listAddr, n * 4)) return layers.containsKey(listAddr) ? new int[] { listAddr } : new int[0];
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = mem.r32(listAddr + i * 4);
        return out;
    }

    /** clearLayerBg: fills the whole layer with transparent color (or 0). */
    public int clearLayerBg(int handle) {
        Layer l = layer(handle);
        if (l == null) return NONE;
        int fill = l.transparent >= 0 ? l.transparent & 0xFFFF : 0;
        int n = l.w * l.h;
        for (int i = 0; i < n; i++) mem.w16(l.buf + i * 2, fill);
        dirty = true;
        return 0;
    }

    /* ---- text (BitmapFont drawing into real surfaces, RawMem) ---- */
    public final BitmapFont font = new BitmapFont();

    /** drawTextSurface on a layer or canvas handle; -1 when the handle is unknown. */
    public int drawTextSurface(int handle, int x, int y, String text, int maxW, int color) {
        Surf t = surf(handle);
        if (t == null) return -1;
        return font.drawTextMem(mem, t.buf, t.w, t.h, t.clip, x, y, text, maxW, color);
    }

    /** drawTextLayer: 0/NONE means the current draw target. */
    public int drawTextLayer(int handle, int x, int y, String text, int maxW, int color) {
        Layer l = layer(resolveLayerHandle(handle));
        return l == null ? -1 : drawTextSurface(l.handle, x, y, text, maxW, color);
    }

    /** fillRoundRectBuffer (3588): corner radius clamped to min(w,h)/2; r=0 falls back to fillRect. */
    public int fillRoundRect(int handle, int x, int y, int w, int h, int rx, int color) {
        if (w <= 0 || h <= 0) return 0;
        Surf t = surf(handle);
        if (t == null) return -1;
        int r = Math.min(Math.max(rx, 0), Math.min(w, h) >> 1);
        if (r == 0) return fillRect(handle, x, y, w, h, color);
        int cx0 = t.clip != null ? t.clip[0] : 0, cy0 = t.clip != null ? t.clip[1] : 0;
        int cw = t.clip != null ? t.clip[2] : t.w, ch = t.clip != null ? t.clip[3] : t.h;
        int xEnd = Math.min(x + w, cx0 + cw), yEnd = Math.min(y + h, cy0 + ch);
        int r2 = r * r;
        int col = color & 0xFFFF;
        for (int yy = Math.max(y, cy0); yy < yEnd; yy++) {
            for (int xx = Math.max(x, cx0); xx < xEnd; xx++) {
                if (xx < 0 || yy < 0 || xx >= t.w || yy >= t.h) continue;
                int dx = xx < x + r ? x + r - xx : xx >= x + w - r ? xx - (x + w - 1 - r) : 0;
                int dy = yy < y + r ? y + r - yy : yy >= y + h - r ? yy - (y + h - 1 - r) : 0;
                if (dx > 0 && dy > 0 && dx * dx + dy * dy > r2) continue;
                mem.w16(t.buf + (yy * t.w + xx) * 2, col);
            }
        }
        return 0;
    }
}
