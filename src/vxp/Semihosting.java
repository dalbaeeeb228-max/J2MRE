package vxp;

import java.util.Vector;

/**
 * ARM semihosting SWI 0x123456 (word 0xEF123456), as dispatched by MRE runtime
 * semihosting() (lines 1177-1290) and stepArm (1279-1310). CLDC 1.1 port.
 *
 * Contract taken from the source:
 *   - MRE runtime matches the exact word -284019626 (= 0xEF123456) and calls semihosting();
 *     execution then continues at pc+4 (r[15] already holds pc+4 in Cpu.step).
 *   - Operation number = r0, argument block pointer = r1.
 *   - Only operations listed in {@link #execute} are implemented. Any other operation
 *     throws UnsupportedSemihosting with the operation number and register state.
 *     MRE runtime answers some of those with -1 or 0; this port does not copy those answers.
 */
public final class Semihosting {
    public static final int SWI_WORD = 0xEF123456;
    static final int MAX_LOG = 2000;

    /** Diagnostic for an operation that has no implementation. Message starts with "unimplemented". */
    public static final class UnsupportedSemihosting extends IllegalStateException {
        public final int op;
        public UnsupportedSemihosting(String message, int op) { super(message); this.op = op; }
    }

    /** Set when the guest exits (SYS_EXIT 0x18 or SYS_EXIT_EXTENDED 0x20). */
    public boolean exited;
    public int exitCode;
    /** Log lines (java.util.Vector of String). */
    public final Vector log = new Vector();
    /** Number of SWIs executed. */
    public int count;

    static int readSafe32(RawMem m, int a, int def) {
        try { return m.r32(a); } catch (IllegalStateException e) { return def; }
    }

    private static String hex(int v) { return Integer.toHexString(v); }

    /** Executes the SWI at pc. cpu.r[15] already equals pc+4 when this is called. */
    public void execute(Cpu cpu, int pc, int insn) {
        if (insn != SWI_WORD) {
            throw new IllegalStateException(new StringBuffer("unimplemented SWI 0x").append(hex(insn))
                    .append(" at 0x").append(hex(pc)).toString());
        }
        count++;
        int op = cpu.r[0];
        int block = cpu.r[1];
        StringBuffer detail = new StringBuffer();
        switch (op) {
            case 0x01: { // SYS_OPEN: block = {name ptr, mode, name len}; MRE runtime accepts only ":tt" (stdin/stdout)
                int name = readSafe32(cpu.mem, block, 0);
                int len = Math.min(Math.max(readSafe32(cpu.mem, block + 8, 0), 0), 256);
                String s = "";
                if (name != 0 && len > 0) {
                    try {
                        StringBuffer sb = new StringBuffer();
                        for (int i = 0; i < len; i++) sb.append((char) cpu.mem.r8(name + i));
                        s = sb.toString();
                    } catch (IllegalStateException e) { s = ""; }
                }
                cpu.r[0] = s.equals(":tt") ? 1 : -1;
                detail.append("open name=\"").append(s).append("\" -> ").append(cpu.r[0]);
                break;
            }
            case 0x02: // SYS_CLOSE
                cpu.r[0] = 0;
                detail.append("close, returns 0");
                break;
            case 0x05: { // SYS_WRITE: block = {fd, buf, len}; returns bytes NOT written
                int fd = readSafe32(cpu.mem, block, -1);
                int len = readSafe32(cpu.mem, block + 8, 0);
                cpu.r[0] = (fd == 1 || fd == 2) ? 0 : len;
                detail.append("write fd=").append(fd).append(" len=").append(len).append(" -> ").append(cpu.r[0]);
                break;
            }
            case 0x18: case 0x20: // SYS_EXIT / SYS_EXIT_EXTENDED
                exited = true;
                exitCode = op;
                cpu.r[0] = 0;
                detail.append("exit op=0x").append(hex(op));
                break;
            default:
                throw unsupported(cpu, pc, op);
        }
        if (log.size() < MAX_LOG) {
            log.addElement(new StringBuffer("swi pc=0x").append(hex(pc)).append(" op=0x").append(hex(op))
                    .append(" r1=0x").append(hex(block)).append(' ').append(detail.toString())
                    .append(" | after: ").append(state(cpu)).toString());
        }
    }

    /** Register state after the SWI returns: r0-r3, r14 (LR), r15 (next PC), Thumb bit, NZCV. */
    public static String state(Cpu cpu) {
        return new StringBuffer("r0=0x").append(hex(cpu.r[0])).append(" r1=0x").append(hex(cpu.r[1]))
            .append(" r2=0x").append(hex(cpu.r[2])).append(" r3=0x").append(hex(cpu.r[3]))
            .append(" lr=0x").append(hex(cpu.r[14])).append(" pc=0x").append(hex(cpu.r[15]))
            .append(" thumb=").append(cpu.thumb)
            .append(" nzcv=").append(cpu.n ? 1 : 0).append(cpu.z ? 1 : 0).append(cpu.c ? 1 : 0).append(cpu.v ? 1 : 0)
            .toString();
    }

    UnsupportedSemihosting unsupported(Cpu cpu, int pc, int op) {
        StringBuffer sb = new StringBuffer();
        sb.append("unimplemented semihosting op 0x").append(hex(op))
          .append(" (").append(op).append(") at SWI pc=0x").append(hex(pc));
        for (int i = 0; i < 4; i++) sb.append(" r").append(i).append("=0x").append(hex(cpu.r[i]));
        sb.append(" lr=0x").append(hex(cpu.r[14])).append(" sp=0x").append(hex(cpu.r[13]));
        return new UnsupportedSemihosting(sb.toString(), op);
    }
}
