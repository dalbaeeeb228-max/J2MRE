package vxp;

import java.util.Hashtable;

/** Set of strings (CLDC replacement for a generic Set of String). */
public final class StrSet {
    private final Hashtable map = new Hashtable();
    public StrSet() { }
    public StrSet(String[] items) { for (int i = 0; i < items.length; i++) add(items[i]); }
    public void add(String s) { map.put(s, Boolean.TRUE); }
    public boolean contains(String s) { return s != null && map.containsKey(s); }
    public int size() { return map.size(); }
}
