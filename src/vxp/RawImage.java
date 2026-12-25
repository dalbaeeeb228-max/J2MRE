package vxp;

import java.util.Hashtable;
import java.util.Vector;

/**
 * RAW ARM MRE image parser and loader, CLDC 1.1 version.
 * Format taken from KaiMRE e2e69036-engine.js:
 *   fn_164 (5638-5660): up to 8 zlib streams back to back, zero bytes skipped between them.
 *   fn_165 (5667-5680): stream 0 = code (at least 256 bytes), stream 1 = initialData (optional),
 *                       resources = bytes after the last decoded stream.
 *   bootRaw (9028-9044): code at 0x10000000; RW region at 0x30000000, initialData at 0x30000100,
 *                       word [0x30000100] = 0x30000100; resources at 0x50000000.
 * Deliberate difference: KaiMRE's inflate helper (fn_65) returns null on a corrupt stream, so a
 * corrupt later stream silently becomes resource bytes. Here a corrupt stream is an explicit error.
 */
public final class RawImage {
    public static final int CODE_BASE = 0x10000000;
    public static final int DATA_BASE = 0x30000000;
    public static final int RW_HEADER = 0x100;
    public static final int STATIC_BASE = DATA_BASE + RW_HEADER;
    public static final int RES_BASE = 0x50000000;
    public static final int PAGE = 4096;
    public static final int MAX_STREAMS = 8;
    public static final int MIN_CODE = 256;
    public static final int MAX_STREAM_OUT = 32 * 1024 * 1024;   // fn_164 passes 33554432
    public static final int MAX_TOTAL_OUT = 64 * 1024 * 1024;    // fn_164 total limit

    public static final class FormatException extends IllegalArgumentException {
        public FormatException(String message) { super(message); }
    }

    public final byte[] code;
    public final byte[] initData;
    public final byte[] resources;
    /** Per decoded stream: {file offset, compressed bytes consumed, inflated bytes}. */
    public final int[][] streams;

    private RawImage(byte[] code, byte[] initData, byte[] resources, int[][] streams) {
        this.code = code;
        this.initData = initData;
        this.resources = resources;
        this.streams = streams;
    }

    public static int roundUp(int x, int align) { return (x + align - 1) & -align; }

    static byte[] copyOf(byte[] src, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(src, from, r, 0, to - from);
        return r;
    }

    /** zlib header check as in KaiMRE fn_60 plus "no preset dictionary" (fn_65). */
    static boolean zlibHeader(byte[] f, int p) {
        if (p < 0 || p + 2 > f.length) return false;
        int cmf = f[p] & 0xFF, flg = f[p + 1] & 0xFF;
        return (cmf & 15) == 8 && ((cmf << 8) | flg) % 31 == 0 && (flg & 32) == 0;
    }

    public static RawImage parse(byte[] f) {
        if (!zlibHeader(f, 0)) return parseLzma(f);
        byte[][] outs = new byte[MAX_STREAMS][];
        int[][] info = new int[MAX_STREAMS][];
        int n = 0, pos = 0;
        long total = 0;
        while (n < MAX_STREAMS && zlibHeader(f, pos)) {
            int[] used = new int[1];
            byte[] out = inflate(f, pos, used);
            total += out.length;
            if (total > MAX_TOTAL_OUT) {
                throw new FormatException(Str.of("streams exceed total inflate limit ", Str.i(MAX_TOTAL_OUT)));
            }
            outs[n] = out;
            info[n] = new int[] { pos, used[0], out.length };
            n++;
            pos += used[0];
            while (pos < f.length && f[pos] == 0) pos++;
        }
        if (n == 0) throw new FormatException("no zlib stream decoded");
        byte[] code = outs[0];
        if (code.length < MIN_CODE) {
            throw new FormatException(Str.of("code stream too small: ", Str.i(code.length), " bytes"));
        }
        byte[] init = n > 1 ? outs[1] : new byte[0];
        byte[] res = pos < f.length ? copyOf(f, pos, f.length) : new byte[0];
        int[][] streams = new int[n][];
        for (int i = 0; i < n; i++) streams[i] = info[i];
        return new RawImage(code, init, res, streams);
    }

