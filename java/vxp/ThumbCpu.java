package vxp;

/** Thumb (T16) executor for ARMv5TE. Part 1: formats 1-6 (shift, add/sub, imm ops, ALU, hi-reg, PC load). */
final class ThumbCpu {
    private ThumbCpu() {}

    /** Register read for Thumb: PC reads as fetch+4. */
    static int rdv(Cpu cpu, int i, int pc) { return i == 15 ? pc + 4 : cpu.r[i]; }

    /** Hi-register write: writing PC branches within Thumb state (bit 0 ignored). */
    static void writeHi(Cpu cpu, int rd, int v) {
        if (rd == 15) cpu.r[15] = v & ~1;
        else cpu.r[rd] = v;
    }

    static IllegalStateException unimpl(int pc, int hw) {
        return new IllegalStateException(Str.of("unimplemented Thumb insn 0x", Integer.toHexString(hw),
            " at 0x", Integer.toHexString(pc)));
    }

    static void exec(Cpu cpu, int pc, int hw) {
        int top5 = hw >>> 11;
        if ((hw >>> 13) == 0 && top5 != 3) {                        // format 1: LSL/LSR/ASR #imm5
            int res = cpu.shiftImm(cpu.r[(hw >>> 3) & 7], (hw >>> 11) & 3, (hw >>> 6) & 31);
            cpu.r[hw & 7] = res;
            cpu.setNZ(res);
            cpu.c = cpu.shC;
            return;
        }
        if (top5 == 3) {                                            // format 2: ADD/SUB reg or imm3
            int imm = (hw >>> 10) & 1, sub = (hw >>> 9) & 1, rnImm = (hw >>> 6) & 7;
            int a = cpu.r[(hw >>> 3) & 7];
            int b = imm != 0 ? rnImm : cpu.r[rnImm];
            int res = sub != 0 ? cpu.arith(a, ~b, 1) : cpu.arith(a, b, 0);
            cpu.r[hw & 7] = res;
            cpu.setArithFlags(res);
            return;
        }
        if ((hw >>> 13) == 1) {                                     // format 3: MOV/CMP/ADD/SUB imm8
            int op = (hw >>> 11) & 3, rd = (hw >>> 8) & 7, imm = hw & 0xFF;
            if (op == 0) {
                cpu.r[rd] = imm;
                cpu.setNZ(imm);
            } else if (op == 1) {
                cpu.setArithFlags(cpu.arith(cpu.r[rd], ~imm, 1));
            } else {
                int res = op == 2 ? cpu.arith(cpu.r[rd], imm, 0) : cpu.arith(cpu.r[rd], ~imm, 1);
                cpu.r[rd] = res;
                cpu.setArithFlags(res);
            }
            return;
        }
        if ((hw >>> 10) == 0x10) {                                  // format 4: register ALU ops
            int op = (hw >>> 6) & 15, rd = hw & 7;
            int a = cpu.r[rd], b = cpu.r[(hw >>> 3) & 7];
            int res = 0;
            boolean arith = false, shift = false, write = true;
            switch (op) {
                case 0:  res = a & b; break;                                   // AND
                case 1:  res = a ^ b; break;                                   // EOR
                case 2:  res = cpu.shiftReg(a, 0, b & 0xFF); shift = true; break; // LSL
                case 3:  res = cpu.shiftReg(a, 1, b & 0xFF); shift = true; break; // LSR
                case 4:  res = cpu.shiftReg(a, 2, b & 0xFF); shift = true; break; // ASR
                case 5:  res = cpu.arith(a, b, cpu.c ? 1 : 0); arith = true; break; // ADC
                case 6:  res = cpu.arith(a, ~b, cpu.c ? 1 : 0); arith = true; break; // SBC
                case 7:  res = cpu.shiftReg(a, 3, b & 0xFF); shift = true; break; // ROR
                case 8:  res = a & b; write = false; break;                    // TST
                case 9:  res = cpu.arith(0, ~b, 1); arith = true; break;       // NEG
                case 10: res = cpu.arith(a, ~b, 1); arith = true; write = false; break; // CMP
                case 11: res = cpu.arith(a, b, 0); arith = true; write = false; break;  // CMN
                case 12: res = a | b; break;                                   // ORR
                case 13: res = a * b; break;                                   // MUL
                case 14: res = a & ~b; break;                                  // BIC
                default: res = ~b; break;                                      // MVN
            }
            if (write) cpu.r[rd] = res;
            if (arith) cpu.setArithFlags(res);
            else { cpu.setNZ(res); if (shift) cpu.c = cpu.shC; }
            return;
        }
        if ((hw >>> 10) == 0x11) {                                  // format 5: hi-register ops, BX/BLX
            int op = (hw >>> 8) & 3, h1 = (hw >>> 7) & 1, h2 = (hw >>> 6) & 1;
            int rd = (hw & 7) | (h1 << 3), rs = ((hw >>> 3) & 7) | (h2 << 3);
            switch (op) {
                case 0: writeHi(cpu, rd, rdv(cpu, rd, pc) + rdv(cpu, rs, pc)); return;   // ADD
                case 1: cpu.setArithFlags(cpu.arith(rdv(cpu, rd, pc), ~rdv(cpu, rs, pc), 1)); return; // CMP
                case 2: writeHi(cpu, rd, rdv(cpu, rs, pc)); return;                       // MOV
                default: {                                                                 // BX / BLX
                    int target = rdv(cpu, rs, pc);
                    if (h1 != 0) cpu.r[14] = (pc + 2) | 1;
                    cpu.branchExchange(target);
                    return;
                }
            }
        }
        if ((hw >>> 11) == 9) {                                     // format 6: LDR Rd,[PC,#imm8*4]
            int addr = ((pc + 4) & ~3) + ((hw & 0xFF) << 2);
            cpu.r[(hw >>> 8) & 7] = cpu.mem.r32(addr);
            return;
        }
        execMemory(cpu, pc, hw);
    }

