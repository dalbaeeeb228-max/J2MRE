package vxp;

import java.util.Vector;

/**
 * Faithful port of KaiMRE engine.js helpers fn_159..fn_176 (lines 2067..2230 of the
 * e2e69036-engine.js attachment): import-stub discovery (fn_169), resolver slot vote
 * (fn_167) and vm_main candidate scoring (fn_170). CLDC 1.1 port (Vector/IntMap/IntList, no boxing).
 *
 * Every constant comes from the JS source; nothing is assumed. Out-of-range byte reads
 * return 0, matching JS `undefined | 0` behaviour in fn_159.
 */
public final class KaiMreOffsets {
    /** fn_167 default when no vote was cast (JS: var num_157 = 2060). */
    public static final int DEFAULT_RESOLVER_SLOT = 2060;
    /** Returned by vmMainOffset when no candidate exists (fn_170). */
    public static final int NO_VM_MAIN = -1;

    public static final class Import {
        public final String name;
        public final int stubOffset;
        public final int nameOffset;

        Import(String name, int stubOffset, int nameOffset) {
            this.name = name;
            this.stubOffset = stubOffset;
            this.nameOffset = nameOffset;
        }

        public String toString() {
            return Str.of(Str.of(name, "@stub=0x", Integer.toHexString(stubOffset)), " name=0x", Integer.toHexString(nameOffset));
        }
    }

    /** fn_167 vote table: slot offset and the number of BLX chains voting for it (insertion order). */
    public static final class Votes {
        final IntList slots = new IntList();
        final IntList counts = new IntList();
        public int size() { return slots.size(); }
        public int slot(int i) { return slots.get(i); }
        public int count(int i) { return counts.get(i); }
        void vote(int slot) {
            for (int i = 0; i < slots.size(); i++) {
                if (slots.get(i) == slot) { counts.set(i, counts.get(i) + 1); return; }
            }
            slots.add(slot);
            counts.add(1);
        }
    }

    /** fn_170 candidate record. */
    public static final class Candidate {
        public final int start;
        public final int score;
        public final int earliestCaller; // Integer.MAX_VALUE if none below 16384

        Candidate(int start, int score, int earliestCaller) {
            this.start = start;
            this.score = score;
            this.earliestCaller = earliestCaller;
        }
    }

    private KaiMreOffsets() {}

    /** fn_159: little-endian 32-bit read, out-of-range bytes are 0. */
    public static int rd(byte[] b, int p) {
        return u8(b, p) | (u8(b, p + 1) << 8) | (u8(b, p + 2) << 16) | (u8(b, p + 3) << 24);
    }

    static int u8(byte[] b, int p) {
        return (p < 0 || p >= b.length) ? 0 : (b[p] & 0xFF);
    }

    /** fn_160: ARM rotated 8-bit immediate. */
    static int rotated(int w) {
        int imm = w & 0xFF;
        int rot = ((w >>> 8) & 15) * 2;
        return rot == 0 ? imm : ((imm >>> rot) | (imm << (32 - rot)));
    }

    /** fn_161: printable NUL-terminated string at start, at most max bytes; "" if invalid. */
    public static String cstring(byte[] b, int start, int max) {
        int end = Math.min(b.length, start + max);
        int p = start;
        while (p < end && b[p] != 0) {
            int c = b[p] & 0xFF;
            if (c < 32 || c > 126) return "";
            p++;
        }
        if (p == start) return "";
        char[] cs = new char[p - start];
        for (int i = start; i < p; i++) cs[i - start] = (char) (b[i] & 0xFF);
        return new String(cs);
    }

    /** fn_176 + comparison: does the word at q decode as an ARM B/BL (cond AL or BL) to target? */
    static boolean branchTo(byte[] code, int q, int target) {
        int w = rd(code, q);
        if ((w & 0x0E000000) != 0x0A000000) return false;
        boolean bl = (w & 0x01000000) != 0;
        int cond = (w >>> 28) & 15;
        if (!bl && cond != 14) return false;
        int imm = w & 0x00FFFFFF;
        if ((imm & 0x00800000) != 0) imm |= 0xFF000000;
        return (q + 8 + (imm << 2)) == target;
    }

    /** fn_175: all word-aligned positions whose branch targets target. */
    static IntList callersOf(byte[] code, int target) {
        IntList out = new IntList();
        for (int q = 0; q + 4 <= code.length; q += 4) {
            if (branchTo(code, q, target)) out.add(q);
        }
        return out;
    }

