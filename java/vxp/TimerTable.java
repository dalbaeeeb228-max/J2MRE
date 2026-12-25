package vxp;

/** Timers keyed by id, in creation order (CLDC replacement for LinkedHashMap&lt;Integer,Timer&gt;). */
public final class TimerTable {
    private final IntMap map = new IntMap();
    public void put(int id, KaiMreApi.Timer t) { map.put(id, t); }
    public KaiMreApi.Timer get(int id) { return (KaiMreApi.Timer) map.get(id); }
    public boolean containsKey(int id) { return map.containsKey(id); }
    public KaiMreApi.Timer remove(int id) { return (KaiMreApi.Timer) map.remove(id); }
    public int size() { return map.size(); }
    public boolean isEmpty() { return map.size() == 0; }
    /** Snapshot of the timers in creation order. */
    public KaiMreApi.Timer[] values() {
        KaiMreApi.Timer[] out = new KaiMreApi.Timer[map.size()];
        for (int i = 0; i < out.length; i++) out[i] = (KaiMreApi.Timer) map.valueAt(i);
        return out;
    }
}
