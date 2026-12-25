package vxp;

/**
 * ELF32 ARM segment loader (CLDC 1.1 subset). Port of KaiMRE ct.load / correctedLoadOffset / armccRwpiImageSize
 * (engine.js 4987-5130). Relocations and import resolvers are not part of this class yet.
 */
public final class ElfLoader {
    static final int PAGE = 4096;
    static final int ALLOC_LIMIT = 16 * 1024 * 1024;
    static final int ARMCC_RWPI_BASE = 8388608;

    /** Result of load(): entry in guest space, load bias, mapped range and the RWPI static base (or -1). */
    public static final class Loaded {
        public final int entry, loadBias, imageStart, imageEnd, staticBase, staticImageSize;
        Loaded(int entry, int loadBias, int imageStart, int imageEnd, int staticBase, int staticImageSize) {
            this.entry = entry; this.loadBias = loadBias; this.imageStart = imageStart; this.imageEnd = imageEnd;
            this.staticBase = staticBase; this.staticImageSize = staticImageSize;
        }
    }

    static int xr(int v) { return v & -PAGE; }
    static int ht(int v) { return (v + (PAGE - 1)) & -PAGE; }

    /** correctedLoadOffset (engine.js 4988): file offset of a PT_LOAD, moved to a section start when the layout says so. */
    static int correctedLoadOffset(ElfImage img, ElfImage.Seg seg) {
        if (seg.filesz <= 0 || img.secs.length == 0) return seg.offset;
        int cnt = 0;
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if (s.type == ElfImage.SHT_PROGBITS && (s.flags & ElfImage.SHF_ALLOC) != 0 && s.size > 0) cnt++;
        }
        ElfImage.Sec[] t = new ElfImage.Sec[cnt];
        int k = 0;
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if (s.type == ElfImage.SHT_PROGBITS && (s.flags & ElfImage.SHF_ALLOC) != 0 && s.size > 0) t[k++] = s;
        }
        for (int i = 1; i < t.length; i++) {                           // stable sort by file offset
            ElfImage.Sec key = t[i];
            int j = i - 1;
            while (j >= 0 && t[j].offset > key.offset) { t[j + 1] = t[j]; j--; }
            t[j + 1] = key;
        }
        int r = -1;
        for (int i = 0; i < t.length; i++) if (t[i].addr == seg.vaddr) { r = i; break; }
        if (r < 0) return seg.offset;
        ElfImage.Sec n = t[r];
        int a = n.offset, o = 0;
        for (int l = 0; l < t.length; l++) {
            ElfImage.Sec u = t[l];
            if (u.offset != a) {
                if (o > 0) break;
                continue;
            }
            if (!(o == 0 && l != r)) {
                o += u.size;
                a += u.size;
                if (o >= seg.filesz) break;
            }
        }
        return (o == seg.filesz && n.offset != seg.offset) ? n.offset : seg.offset;
    }

    /** armccRwpiImageSize (engine.js 4961): size of an ARM RWPI image, or 0. */
    static int armccRwpiImageSize(ElfImage img) {
        ElfImage.Sec e = null, t = null;
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if (e == null && s.name.equals("ER_RO") && s.type == ElfImage.SHT_PROGBITS
                    && (s.flags & ElfImage.SHF_ALLOC) != 0 && (s.flags & ElfImage.SHF_EXECINSTR) != 0 && s.size > 0) e = s;
        }
        if (e == null) return 0;
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if (t == null && s.name.equals("ER_RW") && s.type == ElfImage.SHT_PROGBITS
                    && (s.flags & ElfImage.SHF_ALLOC) != 0 && (s.flags & ElfImage.SHF_WRITE) != 0 && s.addr == 0 && s.size > 0) t = s;
        }
        if (t == null) return 0;
        ElfImage.Seg r = null;
        for (int i = 0; i < img.segs.length; i++) {
            ElfImage.Seg s = img.segs[i];
            if (r == null && s.type == ElfImage.PT_LOAD && s.vaddr == e.addr && s.filesz > 0) r = s;
        }
        if (r == null || t.offset < e.offset + e.size || (long) t.offset + t.size > img.bytes.length
                || r.filesz < e.size + t.size) return 0;
        int a = -1;
        boolean any = false;
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if ((s.flags & ElfImage.SHF_ALLOC) != 0 && (s.flags & ElfImage.SHF_WRITE) != 0 && s.size > 0
                    && s.addr >= 0 && s.addr < ALLOC_LIMIT) {
                long end = (long) s.addr + s.size;
                if (!any || end > a) a = (int) end;
                any = true;
            }
        }
        if (!any || a <= 0 || a > ALLOC_LIMIT) return 0;
        return a;
    }

    /** ct.load (engine.js 5010): maps the PT_LOAD segments, copies their file bytes, returns the guest entry. */
    public static Loaded load(ElfImage img, RawMem mem) {
        int cnt = 0;
        for (int i = 0; i < img.segs.length; i++) if (img.segs[i].type == ElfImage.PT_LOAD && img.segs[i].memsz > 0) cnt++;
        if (cnt == 0) throw new IllegalStateException("ELF has no PT_LOAD segment");
        ElfImage.Seg[] t = new ElfImage.Seg[cnt];
        int k = 0;
        for (int i = 0; i < img.segs.length; i++) if (img.segs[i].type == ElfImage.PT_LOAD && img.segs[i].memsz > 0) t[k++] = img.segs[i];
        long minVaddr = Long.MAX_VALUE;
        for (int i = 0; i < t.length; i++) { long v = t[i].vaddr & 0xFFFFFFFFL; if (v < minVaddr) minVaddr = v; }
        int bias = (img.type == 3 && minVaddr < 65536) ? 65536 : 0;
        int imageStart = Integer.MAX_VALUE, imageEnd = 0;
        int staticImage = armccRwpiImageSize(img);
        int staticBase = -1;
        if (staticImage > 0) {
            staticBase = ARMCC_RWPI_BASE;
            int h = staticBase - PAGE;
            int d = ht(staticBase + staticImage);
            if (!mem.mapped(h, d - h)) mem.map(h, d - h, false);
        } else {
            for (int i = 0; i < img.secs.length; i++) {
                ElfImage.Sec d = img.secs[i];
                if ((d.flags & ElfImage.SHF_ALLOC) == 0 || (d.flags & ElfImage.SHF_WRITE) == 0 || d.size <= 0) continue;
                int start = d.addr, end = start + d.size;
                boolean inside = false;
                for (int j = 0; j < t.length; j++) {
                    int m = t[j].vaddr, y = m + t[j].memsz;
                    if (start >= m && end <= y) { inside = true; break; }
                }
                if (!inside && start >= 0 && end > start && end <= ALLOC_LIMIT) {
                    int g = xr(d.addr + bias), m2 = ht(d.addr + bias + d.size);
                    if (!mem.mapped(g, m2 - g)) mem.map(g, m2 - g, false);
                }
            }
        }
        for (int i = 0; i < t.length; i++) {
            ElfImage.Seg h = t[i];
            if (h.filesz < 0 || h.memsz < h.filesz) throw new IllegalStateException("Invalid PT_LOAD sizes");
            int d = correctedLoadOffset(img, h);
            if (d < 0 || (long) d + h.filesz > img.bytes.length) throw new IllegalStateException("PT_LOAD outside file");
            int base = xr(h.vaddr + bias);
            int end = ht(h.vaddr + bias + h.memsz);
            int len = end - base;
            boolean exec = (h.flags & ElfImage.PF_X) != 0;
            if (!mem.mapped(base, len)) mem.map(base, len, exec);
            if (h.filesz > 0) {
                int dst = h.vaddr + bias;
                for (int q = 0; q < h.filesz; q++) mem.w8(dst + q, img.bytes[d + q] & 255);
            }
            if (base < imageStart) imageStart = base;
            if (end > imageEnd) imageEnd = end;
        }
        int lowest = (int) minVaddr + bias;
        int entry = img.entry != 0 ? img.entry + bias : lowest;
        return new Loaded(entry, bias, imageStart == Integer.MAX_VALUE ? 0 : imageStart, imageEnd, staticBase, staticImage);
    }

    /** readSymbols (engine.js 5041): symbols of a SYMTAB/DYNSYM section. */
    static ElfImage.Sym[] readSymbols(ElfImage img, int sec) {
        ElfImage.Sec r = img.secs[sec];
        if (r.entsize <= 0 || r.link < 0 || r.link >= img.secs.length) return new ElfImage.Sym[0];
        ElfImage.Sec n = img.secs[r.link];
        int end = Math.min(r.offset + r.size, img.bytes.length);
        int count = 0;
        for (int o = r.offset; o + 16 <= end; o += r.entsize) count++;
        ElfImage.Sym[] out = new ElfImage.Sym[count];
        int k = 0;
        for (int o = r.offset; o + 16 <= end && k < count; o += r.entsize) {
            int nameOff = ElfImage.u32(img.bytes, o);
            out[k++] = new ElfImage.Sym(ElfImage.readZ(img.bytes, n.offset + nameOff, n.offset + n.size),
                    ElfImage.u32(img.bytes, o + 4), ElfImage.u32(img.bytes, o + 8), img.bytes[o + 12] & 255,
                    ElfImage.u16(img.bytes, o + 14));
        }
        return out;
    }

    /** definedSymbolAddress (engine.js 5096): loaded address of a defined symbol, or null. */
    public static Integer definedSymbolAddress(ElfImage img, String name, Loaded l) {
        for (int i = 0; i < img.secs.length; i++) {
            ElfImage.Sec s = img.secs[i];
            if (s.type != ElfImage.SHT_SYMTAB && s.type != ElfImage.SHT_DYNSYM) continue;
            ElfImage.Sym[] syms = readSymbols(img, i);
            for (int j = 0; j < syms.length; j++) {
                if (syms[j].shndx != 0 && syms[j].name.equals(name)) return new Integer(syms[j].value + l.loadBias);
            }
        }
        return null;
    }

    /**
     * Port of KaiMRE installElfVmResources (engine.js 4109-4135). The .vm_res section is a table of
     * records: printable NUL-terminated name, u32 absolute file offset, u32 size. Offsets are rebased
     * to the start of the section (the blob passed in is the section and everything after it).
     */
    public static RawImage.Resource[] parseVmRes(byte[] e, int base) {
        java.util.Vector out = new java.util.Vector();
        int n = 0, a = e.length, o = 0;
        while (o++ < 8192 && n < a && n < e.length) {
            int l = n;
            while (l < e.length && l - n < 512 && e[l] != 0) l++;
            if (l >= e.length || l == n || e[l] != 0) break;
            boolean printable = true;
            for (int i = n; i < l; i++) if (e[i] < 32 || e[i] > 126) { printable = false; break; }
            if (!printable) break;
            char[] cs = new char[l - n];
            for (int i = 0; i < cs.length; i++) cs[i] = (char) (e[n + i] & 0xFF);
            String name = new String(cs);
            n = l + 1;
            if (n + 8 > e.length) break;
            int c = le32(e, n); n += 4;
            int h = le32(e, n); n += 4;
            int d = c - base;
            if (d < 0 || h < 0 || (long) d + h > e.length) break;
            a = Math.min(a, d);
            boolean dup = false;
            for (int i = 0; i < out.size(); i++) if (((RawImage.Resource) out.elementAt(i)).name.equals(name)) { dup = true; break; }
            if (!dup) out.addElement(new RawImage.Resource(name, d, h));
        }
        RawImage.Resource[] res = new RawImage.Resource[out.size()];
        out.copyInto(res);
        return res;
    }

    private static int le32(byte[] b, int p) {
        return (b[p] & 0xFF) | (b[p + 1] & 0xFF) << 8 | (b[p + 2] & 0xFF) << 16 | (b[p + 3] & 0xFF) << 24;
    }
}
