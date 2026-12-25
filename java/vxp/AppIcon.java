package vxp;

/**
 * Game icon from the VXP "AppLogo" resource. The resource is a "VREAPPLOGO..." header followed by a GIF;
 * the GIF starts at its "GIF8" signature. Decoded with the same GIF decoder as image loading, then scaled.
 */
public final class AppIcon {
    private AppIcon() { }

    static final int ARENA = 256 * 1024;

    /** Returns the icon as ARGB pixels scaled to size x size, or null when the file has no decodable AppLogo. */
    public static int[] argb(byte[] vxp, int size) {
        if (vxp == null) return null;
        byte[] gif = appLogoGif(vxp);
        if (gif == null) return null;
        RawMem mem = new RawMem();
        Gfx g = new Gfx(mem, 1, 1, ARENA);
        int h = g.loadImage(gif);
        if (h == 0) return null;
        Gfx.Canvas c = g.canvasAny(h);
        if (c == null) return null;
        final int cw = c.w, ch = c.h, buf = c.buf, trans = c.transparent;
        int[] out = new int[size * size];
        for (int y = 0; y < size; y++) {
            int sy = y * ch / size;
            for (int x = 0; x < size; x++) {
                int sx = x * cw / size;
                int p = mem.r16(buf + 2 * (sy * cw + sx)) & 0xFFFF;
                out[y * size + x] = (p == trans) ? 0 : argbOf565(p);
            }
        }
        g.releaseCanvas(h);
        return out;
    }

    /** The GIF bytes inside the AppLogo resource, or null. Only RAW files carry AppLogo here. */
    static byte[] appLogoGif(byte[] vxp) {
        try {
            RawImage img = RawImage.parse(vxp);
            RawImage.Resource[] rs = RawImage.parseResources(img.resources);
            for (int i = 0; i < rs.length; i++) {
                if (rs[i].name.toLowerCase().indexOf("applogo") < 0) continue;
                int off = rs[i].offset, end = off + rs[i].size;
                for (int k = off; k + 4 <= end && k < off + 64; k++) {
                    if (img.resources[k] == 'G' && img.resources[k + 1] == 'I' && img.resources[k + 2] == 'F' && img.resources[k + 3] == '8') {
                        byte[] gif = new byte[end - k];
                        System.arraycopy(img.resources, k, gif, 0, gif.length);
                        return gif;
                    }
                }
            }
        } catch (Throwable t) {
            return null;
        }
        return null;
    }

    static int argbOf565(int p) {
        int r = (p >>> 11) & 31, g = (p >>> 5) & 63, b = p & 31;
        r = (r << 3) | (r >>> 2); g = (g << 2) | (g >>> 4); b = (b << 3) | (b >>> 2);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
