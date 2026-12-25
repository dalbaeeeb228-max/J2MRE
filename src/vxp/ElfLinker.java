package vxp;

import java.util.Vector;

/**
 * ELF32 ARM relocations and import resolvers (CLDC 1.1 subset). Port of KaiMRE ct.applyRelocations (engine.js
 * 5132-5215), patchArmBranch / patchThumbBranch, installImportResolvers, namedResolverSlots and the ARM helpers
 * (engine.js 5216-5336). The resolver scan is the same heuristic as KaiMRE: it looks for the ldr/add-pc pattern
 * in .text and for a NUL-terminated API name next to it.
 */
public final class ElfLinker {
    static final int R_ARM_ABS32 = 2, R_ARM_REL32 = 3, R_ARM_THM_CALL = 10, R_ARM_GLOB_DAT = 21,
            R_ARM_JUMP_SLOT = 22, R_ARM_RELATIVE = 23, R_ARM_CALL = 28, R_ARM_JUMP24 = 29, R_ARM_THM_JUMP24 = 30;
    static final int SHT_REL = 9;

    /** Result of one link: unresolved import names and relocation error texts (both reported, never hidden). */
    public static final class Result {
        public final Vector unresolved = new Vector();
        public final Vector relocErrors = new Vector();
        public int resolverSlots;
    }

    /** applyRelocations (engine.js 5132). */
    public static void applyRelocations(ElfImage img, ElfLoader.Loaded l, RawMem mem, KaiMreApi api, Result out) {
        for (int si = 0; si < img.secs.length; si++) {
            ElfImage.Sec a = img.secs[si];
            if (a.type != SHT_REL || a.entsize <= 0 || a.link < 0 || a.link >= img.secs.length) continue;
            ElfImage.Sym[] syms = ElfLoader.readSymbols(img, a.link);
            int lp = a.offset;
            int end = a.offset + a.size;
            int step = Math.max(a.entsize, 8);
            while (lp + 8 <= end && lp + 8 <= img.bytes.length) {
                int info = ElfImage.u32(img.bytes, lp + 4);
                int type = info & 255;
                int symIdx = info >>> 8;
                int p = ElfImage.u32(img.bytes, lp) + l.loadBias;
                if (!mem.mapped(p, 4)) { lp += step; continue; }
                int g = mem.r32(p);
                if (type == R_ARM_RELATIVE) {
                    mem.w32(p, l.loadBias + g);
                    lp += step;
                    continue;
                }
                if (type == 0) { lp += step; continue; }
                ElfImage.Sym m = (symIdx >= 0 && symIdx < syms.length) ? syms[symIdx] : null;
                int y = 0;
                if (m == null) {
                    y = 0;
                } else if (m.shndx == 0) {
                    if (api.isRegistered(m.name)) {
                        y = api.addressOf(m.name);
                    } else {
                        if (m.name.length() > 0) out.unresolved.addElement(m.name);
                        y = (m.name.length() > 0 && api.hasApiCapacity()) ? api.resolveAddressOrStub(m.name) : 0;
                    }
                } else {
                    y = m.value + l.loadBias;
                }
                if (m == null || m.shndx != 0 || y != 0) {
                    switch (type) {
                        case R_ARM_ABS32: mem.w32(p, y + g); break;
                        case R_ARM_REL32: mem.w32(p, y + g - p); break;
                        case R_ARM_GLOB_DAT:
                        case R_ARM_JUMP_SLOT: mem.w32(p, y); break;
                        case R_ARM_CALL:
                        case R_ARM_JUMP24: patchArmBranch(mem, p, y, out); break;
                        case R_ARM_THM_CALL:
                        case R_ARM_THM_JUMP24: patchThumbBranch(mem, p, y, out); break;
                        default: out.relocErrors.addElement(Str.of("unsupported type=", Str.i(type), "@0x", Integer.toHexString(p)));
                    }
                }
                lp += step;
            }
        }
    }

    static void patchArmBranch(RawMem mem, int t, int r, Result out) {
        int n = mem.r32(t);
        int a = r - (t + 8);
        if (a % 4 != 0 || a < -33554432 || a > 33554428) {
            out.relocErrors.addElement(Str.of("arm-branch-range 0x", Integer.toHexString(t), "->0x", Integer.toHexString(r)));
            return;
        }
        int o = (a >> 2) & 16777215;
        mem.w32(t, (n & 0xFF000000) | o);
    }

    static void patchThumbBranch(RawMem mem, int t, int r, Result out) {
        int n = r - (t + 4);
        if (n % 2 != 0 || n < -4194304 || n > 4194302) {
            out.relocErrors.addElement(Str.of("thumb-bl-range 0x", Integer.toHexString(t), "->0x", Integer.toHexString(r)));
            return;
        }
        int a = (n >> 12) & 2047, o = (n >> 1) & 2047;
        mem.w16(t, 0xF000 | a);
        mem.w16(t + 2, 0xF800 | o);
    }

