package vxp;

/** Guest address space made of mapped regions. Accesses outside a region throw IllegalStateException. */
public final class RawMem {
    public static final class Region {
        final int base;
        final byte[] data;
        final boolean code;

        Region(int base, byte[] data, boolean code) {
            this.base = base;
            this.data = data;
            this.code = code;
        }

        boolean holds(int a, int n) {
            long off = (a & 0xFFFFFFFFL) - (base & 0xFFFFFFFFL);
            return off >= 0 && off + n <= data.length;
        }
    }

    private Region[] regions = new Region[16];
    private int count;
    private Region last;

    /** Total bytes currently mapped (the real memory cost of the guest address space). */
    public long mappedBytes() {
        long n = 0;
        for (int i = 0; i < count; i++) n += regions[i].data.length;
        return n;
    }

    public Region map(int base, int size, boolean code) {
        if (size <= 0) throw new IllegalArgumentException(Str.of("size ", Str.i(size)));
        long lo = base & 0xFFFFFFFFL, hi = lo + size;
        for (int i = 0; i < count; i++) {
            Region r = regions[i];
            long rlo = r.base & 0xFFFFFFFFL, rhi = rlo + r.data.length;
            if (lo < rhi && rlo < hi) {
                throw new IllegalStateException(Str.of("overlapping map at 0x", Integer.toHexString(base)));
            }
        }
        Region r = new Region(base, new byte[size], code);
        if (count == regions.length) {
            Region[] n = new Region[count * 2];
            System.arraycopy(regions, 0, n, 0, count);
            regions = n;
        }
        regions[count++] = r;
        return r;
    }

    public void load(int base, byte[] bytes, boolean code) {
        Region r = map(base, bytes.length, code);
        System.arraycopy(bytes, 0, r.data, 0, bytes.length);
    }

    private Region find(int a, int n) {
        Region l = last;
        if (l != null && l.holds(a, n)) return l;
        for (int i = 0; i < count; i++) {
            Region r = regions[i];
            if (r.holds(a, n)) { last = r; return r; }
        }
        throw new IllegalStateException(Str.of("fault: access 0x", Integer.toHexString(a), " size ", Str.i(n)));
    }

    public boolean mapped(int a, int n) {
        for (int i = 0; i < count; i++) if (regions[i].holds(a, n)) return true;
        return false;
    }

    public boolean isCode(int a) {
        for (int i = 0; i < count; i++) if (regions[i].code && regions[i].holds(a, 1)) return true;
        return false;
    }

    public int r8(int a) { Region r = find(a, 1); return r.data[a - r.base] & 0xFF; }

    public int r16(int a) {
        Region r = find(a, 2); int o = a - r.base;
        return (r.data[o] & 0xFF) | ((r.data[o + 1] & 0xFF) << 8);
    }

    /** Instruction fetch: its own region cache, so data accesses do not evict the code region. */
    private Region lastCode;

    public int fetch32(int a) {
        Region r = lastCode;
        if (r == null || !r.holds(a, 4)) { r = find(a, 4); lastCode = r; }
        int o = a - r.base;
        return (r.data[o] & 0xFF) | ((r.data[o + 1] & 0xFF) << 8)
            | ((r.data[o + 2] & 0xFF) << 16) | ((r.data[o + 3] & 0xFF) << 24);
    }

    public int r32(int a) {
        Region r = find(a, 4); int o = a - r.base;
        return (r.data[o] & 0xFF) | ((r.data[o + 1] & 0xFF) << 8)
            | ((r.data[o + 2] & 0xFF) << 16) | ((r.data[o + 3] & 0xFF) << 24);
    }

    public void w8(int a, int v) { Region r = find(a, 1); r.data[a - r.base] = (byte) v; }

    public void w16(int a, int v) {
        Region r = find(a, 2); int o = a - r.base;
        r.data[o] = (byte) v; r.data[o + 1] = (byte) (v >>> 8);
    }

    public void w32(int a, int v) {
        Region r = find(a, 4); int o = a - r.base;
        r.data[o] = (byte) v; r.data[o + 1] = (byte) (v >>> 8);
        r.data[o + 2] = (byte) (v >>> 16); r.data[o + 3] = (byte) (v >>> 24);
    }
}
