package vxp;

/** ARM (A32) executor for ARMv5TE. Part 1: dispatch, multiply, halfword transfers. */
final class ArmCpu {
    private ArmCpu() {}

    static void exec(Cpu cpu, int pc, int insn) {
        int cc = insn >>> 28;
        if (cc == 0xF) {
            if (((insn >>> 25) & 7) == 5) {                        // BLX (immediate), always executes
                int target = pc + 8 + (((insn << 8) >> 8) << 2) + (((insn >>> 24) & 1) << 1);
                cpu.r[14] = pc + 4;
                cpu.thumb = true;
                cpu.r[15] = target & ~1;
                return;
            }
            throw unimpl(pc, insn);
        }
        if (!Cpu.cond(cpu, cc)) return;
        if (insn == Semihosting.SWI_WORD) { cpu.semihost.execute(cpu, pc, insn); return; }  // SWI 0x123456
        int top = (insn >>> 25) & 7;
        if (top == 0) {
            // Special encodings (BX, BLX, multiply, halfword) all have bits 27..25 == 000, so only group 0 is checked for them.
            if ((insn & 0x0FFFFFF0) == 0x012FFF10) {                   // BX Rm
                cpu.branchExchange(reg(cpu, insn & 15, pc, 8));
                return;
            }
            if ((insn & 0x0FFFFFF0) == 0x012FFF30) {                   // BLX Rm
                int t = reg(cpu, insn & 15, pc, 8);
                cpu.r[14] = pc + 4;
                cpu.branchExchange(t);
                return;
            }
            if ((insn & 0x0FC000F0) == 0x00000090) { multiply(cpu, pc, insn); return; }
            if ((insn & 0x0F8000F0) == 0x00800090) { multiplyLong(cpu, pc, insn); return; }
            if ((insn & 0x0E000090) == 0x00000090 && ((insn >>> 5) & 3) != 0) { halfword(cpu, pc, insn); return; }
        }
        switch (top) {
            case 0: case 1: dataProcessing(cpu, pc, insn); return;
            case 2: case 3: singleTransfer(cpu, pc, insn); return;
            case 4: blockTransfer(cpu, pc, insn); return;
            case 5: branch(cpu, pc, insn); return;
            default: throw unimpl(pc, insn);
        }
    }

    /** Register read as seen by an instruction fetched at pc; extra = 8 (normal) or 12 (register-shift / STR). */
    static int reg(Cpu cpu, int i, int pc, int extra) {
        return i == 15 ? pc + extra : cpu.r[i];
    }

    static IllegalStateException unimpl(int pc, int insn) {
        return new IllegalStateException(Str.of("unimplemented ARM insn 0x", Integer.toHexString(insn),
            " at 0x", Integer.toHexString(pc)));
    }

    static void multiply(Cpu cpu, int pc, int insn) {
        boolean acc = (insn & (1 << 21)) != 0, s = (insn & (1 << 20)) != 0;
        int rd = (insn >>> 16) & 15, rn = (insn >>> 12) & 15;
        int rs = (insn >>> 8) & 15, rm = insn & 15;
        int res = reg(cpu, rm, pc, 8) * reg(cpu, rs, pc, 8);
        if (acc) res += reg(cpu, rn, pc, 8);
        cpu.r[rd] = res;
        if (s) cpu.setNZ(res);
    }

    static void multiplyLong(Cpu cpu, int pc, int insn) {
        boolean signed = (insn & (1 << 22)) != 0, acc = (insn & (1 << 21)) != 0, s = (insn & (1 << 20)) != 0;
        int rdHi = (insn >>> 16) & 15, rdLo = (insn >>> 12) & 15;
        int rs = (insn >>> 8) & 15, rm = insn & 15;
        int a = reg(cpu, rm, pc, 8), b = reg(cpu, rs, pc, 8);
        long x = signed ? (long) a : (a & 0xFFFFFFFFL);
        long y = signed ? (long) b : (b & 0xFFFFFFFFL);
        long p = x * y;
        if (acc) p += ((long) cpu.r[rdHi] << 32) | (cpu.r[rdLo] & 0xFFFFFFFFL);
        cpu.r[rdLo] = (int) p;
        cpu.r[rdHi] = (int) (p >>> 32);
        if (s) { cpu.n = p < 0; cpu.z = p == 0; }
    }

    /** LDRH/STRH/LDRSB/LDRSH (LDRD/STRD of ARMv5E are not implemented and throw). */
    static void halfword(Cpu cpu, int pc, int insn) {
        boolean p = (insn & (1 << 24)) != 0, u = (insn & (1 << 23)) != 0;
        boolean imm = (insn & (1 << 22)) != 0, w = (insn & (1 << 21)) != 0, l = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15, rd = (insn >>> 12) & 15, sh = (insn >>> 5) & 3;
        int off = imm ? (((insn >>> 4) & 0xF0) | (insn & 15)) : reg(cpu, insn & 15, pc, 8);
        if (!u) off = -off;
        int base = reg(cpu, rn, pc, 8);
        int addr = p ? base + off : base;
        int value = 0;
        if (sh == 1) {
            if (l) value = cpu.mem.r16(addr & ~1);
            else cpu.mem.w16(addr & ~1, reg(cpu, rd, pc, 12));
        } else if (sh == 2 && l) {
            value = (byte) cpu.mem.r8(addr);
        } else if (sh == 3 && l) {
            value = (short) cpu.mem.r16(addr & ~1);
        } else {
            throw unimpl(pc, insn);
        }
        if ((!p || w) && !(l && rn == rd)) cpu.r[rn] = base + off;
        if (l) cpu.r[rd] = value;
    }

