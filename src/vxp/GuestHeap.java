package vxp;

import java.util.Vector;

/**
 * Port of the KaiMRE heap (engine.js class v_126, lines 4038-4170): first-fit blocks sorted
 * by start, split when the remainder is at least 8 bytes, coalescing with free neighbours,
 * alignment 8 by default. Created by the runtime with base 0x02000000 and heapSize
 * 16 MiB (constructor defaults, lines 5014-5016; construction at line 5058).
 *
 * The heap does not map memory itself; the caller maps [base, base+capacity) in RawMem.
 */
public final class GuestHeap {
    public static final int DEFAULT_BASE = 0x02000000;
    public static final int DEFAULT_CAPACITY = 16 * 1024 * 1024;
    public static final int DEFAULT_ALIGNMENT = 8;

    static final class Block {
        int start;
        int size;
        boolean free;
        Block(int start, int size, boolean free) { this.start = start; this.size = size; this.free = free; }
    }

    private final RawMem mem;
    private final int base;
    private final int capacity;
    private final int alignment;
    private final Vector blocks = new Vector();

    public long allocatedBytes, peakAllocatedBytes;
    public long allocationCalls, freeCalls, reallocCalls, failedAllocations;
    public int lastFailedRequest;
    public String lastFailureReason = "";

    public GuestHeap(RawMem mem) { this(mem, DEFAULT_BASE, DEFAULT_CAPACITY, DEFAULT_ALIGNMENT); }

    public GuestHeap(RawMem mem, int base, int capacity, int alignment) {
        this.mem = mem;
        this.base = base;
        this.capacity = capacity;
        this.alignment = alignment;
        blocks.addElement(new Block(base, capacity, true));
    }

    public int base() { return base; }
    public int capacity() { return capacity; }

    /** Binary search like engine.js search(): index if found, else ~insertionPoint. */
    int search(int addr) {
        int lo = 0, hi = blocks.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int st = at(mid).start;
            if (st == addr) return mid;
            if (st < addr) lo = mid + 1; else hi = mid;
        }
        return ~lo;
    }

    Block at(int i) { return (Block) blocks.elementAt(i); }

    int indexOf(int addr) {
        int s = search(addr);
        return s < 0 ? -1 : s;
    }

    void insert(Block b) {
        int s = search(b.start);
        blocks.insertElementAt(b, s < 0 ? ~s : s);
    }

    int alignedSize(int n) {
        if (n <= 0 || n > capacity) return 0;
        int v = (n + alignment - 1) & -alignment;
        return (v <= 0 || v > capacity) ? 0 : v;
    }

    int fail(int request, String reason) {
        failedAllocations++;
        lastFailedRequest = request;
        lastFailureReason = reason;
        return 0;
    }

    public int malloc(int n) {
        allocationCalls++;
        if (n == 0) return 0;
        int size = alignedSize(n);
        if (size == 0) return fail(n, "invalid-size");
        for (int bi = 0; bi < blocks.size(); bi++) {
            Block b = at(bi);
            if (!b.free || b.size < size) continue;
            int rem = b.size - size;
            b.free = false;
            if (rem >= 8) {
                b.size = size;
                insert(new Block(b.start + size, rem, true));
            }
            allocatedBytes += b.size;
            if (allocatedBytes > peakAllocatedBytes) peakAllocatedBytes = allocatedBytes;
            return b.start;
        }
        return fail(n, "no-fit");
    }

    /** Usable size of a live block, 0 for unknown or free addresses. */
    public int usableSize(int addr) {
        int i = indexOf(addr);
        if (i < 0) return 0;
        Block b = at(i);
        return b.free ? 0 : b.size;
    }

    public int calloc(int n) {
        int p = malloc(n);
        if (p != 0) {
            int u = usableSize(p);
            for (int i = 0; i < u; i++) mem.w8(p + i, 0);
        }
        return p;
    }

    public boolean free(int addr) {
        freeCalls++;
        if (addr == 0) return true;
        int i = indexOf(addr);
        if (i < 0) return false;
        Block b = at(i);
        if (b.free) return false;
        b.free = true;
        allocatedBytes -= b.size;
        coalesce(i);
        return true;
    }

    void coalesce(int i) {
        if (i - 1 >= 0) {
            Block prev = at(i - 1);
            Block cur = at(i);
            if (prev.free && prev.start + prev.size == cur.start) {
                prev.size += cur.size;
                blocks.removeElementAt(i);
                i--;
            }
        }
        Block cur = at(i);
        if (i + 1 < blocks.size()) {
            Block next = at(i + 1);
            if (next.free && cur.start + cur.size == next.start) {
                cur.size += next.size;
                blocks.removeElementAt(i + 1);
            }
        }
    }

    public int realloc(int addr, int n) {
        reallocCalls++;
        if (addr == 0) return malloc(n);
        if (n <= 0) { free(addr); return 0; }
        int size = alignedSize(n);
        if (size == 0) return fail(n, "invalid-size");
        int i = indexOf(addr);
        if (i < 0) return 0;
        Block b = at(i);
        if (b.free) return 0;
        int old = b.size;
        if (size <= old) {
            int rem = old - size;
            if (rem >= 8) {
                b.size = size;
                int restStart = b.start + size;
                insert(new Block(restStart, rem, true));
                allocatedBytes -= rem;
                coalesce(indexOf(restStart));
            }
            return addr;
        }
        if (i + 1 < blocks.size()) {
            Block next = at(i + 1);
            if (next.free && b.start + b.size == next.start && b.size + next.size >= size) {
                int grow = size - b.size;
                blocks.removeElementAt(i + 1);
                int rest = next.size - grow;
                b.size = size;
                if (rest >= 8) insert(new Block(b.start + size, rest, true));
                else b.size += rest;
                allocatedBytes += b.size - old;
                if (allocatedBytes > peakAllocatedBytes) peakAllocatedBytes = allocatedBytes;
                return addr;
            }
        }
        int nb = malloc(n);
        if (nb == 0) return 0;
        int copy = Math.min(old, usableSize(nb));
        for (int k = 0; k < copy; k++) mem.w8(nb + k, mem.r8(addr + k));
        free(addr);
        return nb;
    }

    public long freeBytes() {
        long f = 0;
        for (int i = 0; i < blocks.size(); i++) if (at(i).free) f += at(i).size;
        return f;
    }

    public int liveAllocations() {
        int n = 0;
        for (int i = 0; i < blocks.size(); i++) if (!at(i).free) n++;
        return n;
    }

    public int largestFreeBlock() {
        int m = 0;
        for (int i = 0; i < blocks.size(); i++) {
            Block b = at(i);
            if (b.free && b.size > m) m = b.size;
        }
        return m;
    }
}
