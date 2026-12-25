package vxp;

/** Integer helpers missing from CLDC 1.1 (rotateRight, bitCount). */
public final class Bits {
    private Bits() { }
    public static int rotateRight(int v, int dist) {
        int d = dist & 31;
        return d == 0 ? v : (v >>> d) | (v << (32 - d));
    }
    public static int bitCount(int v) {
        int n = 0;
        while (v != 0) { v &= v - 1; n++; }
        return n;
    }
}
