package vxp;

/**
 * zlib (RFC 1950 / RFC 1951) decoder for CLDC 1.1.
 * No zip-library classes and no collection classes. Puff-style canonical Huffman decoding.
 */
public final class ZInflate {

    /** Thrown for any malformed, truncated or over-limit input. */
    public static final class ZInflateException extends Exception {
        public ZInflateException(String msg) { super(msg); }
    }

    private static final int MAXBITS = 15;
    private static final int[] LBASE = {3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258};
    private static final int[] LEXT = {0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0};
    private static final int[] DBASE = {1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577};
    private static final int[] DEXT = {0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13};
    private static final int[] CLORDER = {16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15};

    private static final class Huff {
        final int[] count = new int[MAXBITS + 1];
        final int[] symbol;
        Huff(int n) { symbol = new int[n]; }
    }

    private static Huff fixedLit;
    private static Huff fixedDist;

    private final byte[] in;
    private int inPos;
    private int bitBuf;
    private int bitCnt;
    private byte[] out;
    private int outLen;
    private final int maxOut;

    private ZInflate(byte[] in, int off, int maxOut) {
        this.in = in;
        this.inPos = off;
        this.maxOut = maxOut;
        int guess = (in.length - off) * 4;
        if (guess < 1024) guess = 1024;
        if (guess > maxOut) guess = maxOut;
        this.out = new byte[guess];
    }

    /**
     * Inflates one zlib stream starting at src[off].
     * consumedOut[0] receives the number of input bytes used, header and Adler-32 trailer included.
     */
    public static byte[] inflateZlib(byte[] src, int off, int maxOut, int[] consumedOut) throws ZInflateException {
        if (off < 0 || off + 2 > src.length) throw new ZInflateException("truncated zlib header");
        int cmf = src[off] & 0xff;
        int flg = src[off + 1] & 0xff;
        if ((cmf & 0x0f) != 8 || (cmf >> 4) > 7) throw new ZInflateException("not a deflate stream");
        if (((cmf << 8) | flg) % 31 != 0) throw new ZInflateException("bad zlib header check");
        if ((flg & 0x20) != 0) throw new ZInflateException("preset dictionary not supported");
        ZInflate z = new ZInflate(src, off + 2, maxOut);
        z.run();
        if (z.inPos + 4 > src.length) throw new ZInflateException("truncated adler32 trailer");
        int p = z.inPos;
        int want = ((src[p] & 0xff) << 24) | ((src[p + 1] & 0xff) << 16) | ((src[p + 2] & 0xff) << 8) | (src[p + 3] & 0xff);
        if (want != adler32(z.out, z.outLen)) throw new ZInflateException("adler32 mismatch");
        consumedOut[0] = z.inPos + 4 - off;
        byte[] res = new byte[z.outLen];
        System.arraycopy(z.out, 0, res, 0, z.outLen);
        return res;
    }

    static int adler32(byte[] d, int len) {
        int a = 1, b = 0;
        for (int i = 0; i < len; i++) {
            a = (a + (d[i] & 0xff)) % 65521;
            b = (b + a) % 65521;
        }
        return (b << 16) | a;
    }

    private int bits(int need) throws ZInflateException {
        int val = bitBuf;
        while (bitCnt < need) {
            if (inPos >= in.length) throw new ZInflateException("truncated deflate data");
            val |= (in[inPos++] & 0xff) << bitCnt;
            bitCnt += 8;
        }
        bitBuf = val >>> need;
        bitCnt -= need;
        return val & ((1 << need) - 1);
    }

    private static Huff construct(int[] length, int off, int n) throws ZInflateException {
        Huff h = new Huff(n);
        for (int i = 0; i < n; i++) h.count[length[off + i]]++;
        if (h.count[0] == n) return h;
        int left = 1;
        for (int len = 1; len <= MAXBITS; len++) {
            left <<= 1;
            left -= h.count[len];
            if (left < 0) throw new ZInflateException("over-subscribed Huffman code");
        }
        int[] offs = new int[MAXBITS + 1];
        for (int len = 1; len < MAXBITS; len++) offs[len + 1] = offs[len] + h.count[len];
        for (int sym = 0; sym < n; sym++) {
            int l = length[off + sym];
            if (l != 0) h.symbol[offs[l]++] = sym;
        }
        return h;
    }

