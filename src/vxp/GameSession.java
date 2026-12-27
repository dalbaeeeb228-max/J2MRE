package vxp;

/**
 * One running VXP game: the whole core (memory, heap, file system, CPU, API table, event loop) behind
 * a small interface that the MIDlet canvas uses. No UI code here, so the same object runs on the PC tests.
 * Key values follow MRE runtime: keyboard event 2 = press, 1 = release; codes are the MIDP game actions
 * (UP -1, DOWN -2, LEFT -3, RIGHT -4, FIRE -5) and the soft keys (-6, -7) as the phone reports them.
 */
public final class GameSession {
    public static final int EVENT_PRESS = 2;
    public static final int EVENT_RELEASE = 1;

    /** Memory profile. Sizes are bytes; each must be large enough for the game (see docs/STAGE11_MEMORY.md). */
    public static final class Config {
        public final int heapBytes, arenaBytes, stackBytes;
        /** Optional guest file-system snapshot (GuestFsStore) restored before the game starts. */
        public byte[] fsImage;
        public Config(int heapBytes, int arenaBytes, int stackBytes) {
            this.heapBytes = heapBytes; this.arenaBytes = arenaBytes; this.stackBytes = stackBytes;
        }
        /** Stage 9 sizes (heap 16 MiB, arena 8 MiB, stack 1 MiB): about 26.6 MB of guest memory in total. */
        public static Config full() { return new Config(16 * 1024 * 1024, 8 * 1024 * 1024, 1024 * 1024); }
        /**
         * Default for devices: heap 256 KiB, arena 2 MiB, stack 128 KiB. Measured on a sample game file: the arena peak is
         * 1.2 MiB, the heap peak is 7 KiB, and the frames match the full profile. About 4 MB in total.
         */
        public static Config standard() { return new Config(256 * 1024, 2 * 1024 * 1024, 128 * 1024); }
        /**
         * Default for 2–4 MB keypad and smartphones (stage 10.6): heap 128 KiB, arena 1.5 MiB, stack 128 KiB.
         * Measured on a sample game file: arena peak 1.2 MiB, heap peak 7 KiB. With the 300 KiB host frame, about 2.2 MB.
         */
        public static Config phone() { return new Config(2048 * 1024, 2048 * 1024, 128 * 1024); }
    }

    /** Top of the guest stack, MRE runtime value (HostLoop.STACK_TOP); the stack region ends just above it. */
    static final int STACK_REGION_END = 0x04100000;

    private final String name;
    private RawMem mem;
    private HostLoop host;
    private int width, height;
    private final Config config;
    private boolean closed;

    public GameSession(byte[] file, String name, long nowMs) {
        this(file, name, nowMs, Config.phone());
    }

    /**
     * Phone profile, but the heap grows to the memory the game declares (tag 15), up to 4 MB in total,
     * so a game that declares 3200 KB gets a 3200 KB heap instead of running out and failing in calloc.
     */
    public static Config configFor(byte[] file) {
        Config base = Config.phone();
        int kb = GameInfo.memoryKb(file);
        if (kb <= 0) return base;
        int heap = Math.max(base.heapBytes, Math.min(kb, 4096) * 1024);
        return new Config(heap, base.arenaBytes, base.stackBytes);
    }

    /**
     * Loads and boots a VXP image through the crt bootstrap, then starts the event loop (CREATE, PAINT).
     * @throws IllegalStateException with the reason when the image cannot be loaded, booted or does not fit in memory.
     */
    public GameSession(byte[] file, String name, long nowMs, Config cfg) {
        this.name = name;
        this.config = cfg;
        this.ownFile = file;
        this.ownName = name;
        try {
            if (ElfImage.isElf(file)) {
                bootElf(file, cfg, nowMs);
            } else {
                bootRaw(file, cfg, nowMs);
            }
        } catch (OutOfMemoryError e) {
            host = null;
            throw new IllegalStateException(Str.of("not enough memory for this game; needed about ", Str.i(config.heapBytes + config.arenaBytes + config.stackBytes), " bytes of heap, arena and stack"));
        }
    }

    public String name() { return name; }
    public int width() { return width; }
    public int height() { return height; }

    private void requireOpen() {
        if (closed || host == null) throw new IllegalStateException("game session is closed");
    }

    /** Advances the game clock to nowMs and runs every event that is due. Returns the number of events run. */
    public synchronized int pump(long nowMs) {
        requireOpen();
        host.api.setNowMs(nowMs);
        return host.pumpUntilIdle();
    }

    /** Queues a key event; it is delivered by the next pump(). */
    public synchronized void key(boolean press, int code) {
        requireOpen();
        host.postKey(press ? EVENT_PRESS : EVENT_RELEASE, code);
    }

    /** Pen event types (MRE VM_PEN_EVENT_TAP / RELEASE / MOVE). */
    public static final int PEN_TAP = HostLoop.PEN_TAP, PEN_RELEASE = HostLoop.PEN_RELEASE, PEN_MOVE = HostLoop.PEN_MOVE;

