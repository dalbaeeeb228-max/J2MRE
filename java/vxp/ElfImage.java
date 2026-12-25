package vxp;

/**
 * ELF32 ARM parser (CLDC 1.1 subset). Port of KaiMRE ct.parse (engine.js 4870-4985) with the same checks and
 * limits. Parsing only: loading, relocations and import resolvers are in ElfLoader (not yet ported).
 */
public final class ElfImage {
    static final int EM_ARM = 40, PT_LOAD = 1, SHT_PROGBITS = 1, SHT_STRTAB = 3, SHT_NOBITS = 8;
    static final int SHF_WRITE = 1, SHF_ALLOC = 2, SHF_EXECINSTR = 4;
    static final int SHT_SYMTAB = 2, SHT_DYNSYM = 11;
    static final int PF_X = 1, PF_W = 2, PF_R = 4;
    static final int MAX_EXEC_BYTES = 33554432, MAX_PHDRS = 1024, MAX_SHDRS = 4096;
    static final int MAX_REGION_BYTES = 33554432;
    static final long MAX_MAPPED_BYTES = 134217728L;

    public static final class Seg {
        public final int type, offset, vaddr, filesz, memsz, flags, align;
        Seg(int type, int offset, int vaddr, int filesz, int memsz, int flags, int align) {
            this.type = type; this.offset = offset; this.vaddr = vaddr; this.filesz = filesz;
            this.memsz = memsz; this.flags = flags; this.align = align;
        }
    }

    public static final class Sec {
        public String name = "";
        public final int nameOffset, type, flags, addr, offset, link, info, addralign, entsize;
        public int size;
        Sec(int nameOffset, int type, int flags, int addr, int offset, int size, int link, int info, int addralign, int entsize) {
            this.nameOffset = nameOffset; this.type = type; this.flags = flags; this.addr = addr; this.offset = offset;
            this.size = size; this.link = link; this.info = info; this.addralign = addralign; this.entsize = entsize;
        }
    }

    public final byte[] bytes;
    public final int type;
    public final int entry;
    public final Seg[] segs;
    public final Sec[] secs;

    ElfImage(byte[] bytes, int type, int entry, Seg[] segs, Sec[] secs) {
        this.bytes = bytes; this.type = type; this.entry = entry; this.segs = segs; this.secs = secs;
    }

    static int u32(byte[] e, int p) {
        return (e[p] & 255) | (e[p + 1] & 255) << 8 | (e[p + 2] & 255) << 16 | (e[p + 3] & 255) << 24;
    }

    static int u16(byte[] e, int p) { return (e[p] & 255) | (e[p + 1] & 255) << 8; }

    /** Vr (engine.js 4863): a table of cnt entries of ent bytes at off fits in total bytes. */
    static boolean tableFits(int off, int ent, int cnt, int total) {
        return off >= 0 && ent > 0 && cnt >= 0 && (long) off + (long) ent * cnt <= total;
    }

    /** Kr (engine.js 4867): a range of len bytes at off fits in total bytes. */
    static boolean rangeFits(int off, int len, int total) {
        return off >= 0 && len >= 0 && (long) off + len <= total;
    }

    static String readZ(byte[] e, int start, int end) {
        if (start < 0 || start >= e.length || start >= end) return "";
        int n = start, lim = Math.min(end, e.length);
        while (n < lim && e[n] != 0) n++;
        StringBuffer sb = new StringBuffer();
        for (int i = start; i < n; i++) sb.append((char) (e[i] & 255));
        return sb.toString();
    }

    public static boolean isElf(byte[] e) {
        return e.length >= 4 && e[0] == 127 && e[1] == 'E' && e[2] == 'L' && e[3] == 'F';
    }

