package vxp;

/** Growable list of ints (CLDC 1.1 has no generic List<Integer>). */
public final class IntList {
    private int[] a = new int[8];
    private int n;

    public void add(int v) {
        if (n == a.length) { int[] b = new int[n * 2]; System.arraycopy(a, 0, b, 0, n); a = b; }
        a[n++] = v;
    }
    public int size() { return n; }
    public int get(int i) { return a[i]; }
    public void set(int i, int v) { a[i] = v; }
    public int[] toArray() { int[] r = new int[n]; System.arraycopy(a, 0, r, 0, n); return r; }

    public String toString() {
        StringBuffer sb = new StringBuffer("[");
        for (int i = 0; i < n; i++) { if (i > 0) sb.append(", "); sb.append(a[i]); }
        return sb.append(']').toString();
    }
}
