package vxp;

/** Timers keyed by id, in creation order (CLDC replacement for LinkedHashMap&lt;Integer,Timer&gt;). */
public final class TimerTable {
    private final IntMap map = new IntMap();
    public void put(int id, MreApi.Timer t) { map.put(id, t); }
    public MreApi.Timer get(int id) { return (MreApi.Timer) map.get(id); }
    public boolean containsKey(int id) { return map.containsKey(id); }
    public MreApi.Timer remove(int id) { return (MreApi.Timer) map.remove(id); }
    public int size() { return map.size(); }
    public boolean isEmpty() { return map.size() == 0; }
    /** Snapshot of the timers in creation order. */
    public MreApi.Timer[] values() {
        MreApi.Timer[] out = new MreApi.Timer[map.size()];
        for (int i = 0; i < out.length; i++) out[i] = (MreApi.Timer) map.valueAt(i);
        return out;
    }
}
