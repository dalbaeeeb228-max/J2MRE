package vxp;

/**
 * ARMv5TE register state shared by the ARM and Thumb executors.
 * While an instruction executes, r[15] already holds the address of the next instruction;
 * executors compute PC-relative operands from the fetch address (ARM +8, Thumb +4).
 */
public final class Cpu {
    public final int[] r = new int[16];
    public boolean thumb;
    public boolean n, z, c, v;
    public long steps;
    public final RawMem mem;
    /** ARM semihosting (SWI 0x123456); see Semihosting. */
    public final Semihosting semihost = new Semihosting();

    boolean aC, aV, shC;   // carry/overflow of the last arithmetic op; carry of the last shifter op

    public Cpu(RawMem mem) { this.mem = mem; }

    public void step() {
        int pc = r[15];
        if (thumb) {
            if ((pc & 1) != 0) throw new IllegalStateException(Str.of("misaligned Thumb pc 0x", Integer.toHexString(pc)));
            int hw = mem.r16(pc);
            r[15] = pc + 2;
            ThumbCpu.exec(this, pc, hw);
        } else {
            if ((pc & 3) != 0) throw new IllegalStateException(Str.of("misaligned ARM pc 0x", Integer.toHexString(pc)));
            int insn = mem.fetch32(pc);
            r[15] = pc + 4;
            ArmCpu.exec(this, pc, insn);
        }
        steps++;
    }

    /** Interworking branch (BX/BLX/LDR-into-PC): bit 0 selects Thumb. */
    void branchExchange(int target) {
        if ((target & 1) != 0) { thumb = true; r[15] = target & ~1; }
        else { thumb = false; r[15] = target & ~3; }
    }

    static boolean cond(Cpu cpu, int cc) {
        switch (cc) {
            case 0: return cpu.z;
            case 1: return !cpu.z;
            case 2: return cpu.c;
            case 3: return !cpu.c;
            case 4: return cpu.n;
            case 5: return !cpu.n;
            case 6: return cpu.v;
            case 7: return !cpu.v;
            case 8: return cpu.c && !cpu.z;
            case 9: return !cpu.c || cpu.z;
            case 10: return cpu.n == cpu.v;
            case 11: return cpu.n != cpu.v;
            case 12: return !cpu.z && cpu.n == cpu.v;
            case 13: return cpu.z || cpu.n != cpu.v;
            case 14: return true;
            default: return false;
        }
    }

    /** a + b + cin with carry/overflow kept in aC/aV. */
    int arith(int a, int b, int cin) {
        long sum = (a & 0xFFFFFFFFL) + (b & 0xFFFFFFFFL) + cin;
        int res = (int) sum;
        aC = (sum >>> 32) != 0;
        aV = ((a ^ res) & (b ^ res)) < 0;
        return res;
    }

    void setArithFlags(int res) { n = res < 0; z = res == 0; c = aC; v = aV; }

    void setNZ(int res) { n = res < 0; z = res == 0; }

    /** Immediate-amount shifter (ARM data processing, LDR/STR register offset, Thumb format 1). */
    int shiftImm(int val, int sty, int amt) {
        switch (sty) {
            case 0:  // LSL
                if (amt == 0) { shC = c; return val; }
                shC = ((val >>> (32 - amt)) & 1) != 0;
                return val << amt;
            case 1:  // LSR, 0 means 32
                if (amt == 0) amt = 32;
                if (amt == 32) { shC = (val >>> 31) != 0; return 0; }
                shC = ((val >>> (amt - 1)) & 1) != 0;
                return val >>> amt;
            case 2:  // ASR, 0 means 32
                if (amt == 0) amt = 32;
                if (amt == 32) { shC = val < 0; return val >> 31; }
                shC = ((val >> (amt - 1)) & 1) != 0;
                return val >> amt;
            default: // ROR, 0 means RRX
                if (amt == 0) {
                    shC = (val & 1) != 0;
                    return (c ? 0x80000000 : 0) | (val >>> 1);
                }
                int res = Bits.rotateRight(val, amt);
                shC = res < 0;
                return res;
        }
    }

    /** Register-amount shifter: amt is the low byte of the shift register. */
    int shiftReg(int val, int sty, int amt) {
        if (amt == 0) { shC = c; return val; }
        switch (sty) {
            case 0:
                if (amt < 32) { shC = ((val >>> (32 - amt)) & 1) != 0; return val << amt; }
                shC = amt == 32 && (val & 1) != 0;
                return 0;
            case 1:
                if (amt < 32) { shC = ((val >>> (amt - 1)) & 1) != 0; return val >>> amt; }
                shC = amt == 32 && (val >>> 31) != 0;
                return 0;
            case 2:
                if (amt < 32) { shC = ((val >> (amt - 1)) & 1) != 0; return val >> amt; }
                shC = val < 0;
                return val >> 31;
            default:
                int r = amt & 31;
                if (r == 0) { shC = val < 0; return val; }
                int res = Bits.rotateRight(val, r);
                shC = res < 0;
                return res;
        }
    }

    /**
     * Rotate unaligned LDR results as ARMv5 does (the aligned word rotated by the address offset).
     * Off by default: with the rotation, N.O.V.A, Diamond Twister 2, Dungeon hunter 3, 92020 and
     * The Avengers fail (see the LDR alignment notes in the project wiki). Reading the four bytes at the
     * address without rotation makes the games above run.
     * Set to true to compare with the ARMv5 hardware behaviour.
     */
    public static boolean ROTATE_UNALIGNED_LDR = false;

    /** Test hook: the LDR word read used by the ARM and Thumb loads. */
    public int loadWordForTest(int addr) { return load32(addr); }

    /** LDR word at addr. Unaligned addresses read the four bytes at addr (default) or rotate (ROTATE_UNALIGNED_LDR). */
    int load32(int addr) {
        if (!ROTATE_UNALIGNED_LDR) return mem.r32(addr);
        int raw = mem.r32(addr & ~3);
        int rot = (addr & 3) * 8;
        return rot == 0 ? raw : Bits.rotateRight(raw, rot);
    }
}