    /**
     * LZMA-alone image (engine.js Nr): code stream at offset 0, optional initial-data stream next, the rest of the
     * file is resources. The code must pass the RAW ARM signature check (engine.js Ut).
     */
    static RawImage parseLzma(byte[] f) {
        Lzma.Result a = Lzma.alone(f, 0, MAX_STREAM_OUT);
        if (a == null) throw new FormatException("image starts with neither a zlib header nor an LZMA stream (offset 0)");
        byte[] code = a.bytes;
        if (code.length < MIN_CODE) {
            throw new FormatException(Str.of("LZMA code stream too small: ", Str.i(code.length), " bytes"));
        }
        if (!looksRawArm(code)) throw new FormatException("LZMA payload is not a RAW ARM MRE image");
        int pos = a.nextInputOffset;
        while (pos < f.length && f[pos] == 0) pos++;
        int[][] streams = new int[2][];
        streams[0] = new int[] { 0, a.nextInputOffset, code.length };
        byte[] init = new byte[0];
        if (pos < f.length) {
            Lzma.Result b = Lzma.alone(f, pos, Math.min(Math.max(code.length, 4096), MAX_STREAM_OUT));
            if (b != null) {
                init = b.bytes;
                streams[1] = new int[] { pos, b.nextInputOffset - pos, b.bytes.length };
                pos = b.nextInputOffset;
                while (pos < f.length && f[pos] == 0) pos++;
            }
        }
        int used = 0;
        for (int i = 0; i < streams.length; i++) if (streams[i] != null) used++;
        int[][] kept = new int[used][];
        for (int i = 0, k = 0; i < streams.length; i++) if (streams[i] != null) kept[k++] = streams[i];
        byte[] res = pos < f.length ? copyOf(f, pos, f.length) : new byte[0];
        return new RawImage(code, init, res, kept);
    }

    /** engine.js Ut: RAW ARM signature in the first two words, or a known string marker. */
    static boolean looksRawArm(byte[] i) {
        if (i.length < 256) return false;
        int e = u32(i, 0), t = u32(i, 4);
        boolean sig = (e & 0x0FFFF000) == 0x028F8000 && (t & 0xFFF00000) == 0xE8900000
            && ((t >>> 20) & 1) == 1 && ((t >>> 16) & 15) == 8;
        return sig || indexOfAscii(i, "mre-") >= 0 || indexOfAscii(i, "vm_reg_sysevt_callback") >= 0;
    }

    static int indexOfAscii(byte[] h, String n) {
        outer:
        for (int i = 0; i + n.length() <= h.length; i++) {
            for (int k = 0; k < n.length(); k++) if (h[i + k] != (byte) n.charAt(k)) continue outer;
            return i;
        }
        return -1;
    }

    /** Inflates one zlib stream at off; usedOut[0] receives the compressed bytes consumed. */
    static byte[] inflate(byte[] src, int off, int[] usedOut) {
        String where = Str.of("zlib stream at 0x", Integer.toHexString(off));
        try {
            int[] used = new int[1];
            byte[] out = ZInflate.inflateZlib(src, off, MAX_STREAM_OUT, used);
            usedOut[0] = used[0];
            return out;
        } catch (ZInflate.ZInflateException e) {
            String m = e.getMessage();
            if (m.indexOf("output") >= 0) {
                throw new FormatException(Str.of(where, " exceeds ", Str.i(MAX_STREAM_OUT), " bytes of output"));
            }
            if (m.indexOf("truncated") >= 0) throw new FormatException(Str.of(where, " is truncated"));
            if (m.indexOf("preset") >= 0) throw new FormatException(Str.of(where, " needs a preset dictionary"));
            throw new FormatException(Str.of(where, " is corrupt: ", m));
        }
    }

    /** One resource table record (KaiMRE fn_156): name, offset from the resource blob start, size. */
    public static final class Resource {
        public final String name;
        public final int offset, size;
        Resource(String name, int offset, int size) { this.name = name; this.offset = offset; this.size = size; }
    }

