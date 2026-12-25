package vxp;

/** Insertion-ordered map from int keys to objects (CLDC 1.1 has no generic maps; no boxing). */
public final class IntMap {
    private int[] keys = new int[8];
    private Object[] vals = new Object[8];
    private int n;

    private int find(int k) {
        for (int i = 0; i < n; i++) if (keys[i] == k) return i;
        return -1;
    }

    public void put(int k, Object v) {
        int i = find(k);
        if (i >= 0) { vals[i] = v; return; }
        if (n == keys.length) {
            int[] nk = new int[n * 2]; Object[] nv = new Object[n * 2];
            System.arraycopy(keys, 0, nk, 0, n); System.arraycopy(vals, 0, nv, 0, n);
            keys = nk; vals = nv;
        }
        keys[n] = k; vals[n] = v; n++;
    }

    public Object get(int k) { int i = find(k); return i < 0 ? null : vals[i]; }
    public boolean containsKey(int k) { return find(k) >= 0; }

    public Object remove(int k) {
        int i = find(k);
        if (i < 0) return null;
        Object old = vals[i];
        for (int j = i; j < n - 1; j++) { keys[j] = keys[j + 1]; vals[j] = vals[j + 1]; }
        n--; vals[n] = null;
        return old;
    }

    public int size() { return n; }
    public boolean isEmpty() { return n == 0; }
    public int keyAt(int i) { return keys[i]; }
    public Object valueAt(int i) { return vals[i]; }
    /** First key in insertion order; caller checks isEmpty() first. */
    public int firstKey() { return keys[0]; }
}
