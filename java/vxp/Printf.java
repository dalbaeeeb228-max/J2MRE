package vxp;

/**
 * printf-style formatting for vm_vsprintf, ported from KaiMRE (engine.js vm_vsprintf).
 * Arguments come from the guest va_list at vaPtr: 32-bit words, doubles 8-byte aligned.
 * Supported: flags - + space 0 #, width and precision (also *), length modifiers (ignored),
 * conversions d i u o x X c s p f F e E g G %. "%ls"/"%ws" are not wide here, as in KaiMRE.
 * Floats are formatted with integer arithmetic (CLDC has no float formatter); range is limited to what
 * a long holds after scaling, which covers normal game output.
 */
public final class Printf {
    static final int MAX_SPEC = 4096;
    static final int MAX_OUT = 65536;

    private final RawMem mem;
    private int fmt;
    private int va;
    /** Register arguments (r2, r3) for vm_sprintf; null when the arguments come only from va. */
    private int[] pre;
    private int preIdx;
    private int stackPtr;

    public Printf(RawMem mem) { this.mem = mem; }

    /** Formats with arguments that are in registers (regs, in order) and then on the stack at sp. */
    public String formatRegs(int fmtPtr, int[] regs, int sp) {
        this.pre = regs;
        this.preIdx = 0;
        this.stackPtr = sp;
        return run(fmtPtr);
    }

    /** Formats the guest string at fmt with the va_list at va. Returns the output as bytes-as-chars. */
    public String format(int fmtPtr, int vaPtr) {
        this.va = vaPtr;
        this.pre = null;
        return run(fmtPtr);
    }

    private String run(int fmtPtr) {
        this.fmt = fmtPtr;
        StringBuffer out = new StringBuffer();
        int guard = 0;
        while (guard++ < MAX_SPEC && out.length() < MAX_OUT) {
            int c = fetch();
            if (c == 0) break;
            if (c != '%') { out.append((char) c); fmt++; continue; }
            fmt++;
            boolean left = false, plus = false, space = false, zero = false, alt = false;
            for (;;) {
                int f = peek();
                if (f == '-') left = true;
                else if (f == '+') plus = true;
                else if (f == ' ') space = true;
                else if (f == '0') zero = true;
                else if (f == '#') alt = true;
                else break;
                fmt++;
            }
            int width = -1;
            if (peek() == '*') { fmt++; width = clampSpec(nextWord()); }
            else if (isDigit(peek())) width = readNumber();
            int prec = -1;
            if (peek() == '.') {
                fmt++;
                if (peek() == '*') { fmt++; prec = clampSpec(nextWord()); }
                else if (isDigit(peek())) prec = readNumber();
                else prec = 0;
            }
            while ("lLhqztj".indexOf(peek()) >= 0 && peek() != 0) fmt++;
            int conv = fetch();
            fmt++;
            String body;
            boolean numeric = "diuoxX".indexOf(conv) >= 0;
            boolean floating = "fFeEgG".indexOf(conv) >= 0;
            String sign = "";
            switch (conv) {
                case 'd': case 'i': {
                    int v = nextWord();
                    body = Integer.toString(v);
                    if (body.charAt(0) == '-') { sign = "-"; body = body.substring(1); }
                    else if (plus) sign = "+";
                    else if (space) sign = " ";
                    break;
                }
                case 'u': body = unsigned(nextWord(), 10); break;
                case 'o': body = unsigned(nextWord(), 8); break;
                case 'x': body = unsigned(nextWord(), 16); if (alt && !isZero(body)) sign = "0x"; break;
                case 'X': body = upper(unsigned(nextWord(), 16)); if (alt && !isZero(body)) sign = "0X"; break;
                case 'c': body = String.valueOf((char) (nextWord() & 0xFF)); break;
                case 's': {
                    int p = nextWord();
                    if (p == 0) body = "(null)";
                    else body = readCString(p, prec >= 0 ? prec : MAX_OUT);
                    if (prec >= 0 && body.length() > prec) body = body.substring(0, prec);
                    break;
                }
                case 'p': body = new StringBuffer("0x").append(unsigned(nextWord(), 16)).toString(); break;
                case '%': body = "%"; break;
                case 'f': case 'F': case 'e': case 'E': case 'g': case 'G': {
                    double v = nextDouble();
                    int p = prec >= 0 ? prec : 6;
                    if (v < 0 || (v == 0 && 1 / v < 0)) { sign = "-"; v = -v; }
                    else if (plus) sign = "+";
                    else if (space) sign = " ";
                    if (conv == 'f' || conv == 'F') body = fixed(v, Math.min(p, 15));
                    else if (conv == 'e' || conv == 'E') body = expo(v, Math.min(p, 15));
                    else body = general(v, p == 0 ? 1 : Math.min(p, 15), alt);
                    if (conv == 'E' || conv == 'G' || conv == 'F') body = upper(body);
                    if (Double.isNaN(v) || Double.isInfinite(v)) zero = false;
                    break;
                }
                default:
                    body = new StringBuffer("%").append((char) conv).toString();
                    break;
            }
            if (numeric && prec >= 0) { while (body.length() < prec) body = new StringBuffer("0").append(body).toString(); }
            if (conv == 'd' || conv == 'i') { if (prec == 0 && isZero(body)) body = ""; }
            String text = new StringBuffer(sign).append(body).toString();
            if (width > text.length()) {
                int pad = width - text.length();
                if (left) text = new StringBuffer(text).append(spaces(pad)).toString();
                else if (zero && (numeric || floating)) text = new StringBuffer(sign).append(zeros(pad)).append(body).toString();
                else text = new StringBuffer(spaces(pad)).append(text).toString();
            }
            out.append(text);
        }
        return out.toString();
    }

