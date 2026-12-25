package vxp;

/**
 * LZMA-alone decoder (CLDC 1.1 subset) for VXP payloads that do not start with a zlib header.
 * Port of the decoder in engine.js (yt class, At/or wrappers). Probability layout follows the
 * LZMA reference; output is kept linearly, so the whole output is the dictionary (capped by maxOut).
 */
public final class Lzma {

    public static final class LzmaException extends RuntimeException {
        public LzmaException(String m) { super(m); }
    }

    /** Decoded bytes and the input offset just after the range coder's last byte. */
    public static final class Result {
        public final byte[] bytes;
        public final int nextInputOffset;
        Result(byte[] bytes, int next) { this.bytes = bytes; this.nextInputOffset = next; }
    }

    private static final int TOP = 1 << 24;
    private static final int PROB_INIT = 1024;

    private final byte[] in;
    private int inPos;
    private int range;
    private int code;

    private final int lc, lp, pbMask;
    private final int maxOut;
    private byte[] out;
    private int outLen;

    private final int[] isMatch = new int[192];
    private final int[] isRep = new int[12];
    private final int[] isRepG0 = new int[12];
    private final int[] isRepG1 = new int[12];
    private final int[] isRepG2 = new int[12];
    private final int[] isRep0Long = new int[192];
    private final int[] posSlot = new int[4 * 64];
    private final int[] posDec = new int[114];
    private final int[] align = new int[16];
    private final int[] literal;
    private final Len lenDec = new Len();
    private final Len repLenDec = new Len();

    /** Length decoder: choice bits, low/mid trees per posState, high tree. */
    private static final class Len {
        final int[] choice = new int[2];
        final int[] low = new int[16 * 8];
        final int[] mid = new int[16 * 8];
        final int[] high = new int[256];
        Len() { fill(choice); fill(low); fill(mid); fill(high); }
    }

    private static void fill(int[] a) { for (int i = 0; i < a.length; i++) a[i] = PROB_INIT; }

    private Lzma(byte[] in, int start, int lc, int lp, int pb, int maxOut) {
        this.in = in;
        this.inPos = start;
        this.lc = lc;
        this.lp = lp;
        this.pbMask = (1 << pb) - 1;
        this.maxOut = maxOut;
        this.out = new byte[Math.min(Math.max(maxOut, 1), 65536)];
        this.literal = new int[0x300 << (lc + lp)];
        fill(isMatch); fill(isRep); fill(isRepG0); fill(isRepG1); fill(isRepG2); fill(isRep0Long);
        fill(posSlot); fill(posDec); fill(align); fill(literal);
    }

    // ---- range coder ----

    private int nextByte() {
        if (inPos >= in.length) throw new LzmaException("LZMA stream truncated");
        return in[inPos++] & 0xFF;
    }

    private void initRange() {
        if (nextByte() != 0) throw new LzmaException("LZMA range coder must start with zero byte");
        range = -1;
        code = 0;
        for (int i = 0; i < 4; i++) code = (code << 8) | nextByte();
    }

    private static boolean ult(int a, int b) { return (a ^ 0x80000000) < (b ^ 0x80000000); }

    private int bit(int[] probs, int idx) {
        int p = probs[idx];
        int bound = (range >>> 11) * p;
        int b;
        if (ult(code, bound)) {
            range = bound;
            probs[idx] = p + ((2048 - p) >>> 5);
            b = 0;
        } else {
            range = range - bound;
            code = code - bound;
            probs[idx] = p - (p >>> 5);
            b = 1;
        }
        if (ult(range, TOP)) {
            range = range << 8;
            code = (code << 8) | nextByte();
        }
        return b;
    }

    private int directBits(int n) {
        int res = 0;
        for (int i = 0; i < n; i++) {
            range = range >>> 1;
            code = code - range;
            int t = 0 - (code >>> 31);
            code = code + (range & t);
            if (code == range) throw new LzmaException("LZMA range coder corrupt");
            if (ult(range, TOP)) {
                range = range << 8;
                code = (code << 8) | nextByte();
            }
            res = (res << 1) + (t + 1);
        }
        return res;
    }

    private int bitTree(int[] probs, int base, int bits) {
        int m = 1;
        for (int i = 0; i < bits; i++) m = (m << 1) | bit(probs, base + m);
        return m - (1 << bits);
    }

    private int reverseTree(int[] probs, int base, int bits) {
        int m = 1, sym = 0;
        for (int i = 0; i < bits; i++) {
            int b = bit(probs, base + m);
            m = (m << 1) | b;
            sym |= b << i;
        }
        return sym;
    }

    private int lenDecode(Len l, int posState) {
        if (bit(l.choice, 0) == 0) return bitTree(l.low, posState * 8, 3);
        if (bit(l.choice, 1) == 0) return 8 + bitTree(l.mid, posState * 8, 3);
        return 16 + bitTree(l.high, 0, 8);
    }

    // ---- output ----

    private void put(int b) {
        if (outLen == out.length) {
            if (out.length >= maxOut) throw new LzmaException("LZMA output exceeds cap");
            int n = Math.min(out.length * 2, maxOut);
            byte[] t = new byte[n];
            System.arraycopy(out, 0, t, 0, outLen);
            out = t;
        }
        out[outLen++] = (byte) b;
    }

