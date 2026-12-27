package vxp;

import java.util.Vector;

/**
 * Host lifecycle, ported from MRE runtime (CLDC 1.1 port):
 *   callGuest  -> 'callGuest' (~ line 1000-1060)
 *   bootRaw    -> (crt bootstrap, bootstrapSemihostingExitAsReturn, begin, legacy fallback)
 *   begin/pumpOnce/deliverCreatePaint/dispatchOne -> 
 *   present/present565 -> (pumpFor on every frame)
 * Unsupported: smCallback (vm_reg_sm_callback). Keyboard and timer dispatch are implemented.
 */
public final class HostLoop {
    public static final int CODE_BASE = 0x10000000;
    public static final int STATIC_BASE = 0x30000100;
    public static final int STACK_TOP = 0x040FFF00;
    public static final int HALT = 0x0100FFFC;
    public static final int MSG_PAINT = 1;   // num_212
    public static final int MSG_CREATE = 4;  // num_213

    /** Boot result. CLDC 1.1 has no enum type, so these are plain constants. */
    public static final class Boot {
        public final String name;
        private Boot(String name) { this.name = name; }
        public String toString() { return name; }
        public static final Boot BOOTSTRAP_BOOTED = new Boot("BOOTSTRAP_BOOTED");
        public static final Boot BOOTSTRAP_NO_CALLBACK = new Boot("BOOTSTRAP_NO_CALLBACK");
        public static final Boot LEGACY_STARTED = new Boot("LEGACY_STARTED");
    }

    /** Test hook (not in MRE runtime): code that runs before each dispatch. CLDC 1.1 has no Runnable. */
    public interface Hook { void run(); }

    public static final class Event {
        public final int message, param, timerId, callback;   // timer events: message = -1
        Event(int m, int p) { message = m; param = p; timerId = 0; callback = 0; }
        Event(int timerId, int callback, boolean timer) { this.message = -1; this.param = 0; this.timerId = timerId; this.callback = callback; }
    }

    public final RawMem mem;
    public final Cpu cpu;
    public final MreApi api;
    public final GuestHeap heap;
    public final GuestFs fs;
    public final Vector trace = new Vector();
    public final Vector dispatches = new Vector();
    /* ---- lifecycle trace (counted at the real delivery, entry and return points) ---- */
    public final Vector lifecycleLog = new Vector();
    private int lcSeq = 0;
    public int nCreateDelivered, nCreateStarted, nCreateReturned;
    public int nPaintDelivered, nPaintStarted, nPaintReturned;
    public int nQueueEmpty;
    /** keyboard input queue: polled before the system event queue */
    private final Vector inputs = new Vector();
    public void postKey(int eventType, int keyCode) { inputs.addElement(new int[] { eventType, keyCode }); }
    /** Pen event types passed to the guest pen callback (MRE VM_PEN_EVENT_*: TAP, RELEASE, MOVE). */
    public static final int PEN_TAP = 1, PEN_RELEASE = 2, PEN_MOVE = 3;

    /** Queues a pen event; entries have length 4 so they are told apart from key entries (length 2). */
    public void postPen(int eventType, int x, int y) { inputs.addElement(new int[] { 0, eventType, x, y }); }
    private boolean lastQueueEmpty;
    public String currentSource = "direct";
    private void lc(String what) { if (TRACE) addCapped(lifecycleLog, new StringBuffer().append(pad4(++lcSeq)).append(' ').append(what).toString()); }

    /** Trace switch. Tests read the trace; the phone build sets it to false, so no strings are built per API call. */
    public static boolean TRACE = true;
    /** Logs keep only the newest entries. Unbounded logs grew by one string per guest call and exhausted the heap. */
    static final int LOG_CAP = 1024;
    /** Diagnostics only (host tests): print the last trace lines when a guest fault happens. */
    public static boolean DUMP_ON_FAULT = false;
    /** The last guest calls and events before the most recent fault, shown in the error message. */
    public static String lastFaultTail = "";

