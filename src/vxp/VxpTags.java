package vxp;

/**
 * VXP tag trailer, a port of engine.js fn_48 (parse), fn_49 (u32 tag), fn_51 (screen size). CLDC 1.1 port.
 *
 * Layout (from fn_48, lines 127-147):
 *   the last 12 bytes of the file: u32 LE offset of the record list at (fileLen-12);
 *   records from offset: u32 id, u32 length, payload[length]; id 0 terminates;
 *   at most 64 records; errors: "too-small", "truncated@0x..", "oversize id=..", "no-terminator".
 * A tag whose payload is not exactly 4 bytes reads as 0 (fn_49).
 * Screen size (fn_51, lines 156-165): RESOLUTION_REQ (id 16) = width<<16 | height; 0, or a
 * width/height of 0 or above 2048, falls back to 240x320 (engine.js num_45/num_46).
 */
public final class VxpTags {
    public static final int ID_MEM_REQ = 15;
    public static final int ID_RESOLUTION_REQ = 16;
    public static final int DEFAULT_W = 240;
    public static final int DEFAULT_H = 320;
    public static final int MAX_RECORDS = 64;

    public final String error;      // "" when the trailer parsed cleanly
    public final int offset;        // record list start (fn_48 offset)
    /** Tag id to payload (values are byte[]). */
    public final IntMap map;

    private VxpTags(String error, int offset, IntMap map) {
        this.error = error;
        this.offset = offset;
        this.map = map;
    }

    /** fn_47: little-endian u32; bytes outside the array read as 0. */
    static int u32(byte[] b, int p) {
        return u8(b, p) | (u8(b, p + 1) << 8) | (u8(b, p + 2) << 16) | (u8(b, p + 3) << 24);
    }

    static int u8(byte[] b, int p) {
        return (p < 0 || p >= b.length) ? 0 : (b[p] & 0xFF);
    }

    public static VxpTags parse(byte[] f) {
        IntMap map = new IntMap();
        int len = f.length;
        if (len < 12) return new VxpTags("too-small", 0, map);
        int v = u32(f, len - 12);
        int offset = v;
        int id = -1;                       // JS starts at 4294967295 (non-zero)
        int iter = 0;
        while (id != 0 && iter++ < MAX_RECORDS) {
            if (v + 8 > len) return new VxpTags(Str.of("truncated@0x", Integer.toHexString(v)), offset, map);
            id = u32(f, v);
            int n = u32(f, v + 4);
            v += 8;
            if (id == 0) break;
            if (v + n > len) {
                return new VxpTags(Str.of("oversize id=", Str.i(id), " @0x", Integer.toHexString(v)), offset, map);
            }
            int end = v + n;
            byte[] payload = new byte[end > v ? end - v : 0];
            System.arraycopy(f, v, payload, 0, payload.length);
            map.put(id, payload);
            v += n;
        }
        String err = id != 0 ? "no-terminator" : "";
        return new VxpTags(err, offset, map);
    }

    /** Payload of a tag, or null when absent. */
    public byte[] tag(int id) { return (byte[]) map.get(id); }

    /** fn_49: u32 value of a 4-byte tag, 0 when absent or not 4 bytes. */
    public int u32Tag(int id) {
        byte[] p = tag(id);
        return (p != null && p.length == 4) ? u32(p, 0) : 0;
    }

    /** fn_51: {width, height} for the LCD; defaults 240x320 when the tag is absent or invalid. */
    public int[] screenSize() {
        int v = u32Tag(ID_RESOLUTION_REQ);
        if (v == 0) return new int[] { DEFAULT_W, DEFAULT_H };
        int w = (v >>> 16) & 0xFFFF;
        int h = v & 0xFFFF;
        if (w == 0 || h == 0 || w > 2048 || h > 2048) return new int[] { DEFAULT_W, DEFAULT_H };
        return new int[] { w, h };
    }
}