    private int decode(Huff h) throws ZInflateException {
        int code = 0, first = 0, index = 0;
        for (int len = 1; len <= MAXBITS; len++) {
            code |= bits(1);
            int count = h.count[len];
            if (code - count < first) return h.symbol[index + (code - first)];
            index += count;
            first += count;
            first <<= 1;
            code <<= 1;
        }
        throw new ZInflateException("invalid Huffman code");
    }

    private static synchronized void buildFixed() throws ZInflateException {
        if (fixedLit != null) return;
        int[] len = new int[288];
        int i = 0;
        for (; i < 144; i++) len[i] = 8;
        for (; i < 256; i++) len[i] = 9;
        for (; i < 280; i++) len[i] = 7;
        for (; i < 288; i++) len[i] = 8;
        fixedLit = construct(len, 0, 288);
        int[] dl = new int[30];
        for (int k = 0; k < 30; k++) dl[k] = 5;
        fixedDist = construct(dl, 0, 30);
    }

    private void put(byte b) throws ZInflateException {
        if (outLen == out.length) {
            if (out.length >= maxOut) throw new ZInflateException("output exceeds limit");
            int ns = out.length * 2;
            if (ns > maxOut) ns = maxOut;
            byte[] n = new byte[ns];
            System.arraycopy(out, 0, n, 0, outLen);
            out = n;
        }
        out[outLen++] = b;
    }

    private void run() throws ZInflateException {
        int last;
        do {
            last = bits(1);
            int type = bits(2);
            if (type == 0) {
                stored();
            } else if (type == 1) {
                buildFixed();
                codes(fixedLit, fixedDist);
            } else if (type == 2) {
                dynamic();
            } else {
                throw new ZInflateException("invalid block type");
            }
        } while (last == 0);
    }

    private void stored() throws ZInflateException {
        bitBuf = 0;
        bitCnt = 0;
        if (inPos + 4 > in.length) throw new ZInflateException("truncated stored block");
        int len = (in[inPos] & 0xff) | ((in[inPos + 1] & 0xff) << 8);
        int nlen = (in[inPos + 2] & 0xff) | ((in[inPos + 3] & 0xff) << 8);
        if ((len ^ 0xffff) != nlen) throw new ZInflateException("stored block length check failed");
        inPos += 4;
        if (inPos + len > in.length) throw new ZInflateException("truncated stored data");
        for (int i = 0; i < len; i++) put(in[inPos++]);
    }

    private void dynamic() throws ZInflateException {
        int nlen = bits(5) + 257;
        int ndist = bits(5) + 1;
        int ncode = bits(4) + 4;
        if (nlen > 286 || ndist > 30) throw new ZInflateException("bad code counts");
        int[] cl = new int[19];
        for (int i = 0; i < ncode; i++) cl[CLORDER[i]] = bits(3);
        Huff clCode = construct(cl, 0, 19);
        int total = nlen + ndist;
        int[] ll = new int[total];
        int index = 0;
        while (index < total) {
            int sym = decode(clCode);
            if (sym < 16) {
                ll[index++] = sym;
            } else {
                int val = 0, rep;
                if (sym == 16) {
                    if (index == 0) throw new ZInflateException("repeat with no previous length");
                    val = ll[index - 1];
                    rep = 3 + bits(2);
                } else if (sym == 17) {
                    rep = 3 + bits(3);
                } else {
                    rep = 11 + bits(7);
                }
                if (index + rep > total) throw new ZInflateException("too many code lengths");
                while (rep-- > 0) ll[index++] = val;
            }
        }
        if (ll[256] == 0) throw new ZInflateException("no end-of-block code");
        Huff lit = construct(ll, 0, nlen);
        Huff dist = construct(ll, nlen, ndist);
        codes(lit, dist);
    }

    private void codes(Huff lit, Huff dist) throws ZInflateException {
        for (;;) {
            int sym = decode(lit);
            if (sym < 256) {
                put((byte) sym);
            } else if (sym == 256) {
                return;
            } else {
                sym -= 257;
                if (sym >= 29) throw new ZInflateException("bad length symbol");
                int len = LBASE[sym] + bits(LEXT[sym]);
                int ds = decode(dist);
                if (ds >= 30) throw new ZInflateException("bad distance symbol");
                int d = DBASE[ds] + bits(DEXT[ds]);
                if (d > outLen) throw new ZInflateException("distance too far back");
                for (int i = 0; i < len; i++) put(out[outLen - d]);
            }
        }
    }
}
