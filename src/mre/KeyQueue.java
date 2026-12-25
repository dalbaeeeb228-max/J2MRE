package mre;

/**
 * Bounded FIFO of key events. The UI thread pushes, the game thread pops, both under one lock held by the
 * caller. A full queue drops the oldest event, so the queue never grows.
 */
public final class KeyQueue {
    public static final int CAPACITY = 32;
    private final int[] press = new int[CAPACITY];
    private final int[] code = new int[CAPACITY];
    private int head, count;
    private int dropped;

    public void push(boolean isPress, int keyCode) {
        if (count == CAPACITY) {
            head = (head + 1) % CAPACITY;
            count--;
            dropped++;
        }
        int tail = (head + count) % CAPACITY;
        press[tail] = isPress ? 1 : 0;
        code[tail] = keyCode;
        count++;
    }

    public boolean isEmpty() { return count == 0; }

    public int size() { return count; }

    public int dropped() { return dropped; }

    /** Removes the oldest event into out[0] (1 = press) and out[1] (code). Returns false when empty. */
    public boolean pop(int[] out) {
        if (count == 0) return false;
        out[0] = press[head];
        out[1] = code[head];
        head = (head + 1) % CAPACITY;
        count--;
        return true;
    }

    public void clear() { head = 0; count = 0; }
}