    /** The last n trace entries as one line each, joined with "; ". */
    String tailText(int n) {
        StringBuffer sb = new StringBuffer();
        int from = Math.max(0, trace.size() - n);
        for (int i = from; i < trace.size(); i++) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(String.valueOf(trace.elementAt(i)));
        }
        return sb.toString();
    }

    void dumpTail(int n) {
        int from = Math.max(0, trace.size() - n);
        for (int i = from; i < trace.size(); i++) System.err.println(new StringBuffer("TRACE ").append(String.valueOf(trace.elementAt(i))).toString());
    }

    /** Adds to a log, dropping the oldest entries in batches so the cost per add stays small. */
    static void addCapped(Vector v, Object o) {
        v.addElement(o);
        if (v.size() > LOG_CAP + 256) {
            for (int i = 0; i < 256; i++) v.removeElementAt(0);
        }
    }
    public final Vector warnings = new Vector();
    private final Vector events = new Vector();
    private final int resolver;

    public boolean exitRequested;       // RuntimeState.exitRequested
    public String exitReason = "";
    private boolean halted;             // cpu.halted
    private boolean bootstrapExitAsReturn; // bootstrapSemihostingExitAsReturn
    private boolean createDelivered;    // EventLoop.createDelivered
    public int eventsDispatched;
    /** MRE runtime callGuest default; a larger value enables the adaptive extension below. */
    public int maxInsPerCallback = 20000000;
    /** Test hook (not in MRE runtime): runs before each dispatch, used to delete timers between events. */
    public Hook beforeDispatch;
    public long instructionBudgetHits;

    public HostLoop(RawMem mem, GuestHeap heap, GuestFs fs, int screenW, int screenH, StrSet known, int resolverSlot) {
        this(mem, heap, fs, screenW, screenH, known, resolverSlot, Gfx.ARENA_SIZE);
    }

    public HostLoop(RawMem mem, GuestHeap heap, GuestFs fs, int screenW, int screenH, StrSet known, int resolverSlot, int arenaBytes) {
        this.mem = mem;
        this.heap = heap;
        this.fs = fs;
        this.cpu = new Cpu(mem);
        this.api = new MreApi(mem, heap, fs, screenW, screenH, known, arenaBytes);
        this.resolver = api.resolverAddress();
        mem.w32(STATIC_BASE + resolverSlot, resolver);
    }

    public int entryCallback() { return api.sysCallback; }   // smCallback not ported
    public boolean hasEntryCallback() { return api.sysCallback != 0; }
    public int timerCount() { return api.timers.size(); }

    /** enqueueDueTimers: due enabled timers push a timer event; nextFire advances past now. */
    public void enqueueDueTimers() {
        if (api.timers.isEmpty()) return;
        long now = api.nowMs();
        MreApi.Timer[] all = api.timers.values();
        for (int i = 0; i < all.length; i++) {
            MreApi.Timer t = all[i];
            if (!t.enabled || now < t.nextFireMs) continue;
            do { t.nextFireMs += t.intervalMs; } while (t.nextFireMs <= now);
            events.addElement(new Event(t.id, t.callback, true));
        }
    }

    /** MRE runtime callGuest: runs guest code at addr until it returns to HALT; restores pc/lr/thumb/halted on return. */
    /** Static base of an ELF image (RWPI); -1 for RAW images. Callbacks from the host run with it in r9. */
    private int elfStaticBase = -1;

    public int callGuest(int addr, int[] args) {
        if (addr == 0) throw new IllegalStateException("Guest function address is null");
        int savedPc = cpu.r[15], savedLr = cpu.r[14];
        boolean savedThumb = cpu.thumb, savedHalted = halted;
        // A host-initiated callback (no guest frame above it) of an ELF game starts like the boot does: r9 is the
        // static base and sp sits below the top of the stack, so the callee's frame lives inside the stack region.
        boolean topLevel = elfStaticBase != -1 && savedLr == HALT;
        int savedSp = cpu.r[13], savedR9 = cpu.r[9];
        if (topLevel) { cpu.r[13] = ELF_STACK_TOP - 8; cpu.r[9] = elfStaticBase; }
        for (int i = 0; i < 4; i++) cpu.r[i] = i < args.length ? args[i] : 0;
        cpu.r[14] = HALT;
        cpu.thumb = (addr & 1) != 0;
        cpu.r[15] = addr & ~1;
        halted = false;
        if (TRACE) addCapped(trace, new StringBuffer().append("callGuest addr=").append(hex8(addr & ~1))
                .append(" args=").append(intsText(args)).append(" entry r0=").append(hex8(cpu.r[0]))
                .append(" r1=").append(hex8(cpu.r[1])).toString());
        long startSteps = cpu.steps;
        // Budget logic of callGuest (pretty-printed source, line ~741): an adaptive budget grows by `budget` steps up to
        // 4x, with an 8 s wall-clock watchdog after the first extension. Budgets below the adaptive threshold
        // stop at once, as before.
        final long budget = maxInsPerCallback;
        final boolean adaptive = budget >= 20000000L;
        final long hard = adaptive ? Math.min(80000000L, budget * 4L) : budget;
        long soft = budget;
        long watchdogAt = 0;
        while (!halted && !exitRequested && ((cpu.r[15] & ~1) != HALT)) {
            if (cpu.steps - startSteps >= soft) {
                if (!adaptive || soft >= hard) {
                    instructionBudgetHits++;
                    exitRequested = true;
                    exitReason = "callback instruction budget";
                    break;
                }
                long now = System.currentTimeMillis();
                if (watchdogAt == 0) {
                    watchdogAt = now + 8000L;
                } else if (now >= watchdogAt) {
                    instructionBudgetHits++;
                    exitRequested = true;
                    exitReason = "callback wall watchdog 8000ms after soft limit";
                    break;
                }
                soft = Math.min(hard, soft + budget);
                continue;
            }
            int pc = cpu.thumb ? (cpu.r[15] & ~1) : (cpu.r[15] & ~3);
            if (api.inTable(pc)) {
                String name = api.nameAt(pc);
                if (name == null) throw new IllegalStateException(Str.of("call to unassigned API address 0x", Str.hex(pc)));
                int lr = cpu.r[14];
                api.call(name, cpu);
                if (api.callsSinceFlush == 20000) {
                    warnings.addElement(Str.of("busy: 20000 API calls without a screen flush; last call ", api.lastCallName,
                            " from 0x", Str.hex(api.lastCallLr)));
                }
                while (!api.wpsDeferred.isEmpty()) {
                    int[] c = (int[]) api.wpsDeferred.elementAt(0);
                    api.wpsDeferred.removeElementAt(0);
                    callGuest(c[0], new int[] {c[1], c[2], c[3]});
                }
                if (api.exitRequested) {          // vm_exit_app (MRE runtime requestExit)
                    exitRequested = true;
                    exitReason = Str.of("vm_exit_app code=", Str.i(api.exitCode));
                }            // throws UnsupportedApi for known-but-unported names
                if (TRACE) addCapped(trace, new StringBuffer().append("api ").append(name).append(" -> r0=").append(Str.hex(cpu.r[0])).toString());
                ret(lr);
                continue;
            }
            try {
                cpu.step();
            } catch (IllegalStateException f) {
                // Add the guest PC to memory faults, so a fault can be mapped to a function in the game binary.
                String m = f.getMessage();
                if (DUMP_ON_FAULT) dumpTail(40);
                lastFaultTail = tailText(12);
                if (m != null && m.startsWith("fault:") && m.indexOf(" (next pc=") < 0) {
                    throw new IllegalStateException(new StringBuffer(m).append(" (next pc=").append(hex8(cpu.r[15] & ~1)).append(")").toString());
                }
                throw f;
            }
            if (cpu.semihost.exited) {
                cpu.semihost.exited = false;
                if (bootstrapExitAsReturn) {
                    halted = true;              // semihosting 24/32: halted=true, r0=0
                    cpu.r[0] = 0;
                    if (TRACE) addCapped(trace, new StringBuffer().append("semihost EXIT as halt-return at pc=").append(hex8(pc)).toString());
                } else {
                    exitRequested = true;       // : onExit / exitRequested=true
                    exitReason = Str.of("semihost exit ", Str.i(cpu.semihost.exitCode));
                    cpu.r[0] = 0;
                }
            }
        }
        int result = cpu.r[0];
        if (!exitRequested) {
            cpu.r[15] = savedPc;
            cpu.r[14] = savedLr;
            cpu.thumb = savedThumb;
            halted = savedHalted;
            if (topLevel) { cpu.r[13] = savedSp; cpu.r[9] = savedR9; }
        }
        if (TRACE) addCapped(trace, new StringBuffer().append("callGuest return r0=").append(hex8(result)).append(" restored=").append(!exitRequested ? "true" : "false").toString());
        return result;
    }

    private void ret(int lr) {
        if ((lr & 1) != 0) { cpu.thumb = true; cpu.r[15] = lr & ~1; }
        else { cpu.thumb = false; cpu.r[15] = lr & ~3; }
    }

    private void prepareStack(boolean crt) {
        mem.w32(STACK_TOP - 8, 0);
        mem.w32(STACK_TOP - 4, HALT);
        mem.w32(STATIC_BASE - 128, STACK_TOP - 8);
        mem.w32(STATIC_BASE - 124, resolver);
        if (crt) {
            mem.w32(STATIC_BASE - 120, 0x02000000);
            mem.w32(STATIC_BASE - 116, 0x03000000);
            mem.w32(STATIC_BASE - 112, 0x00100000);
        }
        cpu.r[9] = STATIC_BASE;
        cpu.r[13] = STACK_TOP;
        cpu.r[14] = HALT;
        cpu.thumb = false;
        cpu.r[15] = CODE_BASE;
    }

    /**
     * MRE runtime bootRaw, crt path: run the crt entry at CODE_BASE with bootstrapExitAsReturn.
     * Boot succeeds when not exitRequested and an entry callback exists.
     * Without it MRE runtime retries a legacy launch; this returns BOOTSTRAP_NO_CALLBACK and the caller decides.
     */
    public Boot bootCrt() {
        prepareStack(true);
        bootstrapExitAsReturn = true;
        try {
            callGuest(CODE_BASE, new int[0]);
        } finally {
            bootstrapExitAsReturn = false;
        }
        boolean ok = !exitRequested && hasEntryCallback();
        if (!ok && !(!exitRequested && timerCount() > 0)) return Boot.BOOTSTRAP_NO_CALLBACK;
        return Boot.BOOTSTRAP_BOOTED;
    }

    /** MRE runtime ELF stack top — differs from the RAW STACK_TOP on purpose. */
    static final int ELF_STACK_TOP = 0x04100000;

    /**
     * MRE runtime bootElf after load and link. gccStyle = MRE runtime v: entry is called with
     * (resolver, initArray, initCount); otherwise entry runs with bootstrapExitAsReturn and the vm_main
     * address is run afterwards when no callback was registered (MRE runtime loop.start(vm_main)).
     */
    public Boot bootElf(int entry, int vmMain, int staticBase, boolean gccStyle, int initArray, int initCount, boolean hasImports) {
        int sp = ELF_STACK_TOP;
        cpu.r[13] = sp;
        cpu.r[14] = HALT;
        if (staticBase != -1) {                                    // $t and bootElf static-base words
            elfStaticBase = staticBase;
            cpu.r[9] = staticBase;
            int a = sp - 8;
            mem.w32(a, 0);
            mem.w32(a + 4, HALT);
            mem.w32(staticBase - 128, a);
            mem.w32(staticBase - 124, resolver);
            mem.w32(staticBase - 120, 0x02000000);
            mem.w32(staticBase - 116, 0x03000000);
            mem.w32(staticBase - 112, 0x00100000);
        }
        if (gccStyle) {
            callGuest(entry, new int[] { resolver, initArray, initCount });
        } else {
            bootstrapExitAsReturn = true;
            try {
                callGuest(entry, hasImports ? new int[] { resolver } : new int[0]);
            } finally {
                bootstrapExitAsReturn = false;
            }
        }
        boolean booted = !exitRequested && (hasEntryCallback() || timerCount() > 0);
        if (!gccStyle && !booted && !exitRequested && vmMain != 0) {
            callGuest(vmMain, new int[0]);
        }
        if (exitRequested) return Boot.BOOTSTRAP_NO_CALLBACK;
        return hasEntryCallback() ? Boot.BOOTSTRAP_BOOTED : Boot.BOOTSTRAP_NO_CALLBACK;
    }

    /** MRE runtime bootRaw, after booted: loop.start(entry,false) is a no-op, then begin(). */
    public boolean begin() {
        if (exitRequested) return false;
        if (hasEntryCallback()) {
            if (!createDelivered) {
                events.addElement(new Event(MSG_CREATE, 0));
                events.addElement(new Event(MSG_PAINT, 0));
            }
            return true;
        }
        warnings.addElement("vm_main returned without vm_reg_sysevt_callback(); no CREATE/PAINT callback can be delivered");
        return timerCount() != 0;   // begin(): returns false only when there are no timers either
    }

    /** Legacy start: callGuest(vmMain) with normal semihost exit semantics. */
    public void legacyStart(int vmMainAddr) {
        prepareStack(false);
        callGuest(vmMainAddr, new int[0]);
    }

    /** deliverCreatePaint (8742): once, CREATE then PAINT via dispatchOne. */
    private void deliverCreatePaint() {
        if (createDelivered || !hasEntryCallback()) return;
        createDelivered = true;
        currentSource = "direct";
        dispatchOne(new Event(MSG_CREATE, 0));
        dispatchOne(new Event(MSG_PAINT, 0));
    }

    /** pumpOnce (8779): direct CREATE/PAINT first, then up to max queued events. Returns queued events dispatched. */
    public int pumpOnce(int max) {
        if (exitRequested || halted) return 0;
        enqueueDueTimers();
        deliverCreatePaint();
        int n = 0;
        while (n < max && !exitRequested && !halted) {
            if (!inputs.isEmpty()) {
                int[] k = (int[]) inputs.elementAt(0);
                inputs.removeElementAt(0);
                if (k.length == 4) dispatchPen(k[1], k[2], k[3]); else dispatchKey(k[0], k[1]);
                n++;
                continue;
            }
            if (events.isEmpty()) { if (!lastQueueEmpty) { nQueueEmpty++; lc("queue empty"); } lastQueueEmpty = true; break; }
            Event e = (Event) events.elementAt(0);
            events.removeElementAt(0);
            lastQueueEmpty = false;
            currentSource = "queue";
            dispatchOne(e);
            n++;
        }
        return n;
    }

    /** pumpFor without timers: loop until pumpOnce returns 0. present() calls this per frame (9122). */
    public int pumpUntilIdle() {
        int total = 0;
        while (!exitRequested && !halted) {
            int n = pumpOnce(4);
            if (n == 0) break;
            total += n;
        }
        return total;
    }

    /** dispatchOne, kind "keyboard" (8697): callGuest(keyboardCallback, [eventType, keyCode]). */
    private void dispatchKey(int eventType, int keyCode) {
        if (exitRequested || halted) return;
        if (api.keyboardCallback == 0) return;
        if (TRACE) addCapped(dispatches, Str.of("key ev=", Str.i(eventType), " code=", Str.i(keyCode)));
        callGuest(api.keyboardCallback, new int[] { eventType, keyCode });
        eventsDispatched++;
    }

    /** dispatchOne, kind "pen" (6505): callGuest(penCallback, [eventType, x, y]). No callback means the event is dropped. */
    private void dispatchPen(int eventType, int x, int y) {
        if (exitRequested || halted) return;
        if (api.penCallback == 0) return;
        if (TRACE) addCapped(dispatches, Str.of("pen ev=", Str.i(eventType), " x=", Str.i(x), " y=", Str.i(y)));
        callGuest(api.penCallback, new int[] { eventType, x, y });
        eventsDispatched++;
    }

    /** dispatchOne, kind "system" (8654..8685). */
    private void dispatchOne(Event e) {
        if (exitRequested || halted) return;
        if (beforeDispatch != null) beforeDispatch.run();
        if (e.message == -1) {
            if (TRACE) addCapped(dispatches, Str.of("timer id=", Str.i(e.timerId), " cb=", Str.hex(e.callback)));
            callGuest(e.callback, new int[] { e.timerId });
            eventsDispatched++;
            return;
        }
        int cb = entryCallback();
        if (cb == 0) return;
        if (TRACE) addCapped(dispatches, new StringBuffer().append("msg=").append(e.message).append(" param=").append(e.param).append(" cb=").append(Str.hex(cb)).toString());
        boolean isCreate = e.message == MSG_CREATE, isPaint = e.message == MSG_PAINT;
        if (isCreate) { nCreateDelivered++; lc(Str.of("CREATE delivered source=", currentSource)); nCreateStarted++; lc(Str.of("CREATE started cb=", Str.hex(cb))); }
        if (isPaint) { nPaintDelivered++; lc(Str.of("PAINT delivered source=", currentSource)); nPaintStarted++; lc(Str.of("PAINT started cb=", Str.hex(cb))); }
        callGuest(cb, new int[] { e.message, e.param });
        if (isCreate) { nCreateReturned++; lc("CREATE returned"); }
        if (isPaint) { nPaintReturned++; lc("PAINT returned"); }
        eventsDispatched++;
    }

    /** Snapshot of the queued events (copy; changing it does not change the queue). */
    public Vector queued() {
        Vector copy = new Vector();
        for (int i = 0; i < events.size(); i++) copy.addElement(events.elementAt(i));
        return copy;
    }
    public boolean halted() { return halted; }

    /* ---- formatting helpers (no printf-style formatting on CLDC) ---- */
    static String hex8(int v) {
        String h = Str.hex(v);
        StringBuffer sb = new StringBuffer();
        for (int i = h.length(); i < 8; i++) sb.append('0');
        return sb.append(h).toString();
    }
    static String pad4(int v) {
        String s = Str.i(v);
        StringBuffer sb = new StringBuffer();
        for (int i = s.length(); i < 4; i++) sb.append('0');
        return sb.append(s).toString();
    }
    /** Same text as the Arrays list form for int arrays: "[1, 2]". */
    static String intsText(int[] a) {
        if (a == null) return "null";
        StringBuffer sb = new StringBuffer("[");
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(Str.i(a[i]));
        }
        return sb.append(']').toString();
    }
}