    static int u32(byte[] b, int p) {
        if (p < 0 || p + 4 > b.length) return 0;
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    /**
     * Port of KaiMRE fn_156 (engine.js 5556-5585). Records: printable name (1-254 chars) + NUL,
     * u32 offset, u32 size. Parsing stops at the first invalid record or when the cursor reaches the
     * lowest data offset seen so far. A repeated name keeps its first occurrence.
     */
    public static Resource[] parseResources(byte[] blob) {
        Vector out = new Vector();
        if (blob.length == 0) return new Resource[0];
        Hashtable seen = new Hashtable();
        int p = 0, vmin = blob.length;
        while (out.size() < 8192 && p < blob.length && p < vmin) {
            int q = p;
            while (q < blob.length && q - p < 255 && blob[q] != 0) q++;
            if (q >= blob.length || blob[q] != 0 || q == p) break;
            // Names may hold any non-NUL bytes (e.g. CP1251 Cyrillic); the archive reads them the same way.
            char[] cs = new char[q - p];
            for (int i = 0; i < cs.length; i++) cs[i] = (char) (blob[p + i] & 0xFF);
            String name = new String(cs);
            p = q + 1;
            if (p + 8 > blob.length) break;
            int off = u32(blob, p); p += 4;
            int size = u32(blob, p); p += 4;
            if (off < 0 || size < 0 || (long) off + size > blob.length) break;
            vmin = Math.min(vmin, off);
            if (seen.get(name) == null) {
                seen.put(name, Boolean.TRUE);
                out.addElement(new Resource(name, off, size));
            }
        }
        Resource[] res = new Resource[out.size()];
        out.copyInto(res);
        return res;
    }

    /**
     * Port of KaiMRE fn_168 (engine.js 5795-5835): dataSize and bssSize from the code header.
     * Any out-of-range read yields zeros; KaiMRE treats failure here as "no hint", not as a format error.
     */
    public static int[] codeMetadata(byte[] code) {
        try {
            int base = 8 + rotatedImmediate(u32(code, 0));
            if (base < 0 || base + 16 > code.length) return new int[] { 0, 0 };
            int p1 = base + u32(code, base), p2 = base + u32(code, base + 4);
            int p3 = base + u32(code, base + 8), p4 = base + u32(code, base + 12);
            int dataSize = 0;
            for (int v = p1; v + 12 <= p2 && v + 12 <= code.length; v += 12) {
                int a = u32(code, v), b = u32(code, v + 4), c = u32(code, v + 8);
                if (a != b && c > dataSize && c < 64 * 1024 * 1024) dataSize = c;
            }
            int end = 0;
            for (int v = p3; v + 8 <= p4 && v + 8 <= code.length; v += 8) {
                int a = u32(code, v), sz = u32(code, v + 4);
                if (sz >= 0 && sz < 64 * 1024 * 1024) end = Math.max(end, ((a & -4) + sz));
            }
            return new int[] { dataSize, Math.max(0, end - dataSize) };
        } catch (RuntimeException e) {
            return new int[] { 0, 0 };
        }
    }

    /** KaiMRE fn_160: ARM rotated 8-bit immediate from bits 0-11 of an instruction word. */
    static int rotatedImmediate(int w) {
        int imm = w & 255, rot = ((w >>> 8) & 15) * 2;
        return rot == 0 ? imm : (imm >>> rot) | (imm << (32 - rot));
    }

    /**
     * Maps the image into guest memory as bootRaw does (engine.js 9018-9044).
     * crtMode = true  (bootRaw flag arg_3202): code segment is code+initData+4096 and initData is copied
     *                  after the code at CODE_BASE+code.length. This is the first attempt in KaiMRE.
     * crtMode = false (legacy relaunch): code segment only, no copy.
     * In both modes initData goes to STATIC_BASE, the RW region gets dataSize from codeMetadata.
     * bssSize argument is the caller's extra BSS request (KaiMRE uses max(bssHint,16384)).
     */
    public void mapInto(RawMem m, boolean crtMode, int bssSize) {
        int[] meta = codeMetadata(code);
        int codeSize = crtMode ? code.length + initData.length + PAGE : code.length;
        byte[] seg = new byte[Math.max(roundUp(codeSize, PAGE), PAGE)];
        System.arraycopy(code, 0, seg, 0, code.length);
        if (crtMode && initData.length > 0) System.arraycopy(initData, 0, seg, code.length, initData.length);
        m.load(CODE_BASE, seg, true);
        int rwSize = roundUp(RW_HEADER + Math.max(initData.length, meta[0]) + Math.max(bssSize, 16384) + 16384, PAGE);
        m.map(DATA_BASE, rwSize, false);
        for (int i = 0; i < initData.length; i++) m.w8(STATIC_BASE + i, initData[i] & 0xFF);
        m.w32(STATIC_BASE, STATIC_BASE);                           // self pointer, engine.js 9044
        if (resources.length > 0) {
            byte[] padded = new byte[roundUp(resources.length, PAGE)];
            System.arraycopy(resources, 0, padded, 0, resources.length);
            m.load(RES_BASE, padded, false);
        }
    }
}