    /** fn_173: is there any BL anywhere in code that targets target? */
    static boolean anyBlTo(byte[] code, int target) {
        for (int i = 0; i + 4 <= code.length; i += 4) {
            int w = rd(code, i);
            if ((w & 0x0F000000) != 0x0B000000) continue;
            int imm = w & 0xFFFFFF;
            if ((imm & 0x800000) != 0) imm |= 0xFF000000;
            if ((i + 8 + (imm << 2)) == target) return true;
        }
        return false;
    }

    /** fn_174: any branch to target located in [start&~3, end). */
    static boolean branchToWithin(byte[] code, int start, int end, int target) {
        for (int v = start & ~3; v + 4 <= end; v += 4) {
            if (branchTo(code, v, target)) return true;
        }
        return false;
    }

    /** fn_171: prologue candidates (STMDB sp!, or single-register STR ..,[sp,#-4]!). */
    public static boolean isPrologue(int w) {
        return (w & 0xFFFF0000) == 0xE92D0000 || (w & 0xFFFFF000) == 0xE52DE000;
    }

    /** fn_172: function start for a call site at addr. */
    static int functionStart(byte[] code, int addr) {
        int a = addr & ~3;
        int lo = Math.max(0, a - 1024);
        for (int p = a; p >= lo; p -= 4) {
            if (isPrologue(rd(code, p))) {
                for (int q = Math.max(0, p - 16); q < p; q += 4) {
                    if (anyBlTo(code, q)) return q;
                }
                return p;
            }
        }
        return a;
    }

    static boolean hasName(Vector list, String name) {
        for (int i = 0; i < list.size(); i++) if (((Import) list.elementAt(i)).name.equals(name)) return true;
        return false;
    }

    /** fn_166-fn_169 helper fn_2166: record an import if the name is strtoi or vm_*. */
    static void addImport(byte[] code, Vector list, int nameOff, int pos) {
        if (nameOff < 0 || nameOff >= code.length) return;
        String name = cstring(code, nameOff, 128);
        if (!name.equals("strtoi") && !name.startsWith("vm_")) return;
        int stub = pos & ~3;
        for (int q = stub; q >= Math.max(0, stub - 96); q -= 4) {
            if ((rd(code, q) & 0xFFFF0000) == 0xE92D0000) {
                stub = q;
                break;
            }
        }
        if (!hasName(list, name)) list.addElement(new Import(name, stub, nameOff));
    }

    /** fn_169: import stubs, in first-seen order (java.util.Vector of Import). */
    public static Vector imports(byte[] code) {
        Vector list = new Vector();
        for (int i = 0; i + 4 <= code.length; i += 4) {
            int v = rd(code, i);
            if (i >= 4 && v == 0xE08F0000) {
                int prev = rd(code, i - 4);
                if ((prev & 0xFFFFF000) == 0xE59F0000) {
                    int litAddr = i + 4 + (prev & 4095);
                    if (litAddr >= 0 && litAddr + 4 <= code.length) {
                        addImport(code, list, (i + 8 + rd(code, litAddr)) | 0, i - 4);
                    }
                }
            }
            int m = v & 0x0FFF0000;
            if (m == 0x028F0000 || m == 0x024F0000) {
                int imm = rotated(v);
                int target = (m == 0x028F0000) ? (i + 8 + imm) : (i + 8 - imm);
                int end = Math.min(code.length, i + 28);
                boolean found = false;
                for (int q = i + 4; q + 4 <= end; q += 4) {
                    int w = rd(code, q);
                    if ((w & 0x0E000000) == 0x0A000000
                            || (w & 0x0FFFFFF0) == 0x012FFF10
                            || (w & 0x0FFFFFF0) == 0x012FFF30) {
                        found = true;
                        break;
                    }
                }
                if (found) addImport(code, list, target, i);
            }
        }
        return list;
    }

    public static Import find(Vector imports, String name) {
        for (int i = 0; i < imports.size(); i++) {
            Import imp = (Import) imports.elementAt(i);
            if (imp.name.equals(name)) return imp;
        }
        return null;
    }