    /** ct.parse: throws IllegalStateException with the KaiMRE reason when the file is not a loadable ARM ELF32. */
    public static ElfImage parse(byte[] e) {
        if (e.length < 52) throw new IllegalStateException("ELF file too small");
        if (e.length > MAX_EXEC_BYTES) throw new IllegalStateException("ELF exceeds safety limit");
        if (!isElf(e)) throw new IllegalStateException("Not an ELF file");
        if (e[4] != 1) throw new IllegalStateException("Only ELF32 is supported");
        if (e[5] != 1) throw new IllegalStateException("Only little-endian ELF is supported");
        int entry = u32(e, 24);
        int phoff = u32(e, 28), shoff = u32(e, 32);
        int flags = u32(e, 36) & 0x0F000000;
        int machine = u16(e, 18);
        if (machine != EM_ARM && !(machine == 0 && flags != 0))
            throw new IllegalStateException(Str.of("ELF machine=", Str.i(machine), ", expected ARM (", Str.i(EM_ARM), ")"));
        if (u16(e, 40) < 52) throw new IllegalStateException("Invalid ELF header size");
        int phentsize = u16(e, 42), phnum = u16(e, 44);
        int shentsize = u16(e, 46), shnum = u16(e, 48), shstrndx = u16(e, 50);
        if (phnum > MAX_PHDRS) throw new IllegalStateException(Str.of("Too many ELF program headers: ", Str.i(phnum)));
        if (shnum > MAX_SHDRS) throw new IllegalStateException(Str.of("Too many ELF section headers: ", Str.i(shnum)));
        if (phnum > 0) {
            if (phentsize < 32 || phentsize > 256) throw new IllegalStateException(Str.of("Invalid ELF program-header entry size: ", Str.i(phentsize)));
            if (!tableFits(phoff, phentsize, phnum, e.length)) throw new IllegalStateException("Broken ELF program-header table");
        }
        if (shnum > 0) {
            if (shoff == 0) throw new IllegalStateException("ELF section count is nonzero but section table is absent");
            if (shentsize < 40 || shentsize > 256) throw new IllegalStateException(Str.of("Invalid ELF section-header entry size: ", Str.i(shentsize)));
            if (!tableFits(shoff, shentsize, shnum, e.length)) throw new IllegalStateException("Broken ELF section-header table");
        }
        Seg[] segs = new Seg[phnum];
        long mapped = 0;
        for (int m = 0; m < phnum; m++) {
            int y = phoff + m * phentsize;
            Seg s = new Seg(u32(e, y), u32(e, y + 4), u32(e, y + 8), u32(e, y + 16), u32(e, y + 20), u32(e, y + 24), u32(e, y + 28));
            if (s.type == PT_LOAD) {
                if (s.filesz < 0 || s.memsz < s.filesz) throw new IllegalStateException(Str.of("Invalid PT_LOAD sizes in header #", Str.i(m)));
                if (s.memsz > MAX_REGION_BYTES) throw new IllegalStateException(Str.of("PT_LOAD #", Str.i(m), " exceeds guest-region limit"));
                if (!rangeFits(s.offset, s.filesz, e.length)) throw new IllegalStateException(Str.of("PT_LOAD #", Str.i(m), " outside file"));
                if ((long) (s.vaddr & 0xFFFFFFFFL) + s.memsz > 4294967296L) throw new IllegalStateException(Str.of("PT_LOAD #", Str.i(m), " wraps guest address space"));
                mapped += s.memsz;
                if (mapped > MAX_MAPPED_BYTES) throw new IllegalStateException("ELF PT_LOAD total exceeds guest mapping limit");
            }
            segs[m] = s;
        }
        Sec[] secs = new Sec[shnum];
        for (int m = 0; m < shnum; m++) {
            int y = shoff + m * shentsize;
            Sec v = new Sec(u32(e, y), u32(e, y + 4), u32(e, y + 8), u32(e, y + 12), u32(e, y + 16), u32(e, y + 20),
                    u32(e, y + 24), u32(e, y + 28), u32(e, y + 32), u32(e, y + 36));
            if (v.size < 0) throw new IllegalStateException(Str.of("Negative ELF section size #", Str.i(m)));
            if (v.type != SHT_NOBITS && v.size > 0 && !rangeFits(v.offset, v.size, e.length)) {
                // KaiMRE clamps an allocated section that runs past the file end, and drops the rest.
                if ((v.flags & SHF_ALLOC) != 0 && v.offset >= 0) v.size = Math.min(Math.max(e.length - v.offset, 0), v.size);
                else v.size = 0;
            }
            secs[m] = v;
        }
        if (shstrndx != 0 && shstrndx < shnum) {
            Sec strtab = secs[shstrndx];
            if (strtab.type != SHT_STRTAB) throw new IllegalStateException("ELF shstrndx does not reference a string table");
            for (int m = 0; m < shnum; m++) {
                Sec v = secs[m];
                v.name = (v.nameOffset < 0 || v.nameOffset >= strtab.size) ? ""
                        : readZ(e, strtab.offset + v.nameOffset, strtab.offset + strtab.size);
            }
        } else if (shstrndx != 0) {
            throw new IllegalStateException(Str.of("Invalid ELF shstrndx=", Str.i(shstrndx)));
        }
        return new ElfImage(e, u16(e, 16), entry, segs, secs);
    }

    public static final class Sym {
        public final String name;
        public final int value, size, info, shndx;
        Sym(String name, int value, int size, int info, int shndx) {
            this.name = name; this.value = value; this.size = size; this.info = info; this.shndx = shndx;
        }
    }

    /** Section by name, or null. */
    public Sec section(String name) {
        for (int i = 0; i < secs.length; i++) if (secs[i].name.equals(name)) return secs[i];
        return null;
    }
}