    /** Part 2: formats 7-19 (load/store, SP-relative, push/pop, multiple, branches). */
    static void execMemory(Cpu cpu, int pc, int hw) {
        int top5 = hw >>> 11;
        if ((hw >>> 12) == 5) {                                     // formats 7 and 8: register offset
            int rd = hw & 7, rb = (hw >>> 3) & 7, ro = (hw >>> 6) & 7;
            int addr = cpu.r[rb] + cpu.r[ro];
            int l = (hw >>> 11) & 1, x = (hw >>> 10) & 1;
            if (((hw >>> 9) & 1) == 0) {
                if (l == 0) {
                    if (x == 0) cpu.mem.w32(addr & ~3, cpu.r[rd]);  // STR
                    else cpu.mem.w8(addr, cpu.r[rd]);               // STRB
                } else {
                    if (x == 0) cpu.r[rd] = cpu.load32(addr);       // LDR
                    else cpu.r[rd] = cpu.mem.r8(addr);              // LDRB
                }
            } else {
                if (x == 0 && l == 0) cpu.mem.w16(addr & ~1, cpu.r[rd]);   // STRH
                else if (x == 0) cpu.r[rd] = cpu.mem.r16(addr & ~1);       // LDRH
                else if (l == 0) cpu.r[rd] = (byte) cpu.mem.r8(addr);      // LDSB
                else cpu.r[rd] = (short) cpu.mem.r16(addr & ~1);           // LDSH
            }
            return;
        }
        if ((hw >>> 13) == 3) {                                     // format 9: word/byte imm5
            int b = (hw >>> 12) & 1, l = (hw >>> 11) & 1, off = (hw >>> 6) & 31;
            int rb = (hw >>> 3) & 7, rd = hw & 7;
            if (b == 0) {
                int addr = cpu.r[rb] + (off << 2);
                if (l != 0) cpu.r[rd] = cpu.load32(addr);
                else cpu.mem.w32(addr & ~3, cpu.r[rd]);
            } else {
                int addr = cpu.r[rb] + off;
                if (l != 0) cpu.r[rd] = cpu.mem.r8(addr);
                else cpu.mem.w8(addr, cpu.r[rd]);
            }
            return;
        }
        if ((hw >>> 12) == 8) {                                     // format 10: halfword imm5
            int l = (hw >>> 11) & 1, rd = hw & 7;
            int addr = cpu.r[(hw >>> 3) & 7] + (((hw >>> 6) & 31) << 1);
            if (l != 0) cpu.r[rd] = cpu.mem.r16(addr & ~1);
            else cpu.mem.w16(addr & ~1, cpu.r[rd]);
            return;
        }
        if ((hw >>> 12) == 9) {                                     // format 11: SP-relative word
            int rd = (hw >>> 8) & 7, addr = cpu.r[13] + ((hw & 0xFF) << 2);
            if (((hw >>> 11) & 1) != 0) cpu.r[rd] = cpu.load32(addr);
            else cpu.mem.w32(addr & ~3, cpu.r[rd]);
            return;
        }
        if ((hw >>> 12) == 0xA) {                                   // format 12: ADD Rd,SP|PC,#imm8*4
            int base = ((hw >>> 11) & 1) != 0 ? cpu.r[13] : ((pc + 4) & ~3);
            cpu.r[(hw >>> 8) & 7] = base + ((hw & 0xFF) << 2);
            return;
        }
        if ((hw >>> 8) == 0xB0) {                                   // format 13: ADD/SUB SP,#imm7*4
            int imm = (hw & 0x7F) << 2;
            cpu.r[13] = ((hw >>> 7) & 1) != 0 ? cpu.r[13] - imm : cpu.r[13] + imm;
            return;
        }
        if ((hw >>> 12) == 0xB && ((hw >>> 9) & 3) == 2) {          // format 14: PUSH/POP
            boolean l = ((hw >>> 11) & 1) != 0, extra = ((hw >>> 8) & 1) != 0;
            int list = hw & 0xFF;
            if (!l) {
                int n = Bits.bitCount(list) + (extra ? 1 : 0);
                int addr = cpu.r[13] - 4 * n;
                cpu.r[13] = addr;
                for (int i = 0; i < 8; i++) {
                    if ((list & (1 << i)) != 0) { cpu.mem.w32(addr, cpu.r[i]); addr += 4; }
                }
                if (extra) cpu.mem.w32(addr, cpu.r[14]);
            } else {
                int addr = cpu.r[13];
                for (int i = 0; i < 8; i++) {
                    if ((list & (1 << i)) != 0) { cpu.r[i] = cpu.mem.r32(addr); addr += 4; }
                }
                int pcValue = 0;
                if (extra) { pcValue = cpu.mem.r32(addr); addr += 4; }
                cpu.r[13] = addr;
                if (extra) cpu.branchExchange(pcValue);             // POP {pc} interworks
            }
            return;
        }
        if ((hw >>> 12) == 0xC) {                                   // format 15: LDMIA/STMIA
            boolean l = ((hw >>> 11) & 1) != 0;
            int rb = (hw >>> 8) & 7, list = hw & 0xFF, addr = cpu.r[rb];
            boolean rbIn = (list & (1 << rb)) != 0;
            for (int i = 0; i < 8; i++) {
                if ((list & (1 << i)) == 0) continue;
                if (l) cpu.r[i] = cpu.mem.r32(addr);
                else cpu.mem.w32(addr, cpu.r[i]);
                addr += 4;
            }
            if (!(l && rbIn)) cpu.r[rb] = addr;
            return;
        }
        if ((hw >>> 12) == 0xD) {                                   // format 16: conditional branch
            int cc = (hw >>> 8) & 15;
            if (cc >= 14) throw unimpl(pc, hw);                     // 0xE undefined, 0xF = SWI (not supported)
            if (Cpu.cond(cpu, cc)) cpu.r[15] = pc + 4 + (((hw << 24) >> 24) << 1);
            return;
        }
        if (top5 == 0x1C) {                                         // format 18: unconditional B
            cpu.r[15] = pc + 4 + (((hw << 21) >> 21) << 1);
            return;
        }
        if (top5 == 0x1E) {                                         // format 19: BL prefix (high 11 bits)
            cpu.r[14] = pc + 4 + (((hw << 21) >> 21) << 12);
            return;
        }
        if (top5 == 0x1F) {                                         // BL suffix (low 11 bits)
            int t = cpu.r[14] + ((hw & 0x7FF) << 1);
            cpu.r[14] = (pc + 2) | 1;
            cpu.r[15] = t & ~1;
            return;
        }
        if (top5 == 0x1D) {                                         // BLX suffix: switches to ARM
            int t = (cpu.r[14] + ((hw & 0x7FF) << 1)) & ~3;
            cpu.r[14] = (pc + 2) | 1;
            cpu.thumb = false;
            cpu.r[15] = t;
            return;
        }
        throw unimpl(pc, hw);
    }
}