    static void dataProcessing(Cpu cpu, int pc, int insn) {
        int op = (insn >>> 21) & 15;
        boolean s = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15, rd = (insn >>> 12) & 15;
        int a, b;
        boolean shCarry;
        if ((insn & (1 << 25)) != 0) {                              // rotated 8-bit immediate
            int rot = ((insn >>> 8) & 15) * 2;
            b = Bits.rotateRight(insn & 0xFF, rot);
            shCarry = rot == 0 ? cpu.c : b < 0;
            a = reg(cpu, rn, pc, 8);
        } else {
            int rm = insn & 15, sty = (insn >>> 5) & 3;
            if ((insn & (1 << 4)) != 0) {                           // shift by register
                int amt = reg(cpu, (insn >>> 8) & 15, pc, 12) & 0xFF;
                b = cpu.shiftReg(reg(cpu, rm, pc, 12), sty, amt);
                a = reg(cpu, rn, pc, 12);
            } else {                                                // shift by immediate
                b = cpu.shiftImm(reg(cpu, rm, pc, 8), sty, (insn >>> 7) & 31);
                a = reg(cpu, rn, pc, 8);
            }
            shCarry = cpu.shC;
        }
        int res;
        boolean arith = false;
        boolean write = op < 8 || op > 11;                          // TST/TEQ/CMP/CMN do not write Rd
        switch (op) {
            case 0: case 8:  res = a & b; break;                    // AND, TST
            case 1: case 9:  res = a ^ b; break;                    // EOR, TEQ
            case 2:  res = cpu.arith(a, ~b, 1); arith = true; break;  // SUB
            case 3:  res = cpu.arith(b, ~a, 1); arith = true; break;  // RSB
            case 4: case 11: res = cpu.arith(a, b, 0); arith = true; break; // ADD, CMN
            case 5:  res = cpu.arith(a, b, cpu.c ? 1 : 0); arith = true; break;  // ADC
            case 6:  res = cpu.arith(a, ~b, cpu.c ? 1 : 0); arith = true; break; // SBC
            case 7:  res = cpu.arith(b, ~a, cpu.c ? 1 : 0); arith = true; break; // RSC
            case 10: res = cpu.arith(a, ~b, 1); arith = true; break;  // CMP
            case 12: res = a | b; break;                            // ORR
            case 13: res = b; break;                                // MOV
            case 14: res = a & ~b; break;                           // BIC
            default: res = ~b; break;                               // MVN
        }
        if (s || !write) {
            if (arith) cpu.setArithFlags(res);
            else { cpu.setNZ(res); cpu.c = shCarry; }
        }
        if (write) {
            if (rd == 15) cpu.r[15] = res & ~3;                     // ALU write to PC: no interworking in ARMv5
            else cpu.r[rd] = res;
        }
    }

    static void singleTransfer(Cpu cpu, int pc, int insn) {
        boolean regOff = (insn & (1 << 25)) != 0;
        boolean p = (insn & (1 << 24)) != 0, u = (insn & (1 << 23)) != 0;
        boolean b = (insn & (1 << 22)) != 0, w = (insn & (1 << 21)) != 0, l = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15, rd = (insn >>> 12) & 15;
        int off = regOff
            ? cpu.shiftImm(reg(cpu, insn & 15, pc, 8), (insn >>> 5) & 3, (insn >>> 7) & 31)
            : insn & 0xFFF;
        if (!u) off = -off;
        int base = reg(cpu, rn, pc, 8);
        int addr = p ? base + off : base;
        boolean writeback = !p || w;
        if (l) {
            int value = b ? cpu.mem.r8(addr) : cpu.load32(addr);
            if (writeback && rn != rd) cpu.r[rn] = base + off;
            if (rd == 15) cpu.branchExchange(value);                // LDR into PC interworks
            else cpu.r[rd] = value;
        } else {
            int value = reg(cpu, rd, pc, 12);
            if (b) cpu.mem.w8(addr, value);
            else cpu.mem.w32(addr & ~3, value);
            if (writeback) cpu.r[rn] = base + off;
        }
    }

    /** LDM/STM. The S bit (user-bank transfer) is ignored: there are no banked modes here. */
    static void blockTransfer(Cpu cpu, int pc, int insn) {
        boolean p = (insn & (1 << 24)) != 0, u = (insn & (1 << 23)) != 0;
        boolean w = (insn & (1 << 21)) != 0, l = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15, list = insn & 0xFFFF;
        int n = Bits.bitCount(list);
        int base = reg(cpu, rn, pc, 8);
        int addr, wb;
        if (u) { addr = p ? base + 4 : base; wb = base + 4 * n; }
        else   { addr = p ? base - 4 * n : base - 4 * n + 4; wb = base - 4 * n; }
        boolean rnInList = (list & (1 << rn)) != 0;
        int pcValue = 0;
        boolean loadedPc = false;
        for (int i = 0; i < 16; i++) {
            if ((list & (1 << i)) == 0) continue;
            if (l) {
                int v = cpu.mem.r32(addr);
                if (i == 15) { pcValue = v; loadedPc = true; }
                else cpu.r[i] = v;
            } else {
                cpu.mem.w32(addr, i == 15 ? pc + 12 : cpu.r[i]);
            }
            addr += 4;
        }
        if (w && !(l && rnInList)) cpu.r[rn] = wb;
        if (loadedPc) cpu.branchExchange(pcValue);
    }

    static void branch(Cpu cpu, int pc, int insn) {
        int off = ((insn << 8) >> 8) << 2;
        if ((insn & (1 << 24)) != 0) cpu.r[14] = pc + 4;
        cpu.r[15] = pc + 8 + off;
    }
}