    /** Queues a pen (touch) event in guest coordinates; delivered by the next pump() to the pen callback. */
    public synchronized void pen(int eventType, int x, int y) {
        requireOpen();
        host.postPen(eventType, x, y);
    }

    /** The host framebuffer as RGB565 values, row-major, width*height entries. Read it between pumps. */
    public int[] framebuffer() { requireOpen(); return host.api.gfx.fb565; }

    /** Events waiting in the queue (must stay small: a growing queue would mean the clock outruns the game). */
    public int queuedEvents() { requireOpen(); return host.queued().size(); }

    /** Number of frames the game has flushed to the screen so far. */
    public int flushCount() { requireOpen(); return host.api.gfx.flushCount; }

    /** Diagnostics only: the host loop (trace, dispatch and lifecycle logs). */
    public HostLoop hostLoop() { return host; }

    public boolean running() { return !closed && host != null && !host.exitRequested; }
    public boolean closed() { return closed; }
    public boolean urlTagMissing() { return host != null && host.api.urlTagMissing; }
    public String exitReason() { return host == null ? "" : host.exitReason; }
    public int eventsDispatched() { return host == null ? 0 : host.eventsDispatched; }
    /** Connects the phone's audio backend. Without one, MIDI requests are only recorded. */
    public synchronized void setAudioSink(AudioSink sink) { requireOpen(); host.api.sink = sink; }
    /** Number of MIDI/audio requests the backend refused. */
    public int audioRefused() { requireOpen(); return host.api.audioRefused; }
    /** Audio and MIDI requests the game made (call log, same entries as before the backend existed). */
    public java.util.Vector audioLog() { requireOpen(); return host.api.audioLog; }

    /** Bytes of guest memory mapped by this session (regions: code, data, resources, API, heap, stack, arena). */
    public long mappedBytes() { return mem == null ? 0 : mem.mappedBytes(); }
    /** Graphics arena bytes handed out so far. */
    public int arenaUsed() { requireOpen(); return host.api.gfx.arenaUsed(); }
    /** Guest heap bytes allocated right now. */
    public long heapAllocated() { requireOpen(); return host.heap.allocatedBytes; }

    /**
     * Releases the session: no further events are run and the guest memory is dropped so that the
     * garbage collector can reclaim it. Safe to call more than once.
     */
    public synchronized void close() {
        closed = true;
        host = null;
    }

    /** RAW path (zlib / LZMA images): crt bootstrap, as before stage 11. */
    private void bootRaw(byte[] file, Config cfg, long nowMs) {
            RawImage img = RawImage.parse(file);
            VxpTags tags = VxpTags.parse(file);
            int[] screen = tags.screenSize();
            width = screen[0];
            height = screen[1];
            int[] meta = RawImage.codeMetadata(img.code);
            mem = new RawMem();
            img.mapInto(mem, true, meta[1]);
            mem.map(MreApi.API_BASE, 0x10000, false);
            mem.map(GuestHeap.DEFAULT_BASE, cfg.heapBytes, false);
            mem.map(STACK_REGION_END - cfg.stackBytes, cfg.stackBytes, false);
            GuestHeap heap = new GuestHeap(mem, GuestHeap.DEFAULT_BASE, cfg.heapBytes, GuestHeap.DEFAULT_ALIGNMENT);
            StrSet known = new StrSet(MreNames.ALL);
            java.util.Vector imps = MreOffsets.imports(img.code);
            int slot = MreOffsets.resolverSlotOffset(img.code, imps);
            host = new HostLoop(mem, heap, restoredFs(cfg, nowMs), width, height, known, slot, cfg.arenaBytes);
            host.api.setNowMs(nowMs);
            host.api.installResources(img.resources);
            host.api.executableName = name;
        host.api.packageBytes = file;
            HostLoop.Boot boot = host.bootCrt();
            if (boot != HostLoop.Boot.BOOTSTRAP_BOOTED) {
                throw new IllegalStateException(new StringBuffer().append("boot failed: ").append(boot.name).append(" (").append(host.exitReason).append(")").toString());
            }
            if (!host.begin()) throw new IllegalStateException(Str.of("begin failed: ", host.exitReason));
    }

    /** New guest file system, with the saved snapshot applied when one is given and valid (else empty). */
    private String fsRestoreNote = "";
    /** The game's own package: games read their .vxp file by name (vm_file_open). */
    private byte[] ownFile;
    private String ownName;

    private GuestFs restoredFs(Config cfg, long nowMs) {
        GuestFs fs = new GuestFs(nowMs / 1000L);
        fs.setPackageSource(new OwnPackage(ownName, ownFile));
        if (cfg.fsImage != null) {
            String why = GuestFsStore.load(fs, cfg.fsImage);
            fsRestoreNote = why == null ? "restored" : why;
            if (why != null) fs = new GuestFs(nowMs / 1000L);   // all-or-nothing: start empty on a bad image
            if (why != null) { fs = new GuestFs(nowMs / 1000L); fs.setPackageSource(new OwnPackage(ownName, ownFile)); }
        }
        return fs;
    }