    // ---- guest reads ----

    private int peek() {
        if (!mem.mapped(fmt, 1)) return 0;
        return mem.r8(fmt);
    }

    private int fetch() { return peek(); }

    private int nextWord() {
        if (pre != null) {
            if (preIdx < pre.length) return pre[preIdx++];
            int v = mem.mapped(stackPtr, 4) ? mem.r32(stackPtr) : 0;
            stackPtr += 4;
            return v;
        }
        int v = 0;
        if (mem.mapped(va, 4)) v = mem.r32(va);
        va += 4;
        return v;
    }

    private double nextDouble() {
        if (pre != null) {                                     // EABI: the pair is read as two words (alignment ignored)
            long lo = nextWord() & 0xFFFFFFFFL, hi = nextWord() & 0xFFFFFFFFL;
            return Double.longBitsToDouble((hi << 32) | lo);
        }
        if ((va & 7) != 0) va += 4;
        long bits = 0;
        if (mem.mapped(va, 8)) {
            long lo = mem.r32(va) & 0xFFFFFFFFL, hi = mem.r32(va + 4) & 0xFFFFFFFFL;
            bits = (hi << 32) | lo;
        }
        va += 8;
        return Double.longBitsToDouble(bits);
    }

    private String readCString(int p, int max) {
        StringBuffer s = new StringBuffer();
        for (int i = 0; i < max && mem.mapped(p + i, 1); i++) {
            int c = mem.r8(p + i);
            if (c == 0) break;
            s.append((char) c);
        }
        return s.toString();
    }

    // ---- helpers ----

    private static boolean isDigit(int c) { return c >= '0' && c <= '9'; }

    private int readNumber() {
        int v = 0;
        while (isDigit(peek())) {
            if (v < MAX_SPEC) v = v * 10 + (peek() - '0');
            fmt++;
        }
        return clampSpec(v);
    }

    private static int clampSpec(int v) { return v < 0 ? 0 : (v > MAX_SPEC ? MAX_SPEC : v); }

    private static boolean isZero(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) != '0') return false;
        return true;
    }

    private static String spaces(int n) { return rep(' ', n); }
    private static String zeros(int n) { return rep('0', n); }
    private static String rep(char c, int n) {
        StringBuffer b = new StringBuffer();
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }

    private static String upper(String s) {
        StringBuffer b = new StringBuffer(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
        }
        return b.toString();
    }

    /** Unsigned int in radix (32-bit, as C %u/%x/%o). */
    static String unsigned(int v, int radix) {
        if (v == 0) return "0";
        long u = v & 0xFFFFFFFFL;
        StringBuffer b = new StringBuffer();
        while (u > 0) {
            int d = (int) (u % radix);
            b.append((char) (d < 10 ? '0' + d : 'a' + d - 10));
            u /= radix;
        }
        return b.reverse().toString();
    }

    /** Fixed notation with p decimals, round half up. */
    static String fixed(double v, int p) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return "inf";
        if (v > 9.0e15 / pow10(p)) return "huge";
        long scaled = (long) (v * pow10(p) + 0.5);
        String digits = Long.toString(scaled);
        if (p == 0) return digits;
        while (digits.length() <= p) digits = new StringBuffer("0").append(digits).toString();
        return new StringBuffer(digits.substring(0, digits.length() - p)).append('.').append(digits.substring(digits.length() - p)).toString();
    }

    /** Exponent notation d.ddde+XX with p decimals. */
    static String expo(double v, int p) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return "inf";
        int e = 0;
        double m = v;
        if (m != 0) {
            while (m >= 10) { m /= 10; e++; }
            while (m < 1) { m *= 10; e--; }
        }
        String mant = fixed(m, p);
        if (mant.startsWith("10")) { // rounding carried into a new digit
            e++;
            m /= 10;
            mant = fixed(m, p);
        }
        StringBuffer b = new StringBuffer(mant).append('e').append(e < 0 ? '-' : '+');
        int ae = e < 0 ? -e : e;
        if (ae < 10) b.append('0');
        b.append(ae);
        return b.toString();
    }

    /** %g: fixed or exponent notation by exponent, trailing zeros removed unless '#'. */
    static String general(double v, int p, boolean alt) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return "inf";
        int x = 0;
        if (v != 0) {
            double m = v;
            while (m >= 10) { m /= 10; x++; }
            while (m < 1) { m *= 10; x--; }
        }
        String s;
        if (x < -4 || x >= p) s = expo(v, p - 1);
        else s = fixed(v, p - 1 - x);
        if (!alt) s = trimZeros(s);
        return s;
    }

    static String trimZeros(String s) {
        int e = s.indexOf('e');
        String mant = e < 0 ? s : s.substring(0, e);
        String tail = e < 0 ? "" : s.substring(e);
        if (mant.indexOf('.') >= 0) {
            int end = mant.length();
            while (end > 0 && mant.charAt(end - 1) == '0') end--;
            if (end > 0 && mant.charAt(end - 1) == '.') end--;
            mant = mant.substring(0, end);
        }
        return new StringBuffer(mant).append(tail).toString();
    }

    static double pow10(int p) {
        double r = 1;
        for (int i = 0; i < p; i++) r *= 10;
        return r;
    }
}
