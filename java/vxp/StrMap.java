package vxp;

import java.util.Hashtable;
import java.util.Vector;

/** String -> String map that keeps insertion order (CLDC replacement for LinkedHashMap&lt;String,String&gt;). */
public final class StrMap {
    private final Hashtable map = new Hashtable();
    private final Vector order = new Vector();

    public void put(String k, String v) {
        if (!map.containsKey(k)) order.addElement(k);
        map.put(k, v);
    }
    public String get(String k) { return (String) map.get(k); }
    public boolean containsKey(String k) { return map.containsKey(k); }
    public int size() { return order.size(); }
    public String keyAt(int i) { return (String) order.elementAt(i); }
    public String valueAt(int i) { return get(keyAt(i)); }
}