    /** Snapshot of the guest files, for saving between launches. */
    public synchronized byte[] exportFs() throws java.io.IOException {
        requireOpen();
        return GuestFsStore.save(host.fs);
    }

    /** "restored", "" (no snapshot given), or the reason a given snapshot was rejected. */
    public String fsRestoreNote() { return fsRestoreNote; }

    /** ELF32 ARM path (stage 11): load, link, bootElf. Resource section .vm_res is not installed yet. */
    private void bootElf(byte[] file, Config cfg, long nowMs) {
        ElfImage img = ElfImage.parse(file);
        int w = 240, h = 320;
        try {
            int[] screen = VxpTags.parse(file).screenSize();
            w = screen[0];
            h = screen[1];
        } catch (RuntimeException e) {
            // keep 240x320 when the file has no size tag (MRE runtime default)
        }
        width = w;
        height = h;
        mem = new RawMem();
        ElfLoader.Loaded l = ElfLoader.load(img, mem);
        if (!mem.mapped(MreApi.API_BASE, 0x10000)) mem.map(MreApi.API_BASE, 0x10000, false);
        if (!mem.mapped(GuestHeap.DEFAULT_BASE, cfg.heapBytes)) mem.map(GuestHeap.DEFAULT_BASE, cfg.heapBytes, false);
        if (!mem.mapped(STACK_REGION_END - cfg.stackBytes, cfg.stackBytes)) mem.map(STACK_REGION_END - cfg.stackBytes, cfg.stackBytes, false);
        if (!mem.mapped(0x30000000, 0x10000)) mem.map(0x30000000, 0x10000, false);   // HostLoop writes its resolver word here
        GuestHeap heap = new GuestHeap(mem, GuestHeap.DEFAULT_BASE, cfg.heapBytes, GuestHeap.DEFAULT_ALIGNMENT);
        StrSet known = new StrSet(MreNames.ALL);
        host = new HostLoop(mem, heap, restoredFs(cfg, nowMs), width, height, known, 0, cfg.arenaBytes);
        host.api.setNowMs(nowMs);
        host.api.executableName = name;
        host.api.packageBytes = file;
        ElfImage.Sec vr = img.section(".vm_res");
        if (vr != null && vr.size > 0 && vr.offset >= 0 && vr.offset < file.length) {
            byte[] blob = new byte[file.length - vr.offset];
            System.arraycopy(file, vr.offset, blob, 0, blob.length);
            host.api.installElfResources(blob, vr.offset);
        }
        ElfLinker.Result lr = new ElfLinker.Result();
        ElfLinker.applyRelocations(img, l, mem, host.api, lr);
        int slots = ElfLinker.installImportResolvers(img, l, mem, host.api, host.api.resolverAddress(), lr);
        for (int i = 0; i < lr.relocErrors.size(); i++) host.warnings.addElement(lr.relocErrors.elementAt(i));
        if (lr.unresolved.size() > 0) host.warnings.addElement(Str.of("unresolved imports: ", Str.i(lr.unresolved.size())));
        Integer vmMain = ElfLoader.definedSymbolAddress(img, "vm_main", l);
        if (vmMain == null) vmMain = ElfLoader.definedSymbolAddress(img, "_vm_main", l);
        Integer gcc = ElfLoader.definedSymbolAddress(img, "gcc_entry", l);
        ElfImage.Sec initSec = img.section(".init_array");
        int initArray = initSec != null ? initSec.addr + l.loadBias : 0;
        int initCount = initSec != null ? initSec.size / 4 : 0;
        boolean gccStyle = gcc != null || (vmMain == null && initCount > 0);
        HostLoop.Boot boot = host.bootElf(l.entry, vmMain == null ? 0 : vmMain.intValue(), l.staticBase, gccStyle, initArray, initCount, slots > 0);
        if (boot != HostLoop.Boot.BOOTSTRAP_BOOTED) {
            throw new IllegalStateException(Str.of("boot failed (ELF): ", host.exitReason == null ? boot.name : host.exitReason));
        }
        if (!host.begin()) throw new IllegalStateException(Str.of("begin failed: ", host.exitReason));
    }

    /** Serves the game's own file by its name, read-only, so vm_file_open on it succeeds. */
    static final class OwnPackage implements GuestFs.PackageSource {
        private final String name;
        private final byte[] data;
        OwnPackage(String name, byte[] data) { this.name = name; this.data = data; }
        public byte[] fetch(String want) {
            if (name == null || data == null || want == null) return null;
            return want.equalsIgnoreCase(name) ? data : null;
        }
    }
}