    /** fn_167 vote table: resolver slot offset, with the number of BLX-rN import chains voting for it. */
    public static Votes resolverVotes(byte[] code, Vector imports) {
        Votes votes = new Votes();
        for (int k = 0; k < imports.size(); k++) {
            Import imp = (Import) imports.elementAt(k);
            int base = Math.max(imp.stubOffset, 0);
            int end = Math.min(code.length, base + 96);
            for (int p = base; p + 4 <= end; p += 4) {
                int blx = rd(code, p);
                if ((blx & 0x0FFFFFF0) != 0x012FFF30) continue;
                int r = blx & 15;
                int lowest = Math.max(base, p - 32);
                for (int q = p - 4; q >= lowest; q -= 4) {
                    int ldr = rd(code, q);
                    int rn = (ldr >>> 16) & 15;
                    int rdReg = (ldr >>> 12) & 15;
                    if (!(((ldr >>> 26) & 3) == 1 && ((ldr >>> 25) & 1) == 0
                            && ((ldr >>> 24) & 1) == 1 && ((ldr >>> 20) & 1) == 1)
                            || rn != r || rdReg != r) continue;
                    int litOff = ldr & 4095;
                    boolean litUp = ((ldr >>> 23) & 1) != 0;
                    for (int a = q - 4; a >= Math.max(base, q - 24); a -= 4) {
                        int add = rd(code, a);
                        if (((add >>> 25) & 1) == 0 && ((add >>> 21) & 15) == 4
                                && ((add >>> 16) & 15) == r && ((add >>> 12) & 15) == r
                                && (add & 4095) == 9) {
                            for (int b = a - 4; b >= Math.max(base, a - 24); b -= 4) {
                                int l2 = rd(code, b);
                                if (!(((l2 >>> 26) & 3) == 1 && ((l2 >>> 25) & 1) == 0
                                        && ((l2 >>> 24) & 1) == 1 && ((l2 >>> 20) & 1) == 1
                                        && ((l2 >>> 16) & 15) == 15 && ((l2 >>> 12) & 15) == r)) continue;
                                int off2 = l2 & 4095;
                                boolean up2 = ((l2 >>> 23) & 1) != 0;
                                int lit = b + 8 + (up2 ? off2 : -off2);
                                if (lit >= 0 && lit + 4 <= code.length) {
                                    int slot = rd(code, lit) + (litUp ? litOff : -litOff);
                                    if (slot >= 0 && slot < 16 * 1024 * 1024) votes.vote(slot);
                                }
                                break;
                            }
                            break;
                        }
                    }
                    break;
                }
            }
        }
        return votes;
    }

    /** fn_167: slot with most votes, ties to the lower offset; DEFAULT_RESOLVER_SLOT if none. */
    public static int resolverSlotOffset(byte[] code, Vector imports) {
        Votes votes = resolverVotes(code, imports);
        int bestSlot = DEFAULT_RESOLVER_SLOT;
        int best = -1;
        for (int i = 0; i < votes.size(); i++) {
            int s = votes.slot(i);
            int c = votes.count(i);
            if (c > best || (c == best && s < bestSlot)) {
                bestSlot = s;
                best = c;
            }
        }
        return best < 0 ? DEFAULT_RESOLVER_SLOT : bestSlot;
    }

    /** fn_170 candidate list (every distinct function that calls vm_reg_sysevt_callback). */
    public static Vector vmMainCandidates(byte[] code, Vector imports) {
        Vector out = new Vector();
        Import sys = find(imports, "vm_reg_sysevt_callback");
        if (sys == null) return out;
        Import kb = find(imports, "vm_reg_keyboard_callback");
        Import pen = find(imports, "vm_reg_pen_callback");
        IntList callers = callersOf(code, sys.stubOffset);
        if (callers.size() == 0) return out;
        IntList seenStarts = new IntList();
        for (int k = 0; k < callers.size(); k++) {
            int start = functionStart(code, callers.get(k));
            boolean dup = false;
            for (int s = 0; s < seenStarts.size(); s++) if (seenStarts.get(s) == start) { dup = true; break; }
            if (dup) continue;
            seenStarts.add(start);
            int score = 10;
            int end = Math.min(code.length, start + 384);
            if (kb != null && branchToWithin(code, start, end, kb.stubOffset)) score += 4;
            if (pen != null && branchToWithin(code, start, end, pen.stubOffset)) score += 2;
            int earliest = Integer.MAX_VALUE;
            IntList up = callersOf(code, start);
            for (int c = 0; c < up.size(); c++) {
                int cc = up.get(c);
                if (cc < 16384 && cc < earliest) earliest = cc;
            }
            if (earliest != Integer.MAX_VALUE) score += 20;
            out.addElement(new Candidate(start, score, earliest));
        }
        return out;
    }

    /** fn_170: best candidate start (score desc, earliest caller asc, start asc), or NO_VM_MAIN. */
    public static int vmMainOffset(byte[] code, Vector imports) {
        Vector cands = vmMainCandidates(code, imports);
        Candidate best = null;
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = (Candidate) cands.elementAt(i);
            if (best == null || c.score > best.score
                    || (c.score == best.score && c.earliestCaller < best.earliestCaller)
                    || (c.score == best.score && c.earliestCaller == best.earliestCaller && c.start < best.start)) {
                best = c;
            }
        }
        return best == null ? NO_VM_MAIN : best.start;
    }
}