    /** namedResolverSlots (engine.js 5274): slot address and value pairs for symbols that are resolver slots. */
    static Vector namedResolverSlots(ElfImage img, ElfLoader.Loaded l, RawMem mem, KaiMreApi api, int resolver) {
        Vector out = new Vector();
        for (int o = 0; o < img.secs.length; o++) {
            ElfImage.Sec sec = img.secs[o];
            if (sec.type != ElfImage.SHT_SYMTAB && sec.type != ElfImage.SHT_DYNSYM) continue;
            ElfImage.Sym[] syms = ElfLoader.readSymbols(img, o);
            for (int j = 0; j < syms.length; j++) {
                ElfImage.Sym u = syms[j];
                if (u.shndx == 0 || u.size != 4 || (u.info & 15) != 1) continue;
                if (u.shndx < 0 || u.shndx >= img.secs.length) continue;
                ElfImage.Sec c = img.secs[u.shndx];
                if (c.type == ElfImage.SHT_NOBITS || (c.flags & ElfImage.SHF_WRITE) == 0) continue;
                String h = u.name;
                boolean special = h.equals("vm_get_sym_entry") || h.equals("__vxp_resolver");
                if (!special && !api.isRegistered(h)) continue;
                int addr = u.value + l.loadBias;
                boolean zero = mem.mapped(addr, 4) && mem.r32(addr) == 0;
                if (zero) out.addElement(new int[] {addr, special ? resolver : api.addressOf(h)});
            }
        }
        return out;
    }

    /** installImportResolvers (engine.js 5216): writes resolver slots, found by scanning .text, and returns the count. */
    public static int installImportResolvers(ElfImage img, ElfLoader.Loaded l, RawMem mem, KaiMreApi api, int resolver, Result out) {
        Vector slots = namedResolverSlots(img, l, mem, api, resolver);
        ElfImage.Sec text = null;
        for (int i = 0; i < img.secs.length; i++) {
            if (img.secs[i].name.equals(".text") && img.secs[i].size >= 16) { text = img.secs[i]; break; }
        }
        if (text != null) {
            int base = text.addr + l.loadBias;
            int limit = base + text.size;
            int c = 0;
            while (c + 12 <= text.size) {
                int h = mem.r32(base + c);
                int d = (h >>> 12) & 15;
                if (armAddPcReg(h) != d || d == 15) { c += 4; continue; }
                int ld = mem.r32(base + c + 4);
                if (!isArmLdrWord(ld) || ((ld >>> 16) & 15) != d || ((ld >>> 12) & 15) != d || (ld & 4095) != 0) { c += 4; continue; }
                int x = mem.r32(base + c + 8);
                if ((x & 268435440) != 19922736 || (x & 15) != d) { c += 4; continue; }
                if (!hasApiNameOperand(mem, base, c)) { c += 4; continue; }
                int p = 0;
                boolean found = false;
                for (int m = Math.max(c - 24, 0); m < c; m += 4) {
                    int y = mem.r32(base + m);
                    if (isArmLdrWord(y) && ((y >>> 16) & 15) == 15 && ((y >>> 12) & 15) == d) {
                        int v = y & 4095;
                        p = base + m + 8 + (((y & 8388608) != 0) ? v : -v);
                        found = true;
                        break;
                    }
                }
                if (found && mem.mapped(p, 4)) {
                    int mm = base + c + 8 + mem.r32(p);
                    boolean zero = mem.mapped(mm, 4) && mem.r32(mm) == 0;
                    if (mm != 0 && (mm < base || mm >= limit) && mem.mapped(mm, 4) && zero && !hasSlot(slots, mm)) {
                        slots.addElement(new int[] {mm, resolver});
                    }
                }
                c += 4;
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            int[] sv = (int[]) slots.elementAt(i);
            mem.w32(sv[0], sv[1]);
        }
        out.resolverSlots = slots.size();
        return slots.size();
    }

    static boolean hasSlot(Vector slots, int addr) {
        for (int i = 0; i < slots.size(); i++) if (((int[]) slots.elementAt(i))[0] == addr) return true;
        return false;
    }

    static int armAddPcReg(int e) {
        if (((e >>> 20) & 255) != 8 || ((e >>> 16) & 15) != 15 || (e & 4080) != 0) return -1;
        int t = (e >>> 12) & 15;
        return (e & 15) == t ? t : -1;
    }

    static boolean isArmLdrWord(int e) { return (((e >>> 20) & 255) & 247) == 81; }

    static boolean hasApiNameOperand(RawMem mem, int base, int c) {
        for (int n = c - 24; n <= c + 8; n += 4) {
            if (n < 0) continue;
            int a = mem.r32(base + n);
            if ((a & 268431360) == 42926080) {
                int o = armRotatedImmediate(a & 255, (a >>> 8) & 15);
                int l = base + n + 8 + (((a & 8388608) != 0) ? o : -o);
                if (isApiNameAt(mem, l)) return true;
            }
        }
        return false;
    }

    static int armRotatedImmediate(int e, int t) {
        int r = t * 2;
        return r == 0 ? e : (e << r) | (e >>> (32 - r));
    }

    static boolean isApiNameAt(RawMem mem, int t) {
        if (t <= 0) return false;
        int r = 0;
        for (int n = 0; n < 64; n++) {
            int a;
            if (!mem.mapped(t + n, 1)) return false;
            a = mem.r8(t + n) & 255;
            boolean alnum = (a >= 97 && a <= 122) || (a >= 65 && a <= 90) || (a >= 48 && a <= 57) || a == 95;
            if (!alnum) return r >= 4 && a == 0 && n > 0;
            if (n == 0 && !((a >= 97 && a <= 122) || (a >= 65 && a <= 90) || a == 95)) return false;
            r++;
        }
        return false;
    }
}
