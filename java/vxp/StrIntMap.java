package vxp;

import java.util.Hashtable;
import java.util.Vector;

/** String -> int map that keeps insertion order (CLDC replacement for LinkedHashMap&lt;String,Integer&gt;). */
public final class StrIntMap {
    private final Hashtable map = new Hashtable();
    private final Vector order = new Vector();

    public void put(String k, int v) {
        int[] box = (int[]) map.get(k);
        if (box == null) { order.addElement(k); map.put(k, new int[] { v }); }
        else box[0] = v;
    }
    public boolean containsKey(String k) { return map.containsKey(k); }
    /** 0 when the key is absent; use containsKey to tell the difference. */
    public int get(String k) { int[] b = (int[]) map.get(k); return b == null ? 0 : b[0]; }
    public int size() { return order.size(); }
    public String keyAt(int i) { return (String) order.elementAt(i); }
    public int valueAt(int i) { return get(keyAt(i)); }

    public String toString() {
        StringBuffer sb = new StringBuffer("{");
        for (int i = 0; i < order.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(keyAt(i)).append('=').append(valueAt(i));
        }
        return sb.append('}').toString();
    }
}