    // ---- main loop ----

    private int decodeLoop(int size) {
        int state = 0, rep0 = 0, rep1 = 0, rep2 = 0, rep3 = 0;
        while (size < 0 || outLen < size) {
            int posState = outLen & pbMask;
            if (bit(isMatch, (state << 4) + posState) == 0) {
                int prev = outLen == 0 ? 0 : out[outLen - 1] & 0xFF;
                int litBase = (((outLen & ((1 << lp) - 1)) << lc) + (prev >>> (8 - lc))) * 0x300;
                int sym = 1;
                if (state >= 7) {
                    int matchByte = out[outLen - rep0 - 1] & 0xFF;
                    for (int k = 7; k >= 0; k--) {
                        int mb = (matchByte >> 7) & 1;
                        matchByte <<= 1;
                        int b = bit(literal, litBase + ((1 + mb) << 8) + sym);
                        sym = (sym << 1) | b;
                        if (b != mb) {
                            while (sym < 256) sym = (sym << 1) | bit(literal, litBase + sym);
                            break;
                        }
                    }
                } else {
                    while (sym < 256) sym = (sym << 1) | bit(literal, litBase + sym);
                }
                put(sym & 0xFF);
                state = state < 4 ? 0 : (state < 10 ? state - 3 : state - 6);
                continue;
            }
            int len;
            if (bit(isRep, state) == 1) {
                if (outLen == 0) throw new LzmaException("LZMA rep match at start");
                if (bit(isRepG0, state) == 0) {
                    if (bit(isRep0Long, (state << 4) + posState) == 0) {
                        state = state < 7 ? 9 : 11;
                        if (rep0 >= outLen) throw new LzmaException("LZMA invalid distance");
                        put(out[outLen - rep0 - 1]);
                        continue;
                    }
                } else {
                    int dist;
                    if (bit(isRepG1, state) == 0) {
                        dist = rep1;
                    } else {
                        if (bit(isRepG2, state) == 0) {
                            dist = rep2;
                        } else {
                            dist = rep3;
                            rep3 = rep2;
                        }
                        rep2 = rep1;
                    }
                    rep1 = rep0;
                    rep0 = dist;
                }
                len = 2 + lenDecode(repLenDec, posState);
                state = state < 7 ? 8 : 11;
            } else {
                rep3 = rep2;
                rep2 = rep1;
                rep1 = rep0;
                len = 2 + lenDecode(lenDec, posState);
                state = state < 7 ? 7 : 10;
                int slot = bitTree(posSlot, (len < 6 ? len - 2 : 3) * 64, 6);
                if (slot >= 4) {
                    int nd = (slot >> 1) - 1;
                    int dist = (2 | (slot & 1)) << nd;
                    if (slot < 14) {
                        dist += reverseTree(posDec, dist - slot - 1, nd);
                    } else {
                        dist += directBits(nd - 4) << 4;
                        dist += reverseTree(align, 0, 4);
                    }
                    if (dist == -1) {
                        if (size >= 0) throw new LzmaException("LZMA EOS marker with known size");
                        break;
                    }
                    rep0 = dist;
                } else {
                    rep0 = slot;
                }
            }
            if (rep0 < 0 || rep0 >= outLen) throw new LzmaException("LZMA invalid distance");
            if (size >= 0 && outLen + len > size) throw new LzmaException("LZMA length overrun");
            for (int k = 0; k < len; k++) put(out[outLen - rep0 - 1]);
        }
        return outLen;
    }

    /**
     * Decodes one LZMA stream whose range coder starts at rcStart. size &lt; 0 means the stream ends with an
     * end marker. Throws LzmaException on any malformation.
     */
    public static Result decode(byte[] in, int rcStart, int size, int props, int maxOut) {
        if (props < 0 || props >= 225) throw new LzmaException("LZMA bad properties");
        int lc = props % 9, lp = (props / 9) % 5, pb = props / 45;
        if (pb > 4) throw new LzmaException("LZMA bad properties");
        Lzma d = new Lzma(in, rcStart, lc, lp, pb, maxOut);
        d.initRange();
        d.decodeLoop(size);
        byte[] res = new byte[d.outLen];
        System.arraycopy(d.out, 0, res, 0, d.outLen);
        return new Result(res, d.inPos);
    }

    /**
     * LZMA-alone at offset p, as engine.js At(): first without a size field (range coder at p+5, end marker
     * required), then with the 8-byte size field (range coder at p+13). Returns null when neither decodes.
     */
    public static Result alone(byte[] f, int p, int maxOut) {
        if (p < 0 || p + 6 > f.length) return null;
        int props = f[p] & 0xFF;
        if (props >= 225) return null;
        try {
            return decode(f, p + 5, -1, props, maxOut);
        } catch (RuntimeException e) {
            // fall through to the sized variant
        }
        if (p + 14 > f.length) return null;
        long n = 0;
        for (int i = 0; i < 8; i++) n |= ((long) (f[p + 5 + i] & 0xFF)) << (8 * i);
        int size = (n <= 0 || n > maxOut) ? -1 : (int) n;
        try {
            return decode(f, p + 13, size, props, maxOut);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
