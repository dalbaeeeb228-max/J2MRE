package mre;

/**
 * Fits a source screen into the device screen, keeping the aspect ratio, with nearest-neighbour sampling.
 * Index tables are built once per size, so painting does no divisions per pixel.
 */
public final class Layout {
    public final int sw, sh, dw, dh;
    public final int tw, th, ox, oy;
    public final int[] xmap, ymap;

    /** Scale modes: 0 fit (keeps the aspect ratio), 1 whole-number multiple, 2 stretch to the whole screen. */
    public final int mode;

    public Layout(int sw, int sh, int dw, int dh) {
        this(sw, sh, dw, dh, 0);
    }

    public Layout(int sw, int sh, int dw, int dh, int mode) {
        this.sw = sw;
        this.sh = sh;
        this.dw = dw;
        this.dh = dh;
        this.mode = mode;
        if (mode == 2) {
            tw = dw;
            th = dh;
        } else if (mode == 1 && sw > 0 && sh > 0 && dw / sw >= 1 && dh / sh >= 1) {
            int k = Math.min(dw / sw, dh / sh);
            tw = sw * k;
            th = sh * k;
        } else if ((long) dw * sh <= (long) dh * sw) {
            tw = dw;
            th = Math.max(1, (int) ((long) dw * sh / sw));
        } else {
            th = dh;
            tw = Math.max(1, (int) ((long) dh * sw / sh));
        }
        ox = (dw - tw) / 2;
        oy = (dh - th) / 2;
        xmap = new int[tw];
        for (int x = 0; x < tw; x++) xmap[x] = (int) ((long) x * sw / tw);
        ymap = new int[th];
        for (int y = 0; y < th; y++) ymap[y] = (int) ((long) y * sh / th);
    }

    /** Rows per drawRGB call so the RGB buffer stays about 4096 pixels. */
    public int rowsPerChunk() {
        int r = 4096 / Math.max(1, tw);
        return r < 1 ? 1 : (r > 16 ? 16 : r);
    }
}
