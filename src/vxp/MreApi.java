package vxp;

import java.util.Vector;

/**
 * MRE API table and handlers, following (CLDC 1.1 port):
 *   - addresses: API_BASE + 4*index in registration order (api(), line 5078); the table is
 *     exhausted at 16842748 (= HALT 0x0100FFFC), so at most 16383 names.
 *   - "__vxp_resolver" (line 6781): r0 = C string name (readCString, 256); returns the
 *     address of the name in r0; an empty or unreadable name returns 0 (resolveAddressOrStub).
 *   - a name MRE runtime registers and this port does NOT implement: throws UnsupportedApi.
 *     Calling it returns nothing, so the run stops and reports the name.
 *   - a name MRE runtime does not know: compatibilityHandler (line 5101) sets r0 = 0. Reported as COMPAT.
 *   - explicit no-op handlers in MRE runtime (r0 = 0): audio/volume list (lines 8519-8547).
 *     Reported as NOOP so that they are not confused with real behaviour.
 * Time: CLDC 1.1 has no calendar or time zone classes, so vm_get_time uses UTC plus tzMinutes (default 0).
 */
public final class MreApi {
    public static final int API_BASE = 0x01000000;
    public static final int API_SLOTS = 16383;
    public static final int HALT = 0x0100FFFC;

    /** Thrown when a MRE runtime API is used that this port does not implement. */
    public static final class UnsupportedApi extends IllegalStateException {
        public final String name;
        public UnsupportedApi(String name, String message) { super(message); this.name = name; }
    }

    static final StrSet NOOP = new StrSet(new String[] {
            "vm_audio_pause", "vm_audio_resume", "vm_audio_stop", "vm_audio_play_file", "vm_audio_play_file_ex",
            "vm_audio_duration", "vm_audio_bytes_duration", "vm_audio_get_time", "vm_audio_is_app_playing",
            "vm_audio_set_volume_type", "vm_audio_register_interrupt_callback",
            "vm_audio_clear_interrupt_callback", "vm_audio_resume_bg_play", "vm_audio_suspend_bg_play",
            "vm_audio_terminate_background_play", "vm_midi_get_time",
            "vm_midi_play_by_bytes_ex", "vm_audio_mixed_close", "vm_input_close_screen",
            "vm_vibrator_once" });   // void in the SDK; this port has no vibrator, so the request is dropped

    private final RawMem mem;
    public final Gfx gfx;
    /** Local SMS-billing state: every request is refused (see vm_send_sms); the log is for tests and diagnostics. */
    public int smsRequests;
    public final java.util.Vector smsLog = new java.util.Vector();
    /** resource address -> {byte length, canvas handle} for images decoded from the resource blob. */
    private final IntMap resourceImageCache = new IntMap();

    /** Timers. */
    public static final class Timer {
        public final int id, intervalMs, callback;
        public boolean enabled = true;
        public long nextFireMs;
        Timer(int id, int intervalMs, int callback, long nextFireMs) {
            this.id = id; this.intervalMs = intervalMs; this.callback = callback; this.nextFireMs = nextFireMs;
        }
    }
    public final TimerTable timers = new TimerTable();
    private int nextTimerId = 1;
    private boolean hasFixedNow = false;
    private long fixedNowMs = 0;
    /** Controlled clock for tests: when set, nowMs() returns it. Otherwise wall clock. */
    public void setNowMs(long t) { fixedNowMs = t; hasFixedNow = true; }
    public long nowMs() { return hasFixedNow ? fixedNowMs : System.currentTimeMillis(); }
    public static final int TIMER_LIMIT = 1024;
    /** Minutes east of UTC used by vm_get_time (MRE runtime uses the local zone; CLDC cannot read it). */
    public int tzMinutes = 0;

    private final GuestHeap heap;
    private final GuestFs fs;
    private final int screenW, screenH;
    private final StrSet known;
    private final StrIntMap addr = new StrIntMap();
    private final IntMap nameAt = new IntMap();

    public int sysCallback, keyboardCallback, penCallback;
    /** State of the guest rand()/srand() pair (MRE runtime cRandState). */
    private int cRandState = 1;
    public final StrIntMap calls = new StrIntMap();
    public final StrMap kind = new StrMap();
    public int compatCalls;

    /** @param known every vm_ name the runtime mentions. */
    public MreApi(RawMem mem, GuestHeap heap, GuestFs fs, int screenW, int screenH, StrSet known) {
        this(mem, heap, fs, screenW, screenH, known, Gfx.ARENA_SIZE);
    }

    /** @param arenaBytes graphics arena size; the memory profile of the session chooses it. */
    public MreApi(RawMem mem, GuestHeap heap, GuestFs fs, int screenW, int screenH, StrSet known, int arenaBytes) {
        this.mem = mem;
        this.gfx = new Gfx(mem, screenW, screenH, arenaBytes);
        this.heap = heap;
        this.fs = fs;
        this.screenW = screenW;
        this.screenH = screenH;
        this.known = known;
    }

    /** Address of a name, assigned on first use. */
    public int addressOf(String name) {
        if (addr.containsKey(name)) return addr.get(name);
        int idx = addr.size();
        if (idx >= API_SLOTS) throw new IllegalStateException("MRE API table exhausted");
        int v = API_BASE + 4 * idx;
        addr.put(name, v);
        nameAt.put(v, name);
        return v;
    }

    public int resolverAddress() { return addressOf("__vxp_resolver"); }
    /** MRE runtime apis.get(name) !== undefined: the name is a registered MRE API (ELF linker, ). */
    public boolean isRegistered(String name) { return known.contains(name) || addr.containsKey(name); }

    /** MRE runtime hasApiCapacity. */
    public boolean hasApiCapacity() { return addr.size() < API_SLOTS; }

    /** MRE runtime resolveAddressOrStub: address of a registered name, or a stub slot when capacity allows, else 0. */
    public int resolveAddressOrStub(String name) {
        if (name == null || name.length() == 0) return 0;
        if (isRegistered(name)) return addressOf(name);
        if (!hasApiCapacity()) return 0;
        return addressOf(name);
    }

    public String nameAt(int a) { return (String) nameAt.get(a); }

    public boolean inTable(int pc) { return pc >= API_BASE && pc < API_BASE + 0x10000 && pc != HALT; }

    /** readCString(addr, max): "" when unreadable or unmapped at the start. */
    String cstring(int p, int max) {
        StringBuffer sb = new StringBuffer();
        try {
            for (int i = 0; i < max; i++) {
                int c = mem.r8(p + i);
                if (c == 0) break;
                sb.append((char) c);
            }
        } catch (IllegalStateException e) {
            return "";
        }
        return sb.toString();
    }

    /** readUcs2Compat(addr, max): stops at a NUL char; "" when addr is 0 or unmapped. */
    static boolean looksLikeFile(String n) {
        if (n == null || n.length() < 5) return false;
        String l = n.toLowerCase();
        return l.endsWith(".vxp") || l.endsWith(".mre") || l.endsWith(".bin") || l.endsWith(".zip") || (n.indexOf(':') == 1);
    }

    /** File name argument: UCS2 (usual), or 8-bit ASCII bytes some games pass. A bare name goes to drive C. */
    String fileArg(int p) {
        String n;
        if (p != 0 && mem.mapped(p, 2) && mem.r8(p) != 0 && mem.r8(p + 1) != 0) {
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < 512 && mem.mapped(p + i, 1); i++) {
                int c = mem.r8(p + i);
                if (c == 0) break;
                sb.append((char) c);
            }
            n = sb.toString();
        } else {
            n = ucs2(p, 512);
        }
        if (n.length() > 0 && n.indexOf(':') < 0 && n.charAt(0) != '\\') n = new StringBuffer().append("C:\\").append(n).toString();
        return n;
    }

    public String ucs2(int p, int max) {
        if (p == 0 || !mem.mapped(p, 2)) return "";
        StringBuffer sb = new StringBuffer();
        int q = p;
        for (int i = 0; i < max && mem.mapped(q, 2); i++) {
            int c;
            try { c = mem.r16(q); } catch (IllegalStateException e) { break; }
            q += 2;
            if (c == 0) return sb.toString();
            sb.append((char) c);
        }
        return sb.toString();
    }

    /** asciiToUcs2Compat (lines 5351-5370): r0 = dst UCS2 buffer, r1 = byte size, r2 = src ASCII. */
    int asciiToUcs2(Cpu cpu) {
        int dst = cpu.r[0];
        int size = Math.min(Math.max(cpu.r[1], 0), 1 << 20);
        int src = cpu.r[2];
        if (!mem.mapped(dst, 2) || !mem.mapped(src, 1)) return 0;
        int maxChars = size >= 2 ? Math.max(size / 2 - 1, 0) : 1023;
        int s = src, d = dst, n = 0;
        while (n < maxChars && mem.mapped(s, 1) && mem.mapped(d, 2)) {
            int c = mem.r8(s);
            s++;
            mem.w16(d, c);
            d += 2;
            if (c == 0) return n;
            n++;
        }
        if (mem.mapped(d, 2)) mem.w16(d, 0);
        return n;
    }

    /** systemAscii: MRE runtime default string, copied once into the guest heap, then cached. */
    private final StrIntMap systemStrings = new StrIntMap();
    int systemAscii(String key, String dflt) {
        if (systemStrings.containsKey(key)) return systemStrings.get(key);
        int p = heap.malloc(dflt.length() + 1);
        if (p == 0) return 0;
        for (int i = 0; i < dflt.length(); i++) mem.w8(p + i, dflt.charAt(i) & 127);
        mem.w8(p + dflt.length(), 0);
        systemStrings.put(key, p);
        return p;
    }

    /** registerTimer (5147): returns id, or -1 when callback is 0. */
    int registerTimer(int intervalMs, int callback) {
        if (callback == 0) return -1;
        int iv = Math.max(1, intervalMs);
        while (nextTimerId == 0 || timers.containsKey(nextTimerId)) nextTimerId++;
        int id = nextTimerId++;
        timers.put(id, new Timer(id, iv, callback, nowMs() + iv));
        return id;
    }

    /** MRE runtime fn_2496 / cpu.arg: r0..r3, then [sp + 4*(i-4)]. */
    /** Colour argument for 0..65535 values (RGB565), as te(). */
    static int colour16(int v) { return v & 0xFFFF; }

    /** m(s, f): 1..65535 is RGB565; 0 or negative takes an RGB888 value from the second argument. */
    static int colourOrRgb(int v, int rgb) {
        if (v != 0 && v >= 0 && v <= 65535) return v & 0xFFFF;
        if (v > 65535) return v & 0xFFFF;
        return Gfx.rgb565((rgb >>> 16) & 255, (rgb >>> 8) & 255, rgb & 255);
    }

    private int ucs2Scratch;
    static final int UCS2_SCRATCH_BYTES = 8192;

    /** narrowToUcs2Compat: reads up to 4096 bytes to NUL, decodes (GuestText), writes UCS-2 to a scratch block. */
    int ucs2String(int src) {
        if (src == 0 || !mem.mapped(src, 1)) return 0;
        if (ucs2Scratch == 0) { ucs2Scratch = heap.malloc(UCS2_SCRATCH_BYTES); if (ucs2Scratch == 0) return 0; }
        byte[] raw = new byte[4096];
        int n = 0;
        while (n < raw.length && mem.mapped(src + n, 1)) {
            int c = mem.r8(src + n);
            if (c == 0) break;
            raw[n++] = (byte) c;
        }
        byte[] exact = new byte[n];
        System.arraycopy(raw, 0, exact, 0, n);
        String text = GuestText.decode(exact);
        int a = ucs2Scratch, lim = ucs2Scratch + UCS2_SCRATCH_BYTES - 2;
        for (int i = 0; i < text.length() && a < lim; i++) { mem.w16(a, text.charAt(i) & 0xFFFF); a += 2; }
        mem.w16(a, 0);
        return ucs2Scratch;
    }

    int argOf(Cpu cpu, int i) { return i < 4 ? cpu.r[i] : mem.r32(cpu.r[13] + (i - 4) * 4); }
    /** MRE runtime fn_217: -1 stays -1; 0..65535 gives the value; anything else gives -1. */
    static int fn217(int v) { return (v == -1) ? -1 : (v >= 0 && v <= 65535) ? v : -1; }

    /** Stage 6.2 file-call journal: name, caller (lr), arguments, path text, result. */
    public final Vector fileTrace = new Vector();
    /** rawExecutableName: the host supplies the VXP file name; default "app.vxp". */
    public String executableName = "app.vxp";
    /** The package bytes of the running application (set by GameSession); used by vm_get_vm_tag. */
    public byte[] packageBytes;
    /** True when the game asked for tag 0x27 (update URL) and the package does not have it. */
    public boolean urlTagMissing;

    /** Busy-loop diagnostics (log only): API calls since the last screen flush, and the last one seen. */
    public int callsSinceFlush;
    public String lastCallName = "";
    public int lastCallLr;

    public void call(String name, Cpu cpu) {
        callsSinceFlush++;
        lastCallName = name;
        lastCallLr = cpu.r[14];
        if (name.startsWith("vm_graphic_flush") || name.startsWith("vm_graphic_flatten")) callsSinceFlush = 0;
        int lr = cpu.r[14];
        int a0 = cpu.r[0], a1 = cpu.r[1], a2 = cpu.r[2], a3 = cpu.r[3];
        boolean fileApi = name.startsWith("vm_file_") || name.startsWith("vm_find_") || name.equals("vm_get_disk_free_space") || name.equals("vm_get_exec_filename");
        String pathText = fileApi && a0 != 0 && mem.mapped(a0, 2) ? ucs2(a0, 512) : "";
        callInner(name, cpu);
        if (fileApi) {
            StringBuffer t = new StringBuffer();
            t.append(name).append(" lr=0x").append(Str.hex(lr))
             .append(" args=[0x").append(Str.hex(a0)).append(",0x").append(Str.hex(a1))
             .append(",0x").append(Str.hex(a2)).append(",0x").append(Str.hex(a3)).append("]");
            if (pathText.length() > 0) t.append(" path=\"").append(pathText).append("\"");
            t.append(" -> r0=").append(cpu.r[0]).append(" (0x").append(Str.hex(cpu.r[0])).append(")");
            fileTrace.addElement(t.toString());
        }
    }


    /* ---- text API ---- */
    static String trimCtl(String s) {                    // fn_219
        int n = s.length();
        while (n > 0 && s.charAt(n - 1) < 32) n--;
        return n == s.length() ? s : s.substring(0, n);
    }
    static int textMaxW;                                 // out-param of fn_220
    String fn220(String s, int maxW, BitmapFont f) {     // value + textMaxW
        if (maxW <= 0) { textMaxW = Integer.MAX_VALUE; return s; }
        int sw = f.measure(s)[0];
        if (maxW <= s.length() + 1 && maxW < sw) {
            textMaxW = Integer.MAX_VALUE;
            return s.substring(0, Math.min(maxW, s.length()));
        }
        textMaxW = maxW;
        return s;
    }
    int fn221(int v) {                                   // colour argument
        if (v >= 0 && v <= 65535) return v & 0xFFFF;
        if (v >= 1048576 && mem.mapped(v, 2)) return colorArg(v);
        return v & 0xFFFF;
    }

    /** Host audio events, as MRE runtime posts them to its host. Not sound output. */
    public final Vector audioLog = new Vector();
    /** MRE runtime readBytes with try/catch: null when the range is not mapped or empty. */
    byte[] readBytesOrNull(int p, int n) {
        if (n <= 0) return null;
        try {
            byte[] out = new byte[n];
            for (int i = 0; i < n; i++) out[i] = (byte) mem.r8(p + i);
            return out;
        } catch (RuntimeException ex) { return null; }
    }

    /** Backend for MIDI and audio requests; null in tests that only check the call log. */
    public AudioSink sink;
    /** Requests the backend refused (for example MIDI not supported on the phone). Reported, never hidden. */
    public int audioRefused;
    /** vm_exit_app: set by the guest; HostLoop ends the run. */
    public boolean exitRequested;
    public int exitCode;
    /** vm_get_malloc_stat output block (28 bytes, allocated once like MRE runtime S). */
    private int mallocStatBlock;
    /** Last key-tone state set by the game (vm_set_key_tone_state / vm_get_key_tone_state). */
    private int keyToneState;
    /** Volume the game last set with vm_set_volume (returned by vm_get_volume). */
    private int volumeLevel;

    /** Set-channel callback registered by the game (0 = none). */
    public int wpsSetChannelCb;
    /** Guest callbacks to run after the current API call returns: {address, arg0, arg1, arg2}. */
    public final java.util.Vector wpsDeferred = new java.util.Vector();

    /** Calls the emulator cannot provide (network, SIM, SMS, file search). They fail cleanly with -1, as on a phone
     *  without that service; SMS in particular never sends anything (billing rule: vm_sms_* grants nothing). */
    static final StrSet NO_SERVICE = new StrSet(new String[] {
            "vm_tcp_connect", "vm_tcp_read", "vm_tcp_write", "vm_tcp_close",
            "vm_get_default_apn_info", "vm_get_apn_info", "vm_http_free_handle", "vm_cancel_all_http_sessions",
            "vm_sim_card_count", "vm_sim_max_card_count",
            "vm_sms_delete_msg", "vm_sms_get_box_size", "vm_sms_get_msg_id", "vm_sms_read_msg",
            "vm_sms_clear_interrupt_event_handler", "vm_sms_set_interrupt_event_handler",
            "vm_find_first_ext", "vm_find_next_ext", "vm_find_close_ext", "vm_selector_run",
            // UDP: no network in the emulator; fpmre refuses create/sendto/recvfrom the same way.
            "vm_udp_create", "vm_udp_sendto", "vm_udp_recvfrom" });
    /** Calls with no effect that succeed: proxy, screen rotation (not supported, so reported as done). */
    static final StrSet NO_EFFECT_OK = new StrSet(new String[] {
            // Alpha-blending layer: accepted (VM_GDI_SUCCEED) but blending is not applied yet.
            "vm_graphic_set_alpha_blending_layer",
            "vm_enable_proxy", "vm_frm_screen_rotate",
            "vm_udp_close" });

    boolean callUnavailable(String name, Cpu cpu) {
        if (NO_SERVICE.contains(name)) { kind.put(name, "SRC"); cpu.r[0] = -1; return true; }
        if (NO_EFFECT_OK.contains(name)) { kind.put(name, "SRC"); cpu.r[0] = 0; return true; }
        return false;
    }

    boolean callAudio(String name, Cpu cpu) {
        if (name.equals("vm_midi_play_by_bytes")) {
            int p = argOf(cpu, 0), len = argOf(cpu, 1);
            boolean loop = argOf(cpu, 2) != 0;
            byte[] data = readBytesOrNull(p, Math.min(len, 1048576));
            if (data != null && data.length > 0) {
                audioLog.addElement(new StringBuffer().append("midi bytes=").append(data.length)
                        .append(" loop=").append(loop ? "true" : "false").append(" head=").append(hex(data)).toString());
            }
            if (sink == null || data == null || data.length == 0) { cpu.r[0] = 0; return true; }
            boolean ok = sink.midiPlay(data, loop);
            if (!ok) audioRefused++;
            cpu.r[0] = ok ? 0 : -1;
            return true;
        }
        if (name.equals("vm_midi_stop") || name.equals("vm_midi_stop_all")) {
            audioLog.addElement("midi-stop");
            if (sink != null) sink.midiStop();
            cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_midi_pause")) { audioLog.addElement("midi-pause"); if (sink != null) sink.midiPause(); cpu.r[0] = 0; return true; }
        if (name.equals("vm_midi_resume")) { audioLog.addElement("midi-resume"); if (sink != null) sink.midiResume(); cpu.r[0] = 0; return true; }
        if (name.equals("vm_audio_play_bytes") || name.equals("vm_audio_play_bytes_no_block")) {
            // Sampled formats go to the phone backend as their MIDP content type. Whatever the phone refuses
            // reports failure (VM_AUDIO_FAILED) instead of pretending the sound plays.
            int ptr = cpu.r[0], len = cpu.r[1], format = cpu.r[2] & 0xFF;
            String type = format == 13 ? "audio/x-wav" : format == 5 ? "audio/mpeg"
                    : format == 3 ? "audio/amr" : format == 6 ? "audio/aac" : null;
            byte[] data = type != null && len > 0 && len <= GuestFs.IO_LIMIT ? readBytesOrNull(ptr, len) : null;
            boolean ok = data != null && sink != null && sink.samplePlay(data, type, false);
            audioLog.addElement(ok ? "audio-played" : "audio-bytes-unsupported");  // no string concatenation: CLDC has no StringBuilder
            cpu.r[0] = ok ? 0 : -1; return true;
        }
        if (name.equals("vm_audio_stop_all")) {
            audioLog.addElement("audio-stop");
            if (sink != null) sink.stopAll();
            cpu.r[0] = 0; return true;
        }
        return false;
    }
    static String hex(byte[] d) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < Math.min(d.length, 8); i++) sb.append(Str.hex2(d[i] & 0xFF));
        return sb.toString();
    }

    boolean callText(String name, Cpu cpu) {
        BitmapFont f = gfx.font;
        if (name.equals("vm_font_set_font_style")) { cpu.r[0] = 0; return true; }
        if (name.equals("vm_graphic_set_font")) { f.setFont(argOf(cpu, 0)); cpu.r[0] = 0; return true; }
        if (name.equals("vm_font_set_font_size")) {
            int a = argOf(cpu, 0);
            if (a < 0 || a > 64) { cpu.r[0] = -1; return true; }
            f.setFontSize(a); cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_graphic_get_character_width")) { cpu.r[0] = f.charWidth(argOf(cpu, 0) & 0xFFFF); return true; }
        if (name.equals("vm_graphic_get_character_height") || name.equals("vm_graphic_get_character_height_ex")
                || name.equals("vm_graphic_get_font_height") || name.equals("vm_graphic_get_highest_char_height_of_all_language")) {
            cpu.r[0] = f.height(); return true;
        }
        if (name.equals("vm_graphic_get_string_baseline")) { cpu.r[0] = Math.max(1, (f.height() * 4) / 5); return true; }
        if (name.equals("vm_graphic_get_char_baseline_alllang")) { cpu.r[0] = f.baseline(argOf(cpu, 0)); return true; }
        if (name.equals("vm_graphic_get_character_info")) {
            int p = argOf(cpu, 1);
            if (p == 0 || !mem.mapped(p, 20)) { cpu.r[0] = -1; return true; }
            int asc = f.baseline(0), cell = f.cellHeight(0);
            mem.w32(p, f.advance(0)); mem.w32(p + 4, f.inkWidth(0)); mem.w32(p + 8, cell);
            mem.w32(p + 12, asc); mem.w32(p + 16, cell - asc);
            cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_graphic_measure_character")) {
            int c = argOf(cpu, 0), w = f.charWidth(c), p1 = argOf(cpu, 1), p2 = argOf(cpu, 2);
            if (p1 != 0 && mem.mapped(p1, 2)) mem.w16(p1, w);
            if (p2 != 0 && mem.mapped(p2, 2)) mem.w16(p2, f.height());
            cpu.r[0] = w; return true;
        }
        if (name.equals("vm_graphic_get_string_width") || name.equals("vm_graphic_get_text_width")) {
            cpu.r[0] = f.measure(trimCtl(ucs2(argOf(cpu, 0), 2048)))[0]; return true;
        }
        if (name.equals("vm_graphic_get_string_height")) {
            String s = trimCtl(ucs2(argOf(cpu, 0), 2048));
            cpu.r[0] = s.length() == 0 ? f.height() : f.measure(s)[1]; return true;
        }
        if (name.equals("vm_graphic_textout_by_baseline")) {
            // void (disp_buf, x, y, s, length, color, baseline). y is the baseline; the top edge is y minus the
            // font's baseline offset. Same glyph path as vm_graphic_textout.
            int dst = argOf(cpu, 0), x = argOf(cpu, 1), y = argOf(cpu, 2);
            String raw = trimCtl(ucs2(argOf(cpu, 3), 2048));
            String v = fn220(raw, argOf(cpu, 4), f);
            gfx.drawTextSurface(dst, x, y - f.baseline(f.height()), v, textMaxW, fn221(argOf(cpu, 5)));
            cpu.r[0] = 0;
            return true;
        }
        if (name.equals("vm_graphic_textout")) {
            int dst = argOf(cpu, 0), x = argOf(cpu, 1), y = argOf(cpu, 2);
            String raw = trimCtl(ucs2(argOf(cpu, 3), 2048));
            String v = fn220(raw, argOf(cpu, 4), f);
            cpu.r[0] = gfx.drawTextSurface(dst, x, y, v, textMaxW, fn221(argOf(cpu, 5)));
            return true;
        }
        if (name.equals("vm_graphic_textout_to_layer")) {
            int h = argOf(cpu, 0), x = argOf(cpu, 1), y = argOf(cpu, 2);
            String v = fn220(trimCtl(ucs2(argOf(cpu, 3), 2048)), argOf(cpu, 4), f);
            cpu.r[0] = gfx.drawTextLayer(h, x, y, v, textMaxW, gfx.currentColor); return true;
        }
        if (name.equals("vm_graphic_drawtext")) {
            int x = argOf(cpu, 0), y = argOf(cpu, 1), p = argOf(cpu, 2), len = argOf(cpu, 3);
            int raw = argOf(cpu, 4);
            String s = trimCtl(ucs2(p, len >= 1 && len <= 256 ? len : 256));
            int color = (raw >= 0 && raw <= 65535) ? raw & 0xFFFF
                : Gfx.rgb565((raw >>> 16) & 255, (raw >>> 8) & 255, raw & 255);
            int t = gfx.drawTarget();
            if (t == Gfx.NONE) t = gfx.ensureScreenLayer();
            cpu.r[0] = gfx.drawTextLayer(t, x, y, s, Integer.MAX_VALUE, color);
            return true;
        }
        if (name.equals("vm_graphic_fill_roundrect")) {          // : colour = a6 != 0 ? fn_221(a6) : currentColor
            int a6 = argOf(cpu, 6);
            int col = a6 != 0 ? fn221(a6) : gfx.currentColor;
            cpu.r[0] = gfx.fillRoundRect(argOf(cpu, 0), argOf(cpu, 1), argOf(cpu, 2), argOf(cpu, 3), argOf(cpu, 4), argOf(cpu, 5), col);
            return true;
        }
        if (name.equals("vm_get_tick_count")) { cpu.r[0] = (int) (System.currentTimeMillis() & 0x7FFFFFFFL); return true; }   // : (Date.now() & 0x7fffffff)
        if (name.equals("vm_get_sys_scene")) { cpu.r[0] = 0; return true; }   // : sets r0 = 0 only
        if (name.equals("vm_app_log")) { cpu.r[0] = 0; return true; }   // : sets r0 = 0, no other effect
        if (name.equals("vm_get_time")) {   // SDK vm_time_t: full year, month 1..12, 0 or -1 (see TimeApi)
            cpu.r[0] = TimeApi.getTime(mem, argOf(cpu, 0), System.currentTimeMillis(), tzMinutes);
            return true;
        }
        if (name.equals("vm_gb2312_to_ucs2")) {                  // gbToUcs2Compat
            kind.put(name, "SRC");
            cpu.r[0] = gb2312ToUcs2(argOf(cpu, 0), argOf(cpu, 1), argOf(cpu, 2));
            return true;
        }
        if (name.equals("vm_graphic_get_img_property") || name.equals("vm_graphic_get_image_property")
                || name.equals("vm_graphic_get_img_property_ex") || name.equals("vm_dd_get_img_property")
                || name.equals("vm_graph_get_img_property")) {   // : 24-byte property block per handle
            kind.put(name, "SRC");
            cpu.r[0] = imgProperty(argOf(cpu, 0), cpu.r[1] & 255);
            return true;
        }
        // ---- APIs taken from the uploaded fpmre-based code (fpmre 0.5.30 semantics) ----
        if (name.equals("vm_malloc_nc") || name.equals("vm_malloc_topmost") || name.equals("vm_global_malloc")) {
            kind.put(name, "SRC"); cpu.r[0] = heap.malloc(argOf(cpu,0)); return true;
        }
        if (name.equals("vm_global_free")) { kind.put(name, "SRC"); heap.free(argOf(cpu,0)); cpu.r[0] = 0; return true; }
        if (name.equals("vm_realloc_topmost")) { kind.put(name, "SRC"); cpu.r[0] = heap.realloc(argOf(cpu,0), argOf(cpu,1)); return true; }
        if (name.equals("vm_get_utc") || name.equals("vm_get_curr_utc")) {   // seconds since 1970, written to *a
            kind.put(name, "SRC");
            int a = argOf(cpu,0);
            if (a != 0 && mem.mapped(a, 4)) mem.w32(a, (int) (System.currentTimeMillis() / 1000L));
            cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_sms_get_sc_address_syn")) {        // archive: refused (-1), never a success; billing rule
            kind.put(name, "SRC"); cpu.r[0] = -1; return true;
        }
        if (name.equals("vm_get_sysconf") || name.equals("vm_set_sysconf") || name.equals("vm_kbd_set_mode")
                || name.equals("vm_res_init_with_language")) {
            kind.put(name, "SRC"); cpu.r[0] = 0; return true;   // fpmre's neutral result for these calls
        }
        if (name.equals("vm_sprintf")) {                       // (dst, fmt, varargs): r2, r3, then the stack
            kind.put(name, "SRC");
            int dst = argOf(cpu,0), fmtP = argOf(cpu,1);
            if (dst == 0 || fmtP == 0 || !mem.mapped(fmtP, 1)) { cpu.r[0] = -1; return true; }
            String text = new Printf(mem).formatRegs(fmtP, new int[] { argOf(cpu,2), argOf(cpu,3) }, cpu.r[13]);
            int q = 0;
            while (q < text.length() && mem.mapped(dst + q, 1)) { mem.w8(dst + q, text.charAt(q) & 0xFF); q++; }
            if (mem.mapped(dst + q, 1)) mem.w8(dst + q, 0);
            cpu.r[0] = q; return true;
        }
        if (name.equals("vm_graphic_mirror")) {                // (dst, dx, dy, src, mode)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.turn(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4)); return true;
        }
        // UNVERIFIED signatures (MRE SDK public names; no MRE runtime body to confirm):
        if (name.equals("vm_graphic_setpixel")) {              // (handle, x, y, color)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.setPixel(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3)); return true;
        }
        if (name.equals("vm_graphic_drawline")) {              // (handle, x1, y1, x2, y2, color)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.drawLine(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5)); return true;
        }
        if (name.equals("vm_graphic_drawrect")) {              // (handle, x, y, w, h, color)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.drawRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5)); return true;
        }
        if (name.equals("vm_graphic_get_layer_count")) {       // ()
            kind.put(name, "SRC");
            cpu.r[0] = gfx.layerCount(); return true;
        }
        if (name.equals("vm_graphic_release_canvas_ex")) {     // alias of vm_graphic_release_canvas (UNVERIFIED extra args ignored)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.releaseCanvas(argOf(cpu,0)); return true;
        }
        // Stage 12.10 batch. Signatures marked UNVERIFIED: public MRE SDK names, no body in the MRE runtime.
        if (name.equals("vm_graphic_fillrect")) {               // (handle, x, y, w, h, color)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.fillRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5)); return true;
        }
        if (name.equals("vm_graphic_get_pixel")) {              // (handle, x, y) -> RGB565 or -1
            kind.put(name, "SRC");
            cpu.r[0] = gfx.getPixel(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2)); return true;
        }
        if (name.equals("vm_graphic_layer_set_trans_color")) {  // (handle, color)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.setLayerTransparent(argOf(cpu,0), argOf(cpu,1)); return true;
        }
        if (name.equals("vm_graphic_get_layer_buffer_size")) {  // (handle)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.layerBufferSize(argOf(cpu,0)); return true;
        }
        if (name.equals("vm_graphic_get_canvas_buffer_size")) { // (handle)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.canvasBufferSize(argOf(cpu,0)); return true;
        }
        if (name.equals("vm_graphic_flush_layer_non_block") || name.equals("vm_graphic_flush_layer_non_block_ex")
                || name.equals("vm_graphic_flush_layer_ex")) {  // alias of vm_graphic_flush_layer; extra args ignored
            kind.put(name, "SRC");
            cpu.r[0] = gfx.flushLayers(gfx.layerList(argOf(cpu,0), argOf(cpu,1))); return true;
        }
        if (name.equals("vm_graphic_get_bits_per_pixel")) {     // the MRE runtime returns 16 for every call
            kind.put(name, "SRC");
            cpu.r[0] = 16; return true;
        }
        if (name.equals("vm_graphic_is_use_vector_font")) {     // this emulator draws only the bitmap font
            cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_start_app") || name.equals("vm_start_app_with_para") || name.equals("vm_asyn_http_req")) {
            cpu.r[0] = -1; return true;                          // not supported: reported as an error, not a fake success
        }
        // colour argument: 0..65535 used as RGB565; a pointer above 65535 is NOT ported (jr tail unread)
        if (name.equals("vm_dd_clean") || name.equals("vm_graph_clean")) {   // (handle, colour)
            kind.put(name, "SRC"); cpu.r[0] = gfx.cleanSurface(argOf(cpu,0), colour16(argOf(cpu,1))); return true;
        }
        if (name.equals("vm_graphic_fill_ellipse")) {          // (handle, x, y, w, h, colour)
            kind.put(name, "SRC"); cpu.r[0] = gfx.fillEllipse(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), colour16(argOf(cpu,5))); return true;
        }
        if (name.equals("vm_graphic_fill_ellipse_ex")) {       // (handle, x, y, w, h), current colour
            kind.put(name, "SRC"); cpu.r[0] = gfx.fillEllipse(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), gfx.currentColor); return true;
        }
        if (name.equals("vm_graphic_gradient_paint_rect")) {   // (handle, x1, y1, x2, y2, c1, c1rgb, c2, c2rgb, mode)
            kind.put(name, "SRC");
            cpu.r[0] = gfx.gradientPaintRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4),
                    colourOrRgb(argOf(cpu,5), argOf(cpu,6)), colourOrRgb(argOf(cpu,7), argOf(cpu,8)), argOf(cpu,9));
            return true;
        }
        if (name.equals("vm_graphic_flatten_layer") || name.equals("vm_graphic_flatten_layer_ex")) {   // same as flush_layer
            kind.put(name, "SRC"); cpu.r[0] = gfx.flushLayers(gfx.layerList(argOf(cpu,0), argOf(cpu,1))); return true;
        }
        if (name.equals("vm_dd_get_frame_number")) {           // 
            kind.put(name, "SRC"); cpu.r[0] = gfx.canvasFrameCount(argOf(cpu,0)); return true;
        }
        if (name.equals("vm_res_delete")) {                    // : resource blob or heap block; -1 otherwise
            kind.put(name, "SRC"); int addr = argOf(cpu,0);
            boolean inRes = addr >= RawImage.RES_BASE && addr < RawImage.RES_BASE + resourceBlobSize;
            cpu.r[0] = (inRes || heap.free(addr)) ? 0 : -1; return true;
        }
        if (name.equals("vm_graphic_roundrect_ex")) {          // (handle, x, y, w, h, radius), current colour
            kind.put(name, "SRC");
            cpu.r[0] = gfx.drawRoundRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), gfx.currentColor); return true;
        }
        if (name.equals("vm_graphic_fill_roundrect_ex")) {     // (handle, x, y, w, h, radius), current colour
            kind.put(name, "SRC");
            cpu.r[0] = gfx.fillRoundRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), gfx.currentColor); return true;
        }
        if (name.equals("vm_dd_load_image")) {                 // same reader as vm_graphic_load_image
            kind.put(name, "SRC"); loadImageAt(argOf(cpu,0), argOf(cpu,1), cpu); return true;
        }
        if (name.equals("vm_graphic_draw_image_from_memory") || name.equals("vm_graphic_draw_image")) {   // (dst, x, y, ptr, len)
            kind.put(name, "SRC");
            int ptr = argOf(cpu,3), len = argOf(cpu,4);
            if (ptr == 0 || len <= 0 || len > 33554432 || !mem.mapped(ptr, len)) { cpu.r[0] = -1; return true; }
            byte[] img = new byte[len];
            for (int i = 0; i < len; i++) img[i] = (byte) mem.r8(ptr + i);
            cpu.r[0] = gfx.drawImageFromMemory(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), img); return true;
        }
        if (name.equals("vm_pmng_state")) {                    // : 1 for the app handle (1) or 15, else 0
            kind.put(name, "SRC"); int hd = argOf(cpu,0); cpu.r[0] = (hd == 1 || hd == 15) ? 1 : 0; return true;
        }
        if (name.equals("vm_ucs2_string")) {                   // : narrow guest string -> UCS-2 in a scratch block
            kind.put(name, "SRC"); cpu.r[0] = ucs2String(argOf(cpu,0)); return true;
        }
        if (name.equals("vm_graphic_lock")) {                  // : returns the screen buffer address
            kind.put(name, "SRC"); gfx.ensureScreenLayer(); cpu.r[0] = gfx.screenBufferAddress(); return true;
        }
        if (name.equals("vm_graphic_unlock")) {                // : no-op, returns 0
            kind.put(name, "SRC"); cpu.r[0] = 0; return true;
        }
        if (name.equals("vm_graphic_rotate")) {                // (dst, dx, dy, src, _, angle): angle is the 6th argument
            kind.put(name, "SRC");
            cpu.r[0] = gfx.turn(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,5)); return true;
        }
        if (name.equals("vm_vsprintf")) {                          // vm_vsprintf: dst, fmt, va_list -> length or -1
            int dst = argOf(cpu, 0), fmtP = argOf(cpu, 1), va = argOf(cpu, 2);
            if (dst == 0 || fmtP == 0 || !mem.mapped(dst, 1) || !mem.mapped(fmtP, 1)) { cpu.r[0] = -1; return true; }
            String text = new Printf(mem).format(fmtP, va);
            int q = 0;
            while (q < text.length() && mem.mapped(dst + q, 1)) { mem.w8(dst + q, text.charAt(q) & 0xFF); q++; }
            if (mem.mapped(dst + q, 1)) mem.w8(dst + q, 0);
            cpu.r[0] = q; return true;
        }
        if (name.equals("vm_pmng_get_current_handle") || name.equals("vm_pmng_get_app_handle")) {
            cpu.r[0] = 1; kind.put(name, "SRC"); return true;   // : T = 1 is the single app handle
        }
        if (name.equals("srand")) { cRandState = argOf(cpu, 0); cpu.r[0] = 0; return true; }   // srand 6341
        if (name.equals("rand")) {                                        // rand 6343 (LCG, 15-bit)
            cRandState = (int) (((1103515245L * (cRandState & 0xFFFFFFFFL)) + 12345L) & 0xFFFFFFFFL);
            cpu.r[0] = (cRandState >>> 16) & 32767; return true;
        }
        if (name.equals("vm_wstrlen")) {                         // : up to 4096 chars, 0 on fault
            int p = argOf(cpu, 0), n = 0;
            if (p == 0) { cpu.r[0] = 0; return true; }
            try { while (n < 4096 && mem.r16(p + n * 2) != 0) n++; } catch (RuntimeException ex) { n = 0; }
            cpu.r[0] = n; return true;
        }
        if (name.equals("vm_wstrcpy")) {                         // 
            int dst = argOf(cpu, 0), src = argOf(cpu, 1);
            if (dst != 0 && src != 0) {
                int sp = src, dp = dst;
                while (mem.mapped(sp, 2) && mem.mapped(dp, 2)) {
                    int v = mem.r16(sp) & 0xFFFF;
                    mem.w16(dp, v); sp += 2; dp += 2;
                    if (v == 0) break;
                }
            }
            cpu.r[0] = dst; return true;
        }
        if (name.equals("vm_wstrncpy")) {                        // 
            int dst = argOf(cpu, 0), src = argOf(cpu, 1);
            int lim = Math.min(Math.max(argOf(cpu, 2), 0), 4096);
            if (dst != 0 && src != 0) {
                int i = 0;
                while (i < lim && mem.mapped(src + i * 2, 2) && mem.mapped(dst + i * 2, 2)) {
                    int v = mem.r16(src + i * 2) & 0xFFFF;
                    mem.w16(dst + i * 2, v);
                    if (v == 0) break;
                    i++;
                }
                while (i < lim && mem.mapped(dst + i * 2, 2)) { mem.w16(dst + i * 2, 0); i++; }
            }
            cpu.r[0] = dst; return true;
        }
        if (name.equals("vm_wstrcmp")) {                         // : byte offsets, step 2, limit 8192
            int a = argOf(cpu, 0), b = argOf(cpu, 1), res = 0;
            if (a != 0 && b != 0) {
                for (int off = 0; off < 8192 && mem.mapped(a + off, 2) && mem.mapped(b + off, 2); off += 2) {
                    int x = mem.r16(a + off) & 0xFFFF, y = mem.r16(b + off) & 0xFFFF;
                    if (x != y) { res = x - y; break; }
                    if (x == 0) break;
                }
            }
            cpu.r[0] = res; return true;
        }
        if (name.equals("vm_wstrcat")) {                         // vm_wstrcat (UCS-2)
            int dst = argOf(cpu, 0), a1 = argOf(cpu, 1), a2 = argOf(cpu, 2);
            boolean ptrForm = a1 >= 4096 && mem.mapped(a1, 2);
            int src = ptrForm ? a1 : a2;
            int limit = ptrForm ? 0 : a1;
            if (dst == 0 || src == 0) { cpu.r[0] = dst; return true; }
            int end = dst;
            for (int n = 0; n < 4096 && mem.mapped(end, 2) && mem.r16(end) != 0; n++) end += 2;
            long cap = limit > 0 ? (long) dst + limit : Long.MAX_VALUE;
            int sp = src, dp = end;
            while ((long) dp + 2 <= cap && mem.mapped(sp, 2) && mem.mapped(dp, 2)) {
                int v = mem.r16(sp) & 0xFFFF;
                mem.w16(dp, v);
                sp += 2; dp += 2;
                if (v == 0) break;
            }
            cpu.r[0] = dst;
            return true;
        }
        return false;
    }

    /**
     * Date fields for epoch milliseconds at UTC + tzMinutes: {year, month0, day, hour, minute, second}.
     * Days-from-civil algorithm (proleptic Gregorian), because CLDC 1.1 has no calendar class.
     */
    static int[] civil(long millis, int tzMinutes) {
        long secs = floorDiv(millis, 1000L) + tzMinutes * 60L;
        long days = floorDiv(secs, 86400L);
        long sod = secs - days * 86400L;
        long z = days + 719468L;
        long era = floorDiv(z, 146097L);
        long doe = z - era * 146097L;
        long yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L;
        long y = yoe + era * 400L;
        long doy = doe - (365L * yoe + yoe / 4L - yoe / 100L);
        long mp = (5L * doy + 2L) / 153L;
        long d = doy - (153L * mp + 2L) / 5L + 1L;
        long m = mp < 10L ? mp + 3L : mp - 9L;
        if (m <= 2L) y++;
        return new int[] {
            (int) y, (int) m - 1, (int) d,
            (int) (sod / 3600L), (int) ((sod % 3600L) / 60L), (int) (sod % 60L)
        };
    }

    static long floorDiv(long a, long b) {
        long q = a / b;
        if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
        return q;
    }

    private void callInner(String name, Cpu cpu) {
        if (callText(name, cpu)) return;
        if (callAudio(name, cpu)) return;
        if (callUnavailable(name, cpu)) return;
        calls.put(name, calls.containsKey(name) ? calls.get(name) + 1 : 1);
        int r0 = cpu.r[0];
        // WPS/HTTPS: no network on this emulator. The platform answers a channel request through the
        // registered set-channel callback with MRE_WPS_ERROR_UNKNOWN, as a phone without a data link does.
        if (name.equals("vm_https_register_wps_cntxt_and_callback")) {
            kind.put(name, "SRC");
            wpsSetChannelCb = argOf(cpu, 1);
            cpu.r[0] = 0;   // MRE_WPS_OK
            return;
        }
        if (name.equals("vm_https_send_set_channel_req")) {
            kind.put(name, "SRC");
            if (wpsSetChannelCb != 0) wpsDeferred.addElement(new int[] {wpsSetChannelCb, r0 & 0xFFFF, 0, 1});
            cpu.r[0] = 0;
            return;
        }
        if (name.equals("__vxp_resolver")) {
            kind.put(name, "SRC");
            String s = cstring(r0, 256);
            cpu.r[0] = s.length() == 0 ? 0 : addressOf(s);
            return;
        }
        if (name.equals("vm_get_system_driver")) { kind.put(name, "SRC"); cpu.r[0] = 67; return; }
        if (name.equals("vm_get_removeable_driver") || name.equals("vm_get_removable_driver")) { kind.put(name, "SRC"); cpu.r[0] = 69; return; }
        if (name.equals("vm_switch_power_saving_mode")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        if (name.equals("vm_reg_sysevt_callback") || name.equals("vm_reg_system_event_callback")) { kind.put(name, "SRC"); sysCallback = r0; cpu.r[0] = 0; return; }
        if (name.equals("vm_reg_keyboard_callback")) { kind.put(name, "SRC"); keyboardCallback = r0; cpu.r[0] = 0; return; }
        if (name.equals("vm_reg_pen_callback")) { kind.put(name, "SRC"); penCallback = r0; cpu.r[0] = 0; return; }
        if (name.equals("vm_graphic_get_screen_width") || name.equals("vm_graphic_get_screen_w")) { kind.put(name, "SRC"); cpu.r[0] = screenW; return; }
        if (name.equals("vm_graphic_get_screen_height") || name.equals("vm_graphic_get_screen_h")) { kind.put(name, "SRC"); cpu.r[0] = screenH; return; }
        if (name.equals("vm_graphic_create_layer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.createLayer(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), fn217(argOf(cpu,4))); return; }
        if (name.equals("vm_graphic_delete_layer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.deleteLayer(argOf(cpu,0)); return; }
        if (name.equals("vm_graphic_get_layer_buffer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.getLayerBuffer(argOf(cpu,0)); return; }
        if (name.equals("vm_graphic_get_buffer")) { kind.put(name, "SRC"); gfx.ensureScreenLayer(); cpu.r[0] = gfx.screenBufferAddress(); return; }
        if (name.equals("vm_graphic_active_layer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.activeLayer(argOf(cpu,0)); return; }
        if (name.equals("vm_graphic_create_canvas")) { kind.put(name, "SRC"); cpu.r[0] = gfx.createCanvas(argOf(cpu,0), argOf(cpu,1), fn217(argOf(cpu,2))); return; }
        if (name.equals("vm_graphic_get_canvas_buffer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.canvasBuffer(argOf(cpu,0)); return; }
        if (name.equals("vm_graphic_flush_layer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.flushLayers(gfx.layerList(argOf(cpu,0), argOf(cpu,1))); return; }
        if (name.equals("vm_graphic_flush_screen") || name.equals("vm_graphic_flush_buffer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.flushActiveLayer(); return; }
        if (name.equals("vm_graphic_fill_rect") || name.equals("vm_graphic_fill_rect_ex")) {
            kind.put(name, "SRC");
            int c5 = argOf(cpu,5), c6 = argOf(cpu,6);
            boolean c6ok = c6 >= 0 && c6 <= 65535, c5ok = c5 >= 0 && c5 <= 65535;
            int color = c6ok && (c5ok || c5 == 0) ? c6 : (c5 != 0 ? c5 : gfx.currentColor);
            cpu.r[0] = gfx.fillRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), color);
            return;
        }
        if (name.equals("vm_graphic_clear_layer_bg")) { kind.put(name, "SRC"); cpu.r[0] = gfx.clearLayerBg(argOf(cpu,0)); return; }
        if (name.equals("vm_create_timer") || name.equals("vm_create_timer_ex")) {
            kind.put(name, "SRC");
            int iv = argOf(cpu,0), cb = argOf(cpu,1);
            cpu.r[0] = (cb == 0 || timers.size() >= TIMER_LIMIT) ? -1 : registerTimer(iv, cb);
            return;
        }
        if (name.equals("vm_delete_timer") || name.equals("vm_delete_timer_ex")) {
            kind.put(name, "SRC");
            cpu.r[0] = timers.remove(argOf(cpu,0)) != null ? 0 : -1;
            return;
        }
        if (name.equals("vm_get_imei")) { kind.put(name, "SRC"); cpu.r[0] = systemAscii("imei", "000000000000000"); return; }
        if (name.equals("vm_get_imsi")) { kind.put(name, "SRC"); cpu.r[0] = systemAscii("imsi", "001010000000000"); return; }
        if (name.equals("vm_malloc")) { kind.put(name, "SRC"); cpu.r[0] = heap.malloc(argOf(cpu,0)); return; }
        if (name.equals("vm_calloc")) { kind.put(name, "SRC"); cpu.r[0] = heap.calloc(r0); return; }
        if (name.equals("vm_realloc")) { kind.put(name, "SRC"); cpu.r[0] = heap.realloc(r0, cpu.r[1]); return; }
        if (name.equals("vm_free")) { kind.put(name, "SRC"); heap.free(r0); cpu.r[0] = 0; return; }
        if (name.equals("vm_ascii_to_ucs2")) { kind.put(name, "SRC"); cpu.r[0] = asciiToUcs2(cpu); return; }
        if (name.equals("vm_file_open")) { kind.put(name, "SRC"); cpu.r[0] = fs.open(fileArg(r0), cpu.r[1]); return; }
        if (name.equals("vm_file_close")) { kind.put(name, "SRC"); cpu.r[0] = fs.close(r0); return; }
        if (name.equals("vm_file_commit")) { kind.put(name, "SRC"); cpu.r[0] = fs.commit(r0); return; }
        if (name.equals("vm_file_getfilesize")) {
            kind.put(name, "SRC");
            cpu.r[0] = fn2534(fs.size(r0), cpu.r[1]);
            return;
        }
        if (name.equals("vm_file_get_file_size")) {
            kind.put(name, "SRC");
            long sz = fs.size(r0);
            if (sz < 0) {
                String path = ucs2(r0, 512);
                sz = path.trim().length() == 0 ? -1 : fs.sizeByPath(path);
            }
            cpu.r[0] = fn2534(sz, cpu.r[1]);
            return;
        }
        if (name.equals("vm_file_read")) { kind.put(name, "SRC"); cpu.r[0] = fileRead(cpu); return; }
        if (name.equals("vm_file_write")) { kind.put(name, "SRC"); cpu.r[0] = fileWrite(cpu); return; }
        if (name.equals("vm_file_seek")) {
            kind.put(name, "SRC");
            // SDK bases: BASE_BEGIN=1, BASE_CURR=2, BASE_END=3 (vmio_sdk.h); GuestFs.seek takes 0=begin, 1=cur, 2=end.
            int base = cpu.r[2];
            int whence = base == 1 ? 0 : base == 2 ? 1 : base == 3 ? 2 : -1;
            cpu.r[0] = whence < 0 ? -1 : (fs.seek(r0, cpu.r[1], whence) != -1 ? 0 : -1);
            return;
        }
        if (name.equals("vm_file_tell")) {
            kind.put(name, "SRC");
            long t = fs.tell(r0);
            cpu.r[0] = (t >= 0 && t <= 2147483647L) ? (int) t : -1;
            return;
        }
        if (name.equals("vm_file_is_eof")) { kind.put(name, "SRC"); cpu.r[0] = fs.isEof(r0); return; }
        if (name.equals("vm_file_get_attributes")) { kind.put(name, "SRC"); cpu.r[0] = fs.attributes(ucs2(r0, 512)); return; }
        if (name.equals("vm_file_set_attributes")) { kind.put(name, "SRC"); cpu.r[0] = fs.setAttributes(ucs2(r0, 512), cpu.r[1]); return; }
        if (name.equals("vm_file_mkdir")) { kind.put(name, "SRC"); cpu.r[0] = fs.mkdir(ucs2(r0, 512)); return; }
        if (name.equals("vm_file_delete")) { kind.put(name, "SRC"); cpu.r[0] = fs.delete(ucs2(r0, 512)); return; }
        if (name.equals("vm_file_rmdir")) { kind.put(name, "SRC"); cpu.r[0] = fs.rmdir(ucs2(r0, 512)); return; }
        if (name.equals("vm_file_rename")) { kind.put(name, "SRC"); cpu.r[0] = fs.rename(ucs2(r0, 512), ucs2(cpu.r[1], 512)); return; }
        if (name.equals("vm_file_copy")) { kind.put(name, "SRC"); cpu.r[0] = fs.copy(ucs2(r0, 512), ucs2(cpu.r[1], 512)); return; }
        if (name.equals("vm_file_get_modify_time")) {
            kind.put(name, "SRC");
            long m = fs.modifyTimeSeconds(ucs2(r0, 512));
            if (m < 0 || m > 4294967295L) { cpu.r[0] = -1; return; }
            if (cpu.r[1] == 0) { cpu.r[0] = (int) m; return; }
            cpu.r[0] = fn2533(cpu.r[1], (int) m) ? 0 : -1;
            return;
        }
        if (name.equals("vm_find_first")) {
            kind.put(name, "SRC");
            GuestFs.Hit hit = fs.findFirst(ucs2(r0, 512));
            if (hit == null || cpu.r[1] == 0 || !writeUcs2(cpu.r[1], hit.name)) {
                if (hit != null) fs.findClose(hit.handle);
                cpu.r[0] = -1;
                return;
            }
            cpu.r[0] = hit.handle;
            return;
        }
        if (name.equals("vm_find_next")) {
            kind.put(name, "SRC");
            String nx = fs.findNext(r0);
            cpu.r[0] = nx != null && writeUcs2(cpu.r[1], nx) ? 0 : -1;
            return;
        }
        if (name.equals("vm_find_close")) { kind.put(name, "SRC"); cpu.r[0] = fs.findClose(r0); return; }
        if (name.equals("vm_graphic_canvas_set_trans_color")) {
            kind.put(name, "SRC");
            int v = cpu.r[1];
            cpu.r[0] = gfx.setCanvasTransparentColor(r0, v < 0 ? -1 : colorArg(v));
            return;
        }
        if (name.equals("vm_load_resource") || name.equals("vm_res_load")) { kind.put(name, "SRC"); cpu.r[0] = loadNamedResource(r0, cpu.r[1]); return; }
        if (name.equals("vm_get_resource_offset")) { kind.put(name, "SRC"); cpu.r[0] = resourceFind(readStringAuto(r0, 256)); return; }
        if (name.equals("vm_send_sms")) {
            // SMS billing (local, no network): MRE runtime returns -1 for every send.
            // The request is logged and refused; nothing is sent and no purchase or entitlement is granted.
            kind.put(name, "SRC");
            smsRequests++;
            if (smsLog.size() < 256) smsLog.addElement(Str.of("vm_send_sms #", Str.i(smsRequests), " refused (no SMS sent)"));
            cpu.r[0] = -1;
            return;
        }
        if (name.equals("vm_graphic_load_image_cf")) {
            // MRE SDK vmgraph.h: vm_graphic_load_image_cf(cf, img_data, img_len). The colour format is ignored:
            // decoded images are always RGB565, as for vm_graphic_load_image. MRE runtime does not register this name.
            kind.put(name, "SRC");
            loadImageAt(cpu.r[1], cpu.r[2], cpu);
            return;
        }
        if (name.equals("vm_graphic_load_image") || name.equals("vm_graphic_load_img")) {
            kind.put(name, "SRC");
            loadImageAt(r0, cpu.r[1], cpu);
            return;
        }
        if (name.equals("vm_graphic_get_image_buffer") || name.equals("vm_graphic_get_img_buffer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.getImageBuffer(r0); return; }
        // Surface release: same as releasing a canvas (the handle is freed).
        if (name.equals("vm_graph_release_surface")) { kind.put(name, "SRC"); cpu.r[0] = gfx.releaseCanvas(r0); return; }
        // Network is not available in the emulator: the async HTTP handle is refused (-1), as on a phone with no data.
        if (name.equals("vm_get_asyn_http_req_handle")) { kind.put(name, "SRC"); cpu.r[0] = -1; return; }
        if (name.equals("vm_graphic_release_image") || name.equals("vm_graphic_release_canvas")) { kind.put(name, "SRC"); cpu.r[0] = gfx.releaseCanvas(r0); return; }
        if (name.equals("vm_graphic_set_clip")) { kind.put(name, "SRC"); cpu.r[0] = gfx.setClip(r0, cpu.r[1], cpu.r[2], cpu.r[3]); return; }
        if (name.equals("vm_graphic_reset_clip")) { kind.put(name, "SRC"); cpu.r[0] = gfx.resetClip(); return; }
        if (name.equals("vm_graphic_set_layer_clip")) {
            kind.put(name, "SRC");
            cpu.r[0] = gfx.setLayerClip(r0, (short) argOf(cpu, 1), (short) argOf(cpu, 2), (short) argOf(cpu, 3), (short) argOf(cpu, 4));
            return;
        }
        if (name.equals("vm_graphic_reset_layer_clip")) { kind.put(name, "SRC"); cpu.r[0] = gfx.resetLayerClip(r0); return; }
        if (name.equals("vm_graphic_blt") || name.equals("vm_graphic_blt_ex")) {
            kind.put(name, "SRC");
            cpu.r[0] = gfx.blt(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), argOf(cpu,6), argOf(cpu,7));
            return;
        }
        if (name.equals("vm_get_vm_tag")) { kind.put(name, "SRC"); cpu.r[0] = vmGetTag(r0, cpu.r[1], cpu.r[2], cpu.r[3]); if (cpu.r[1] == 0x27 && cpu.r[0] == VmTag.NOT_FOUND) urlTagMissing = true; return; }   // 
        if (name.equals("vm_get_exec_filename")) {
            kind.put(name, "SRC");
            String ex = executableName;
            // SDK: the filename is written as UCS2 (two bytes per character, zero terminator).
            if (r0 == 0 || !mem.mapped(r0, (ex.length() + 1) * 2)) { cpu.r[0] = -1; return; }
            for (int i = 0; i < ex.length(); i++) { int c = ex.charAt(i) & 0xFFFF; mem.w8(r0 + 2 * i, c & 255); mem.w8(r0 + 2 * i + 1, c >> 8); }
            mem.w8(r0 + 2 * ex.length(), 0);
            mem.w8(r0 + 2 * ex.length() + 1, 0);
            cpu.r[0] = 0;
            return;
        }
        if (name.equals("vm_get_disk_free_space")) {
            kind.put(name, "SRC");
            String root = (r0 != 0 && mem.mapped(r0, 2)) ? ucs2(r0, 260) : "C:\\";
            cpu.r[0] = (int) fs.freeSpace(root);
            return;
        }
        // ---- APIs ported from MRE runtime (registration lines noted in docs/STAGE10_5.md) ----
        if (name.equals("vm_exit_app")) { kind.put(name, "SRC"); exitRequested = true; exitCode = r0; cpu.r[0] = 0; return; }
        if (name.equals("vm_initialize_screen_buffer") || name.equals("vm_dd_initialize_clip_rect")) {
            kind.put(name, "SRC"); cpu.r[0] = gfx.ensureScreenLayer() != Gfx.NONE ? 0 : -1; return;
        }
        if (name.equals("vm_graphic_setcolor")) {
            kind.put(name, "SRC"); if (r0 >= 0 && r0 <= 65535) gfx.currentColor = r0; cpu.r[0] = 0; return;
        }
        if (name.equals("vm_graphic_get_frame_number")) { kind.put(name, "SRC"); cpu.r[0] = gfx.flushCount; return; }
        if (name.equals("vm_graphic_line")) {
            kind.put(name, "SRC");
            cpu.r[0] = gfx.drawLine(r0, argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), teColor(argOf(cpu,5)));
            return;
        }
        if (name.equals("vm_graphic_line_ex")) {
            kind.put(name, "SRC");
            int c5 = argOf(cpu,5);
            cpu.r[0] = gfx.drawLine(r0, argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), c5 != 0 ? teColor(c5) : gfx.currentColor);
            return;
        }
        if (name.equals("vm_graphic_create_layer_ex")) {
            kind.put(name, "SRC");
            cpu.r[0] = gfx.createLayerExternal(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), fn217(argOf(cpu,4)), argOf(cpu,6));
            return;
        }
        if (name.equals("vm_get_malloc_stat")) {
            kind.put(name, "SRC");
            if (mallocStatBlock == 0) mallocStatBlock = heap.calloc(28);
            if (mallocStatBlock == 0) { cpu.r[0] = 0; return; }
            int S = mallocStatBlock;
            mem.w32(S + 0, (int) heap.allocationCalls);
            mem.w32(S + 4, (int) heap.freeCalls);
            mem.w32(S + 8, (int) heap.allocatedBytes);
            mem.w32(S + 12, (int) heap.peakAllocatedBytes);
            mem.w32(S + 16, (int) heap.failedAllocations);
            mem.w32(S + 20, heap.lastFailedRequest);
            mem.w32(S + 24, (int) heap.freeBytes());
            cpu.r[0] = S;
            return;
        }
        if (name.equals("vm_get_filename")) {
            kind.put(name, "SRC");
            String f = fs.filename(ucs2(r0, 512));
            cpu.r[0] = (f != null && writeUcs2(argOf(cpu,1), f)) ? 0 : -1;
            return;
        }
        if (name.equals("vm_chset_convert")) { kind.put(name, "SRC"); cpu.r[0] = charsetConvert(cpu); return; }
        if (name.equals("vm_get_res_header")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        if (name.equals("vm_get_language")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        if (name.equals("vm_get_language_ssc")) {              // archive: writes "*#0033#" (8-bit) to the buffer, returns it
            kind.put(name, "SRC");
            int buf = argOf(cpu, 0); String ssc = "*#0033#";
            if (buf != 0 && mem.mapped(buf, ssc.length() + 1)) {
                for (int i = 0; i < ssc.length(); i++) mem.w8(buf + i, ssc.charAt(i));
                mem.w8(buf + ssc.length(), 0);
                cpu.r[0] = 0;   // SDK (vmchset_sdk.h): returns the index of the current language, not a pointer
            } else cpu.r[0] = 0;
            return;
        }
        if (name.equals("vm_has_sim_card") || name.equals("vm_get_sim_card_status")) { kind.put(name, "SRC"); cpu.r[0] = 1; return; }
        if (name.equals("vm_is_support_wifi") || name.equals("vm_wifi_is_connected")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        // Battery level: a fixed 80% as in fpmre (the emulator has no battery to report).
        if (name.equals("vm_get_battery_level")) { kind.put(name, "SRC"); cpu.r[0] = 80; return; }
        if (name.equals("vm_graphic_set_pixel")) {
            kind.put(name, "SRC"); cpu.r[0] = gfx.setPixel(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), teColor(argOf(cpu,3))); return;
        }
        if (name.equals("vm_graphic_set_pixel_ex")) {
            kind.put(name, "SRC"); int c3 = argOf(cpu,3);
            cpu.r[0] = gfx.setPixel(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), c3 != 0 ? teColor(c3) : gfx.currentColor); return;
        }
        if (name.equals("vm_graphic_rect") || name.equals("vm_graphic_rect_ex")) {
            kind.put(name, "SRC"); int c5 = argOf(cpu,5);
            cpu.r[0] = gfx.drawRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), c5 != 0 ? teColor(c5) : gfx.currentColor);
            return;
        }
        // Colour-format (_cf) variants, ported from The cf flag is ignored, as in MRE runtime.
        if (name.equals("vm_graphic_create_canvas_cf")) {         // (cf, w, h): canvas without transparency
            kind.put(name, "SRC"); cpu.r[0] = gfx.createCanvas(argOf(cpu,1), argOf(cpu,2), -1); return;
        }
        if (name.equals("vm_graphic_create_layer_cf")) {          // (cf, x, y, w, h, trans-ptr, -, buf, size)
            kind.put(name, "SRC");
            int x = argOf(cpu,1), y = argOf(cpu,2), w = argOf(cpu,3), h = argOf(cpu,4);
            int tp = argOf(cpu,5), buf = argOf(cpu,7), size = argOf(cpu,8);
            int trans = -1;
            if (tp != 0 && mem.mapped(tp, 4)) {                   // RGB bytes at tp+1..tp+3, as in 
                trans = ((mem.r8(tp + 1) >> 3) << 11) | ((mem.r8(tp + 2) >> 2) << 5) | (mem.r8(tp + 3) >> 3);
            }
            boolean extOk = buf != 0 && w > 0 && h > 0 && size >= w * h * 2 && mem.mapped(buf, size);
            cpu.r[0] = gfx.createLayerExternal(x, y, w, h, trans, extOk ? buf : 0); return;
        }
        if (name.equals("vm_graphic_roundrect_cf")) {
            kind.put(name, "SRC"); int c6 = argOf(cpu,6);
            cpu.r[0] = gfx.drawRoundRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), c6 != 0 ? teColor(c6) : gfx.currentColor);
            return;
        }
        if (name.equals("vm_graphic_fill_roundrect_cf")) {
            kind.put(name, "SRC"); int c6 = argOf(cpu,6);
            cpu.r[0] = gfx.fillRoundRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), c6 != 0 ? teColor(c6) : gfx.currentColor);
            return;
        }
        if (name.equals("vm_graphic_roundrect")) {
            kind.put(name, "SRC"); int c6 = argOf(cpu,6);
            cpu.r[0] = gfx.drawRoundRect(argOf(cpu,0), argOf(cpu,1), argOf(cpu,2), argOf(cpu,3), argOf(cpu,4), argOf(cpu,5), c6 != 0 ? teColor(c6) : gfx.currentColor);
            return;
        }
        if (name.equals("vm_graphic_fill_polygon") || name.equals("vm_graphic_polygon")) {
            kind.put(name, "SRC");
            int b = argOf(cpu,1);
            int cnt = Math.min(Math.max(argOf(cpu,2), 0), 4096);
            if (b == 0 || cnt < 3 || !mem.mapped(b, cnt * 4)) { cpu.r[0] = -1; return; }
            int[] xs = new int[cnt], ys = new int[cnt];
            for (int k = 0; k < cnt; k++) {
                xs[k] = (short) mem.r16(b + k * 4);
                ys[k] = (short) mem.r16(b + k * 4 + 2);
            }
            cpu.r[0] = name.equals("vm_graphic_fill_polygon")
                    ? gfx.fillPolygon(argOf(cpu,0), xs, ys, gfx.currentColor)
                    : gfx.strokePolygon(argOf(cpu,0), xs, ys, gfx.currentColor);
            return;
        }
        if (name.equals("vm_ucs2_to_ascii")) { kind.put(name, "SRC"); cpu.r[0] = ucs2ToAscii(cpu); return; }
        if (name.equals("vm_ucs2_to_gb2312")) { kind.put(name, "SRC"); cpu.r[0] = ucs2ToGb2312(cpu); return; }
        if (name.equals("vm_resource_get_data") || name.equals("vm_resource_get_data_from_file")) { kind.put(name, "SRC"); cpu.r[0] = resourceGetData(cpu); return; }
        if (name.equals("vm_sim_get_active_sim_card") || name.equals("vm_set_active_sim_card")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        if (name.equals("vm_is_support_pen_touch")) { kind.put(name, "SRC"); cpu.r[0] = 1; return; }
        if (name.equals("vm_appmgr_get_installed_list")) {          // : empty list
            kind.put(name, "SRC");
            int f = argOf(cpu, 2);
            if (f != 0 && mem.mapped(f, 4)) mem.w32(f, 0);
            cpu.r[0] = 0;
            return;
        }
        if (name.equals("vm_appmgr_get_install_info")) {            // : zeroed 64-byte record
            kind.put(name, "SRC");
            int f = argOf(cpu, 1);
            if (f != 0 && mem.mapped(f, 64)) for (int b = 0; b < 64; b++) mem.w8(f + b, 0);
            cpu.r[0] = 0;
            return;
        }
        if (name.equals("vm_get_resource_offset_from_file")) {      // 
            kind.put(name, "SRC");
            int a0 = argOf(cpu, 0), a1 = argOf(cpu, 1);
            // The file name may be UCS2 with a drive, or 8-bit (e.g. "Gold Miner.vxp"); pick the argument that looks like a file.
            String fn0 = fileArg(a0), fn1 = fileArg(a1);
            boolean first = looksLikeFile(fn0) || (!looksLikeFile(fn1) && isDrivePath(a0));
            String fname = first ? fn0 : fn1;
            int nameAddr = first ? a1 : a0;
            if (!looksLikeFile(fname)) { cpu.r[0] = -1; return; }
            byte[] file = fs.readAll(fname, 1 << 22);
            if (file == null) { cpu.r[0] = -1; return; }
            String want = cstring(nameAddr, 256);
            int off = -1;
            try {
                RawImage img = RawImage.parse(file);
                RawImage.Resource[] rs = RawImage.parseResources(img.resources);
                // The resource blob is the tail of the file (after the zlib/LZMA streams): report the offset from the file start.
                int blobStart = file.length - img.resources.length;
                for (int i = 0; i < rs.length; i++) if (rs[i].name.equals(want)) { off = blobStart + rs[i].offset; break; }
            } catch (RuntimeException e) {
                off = -1;                                           // not a resource container
            }
            cpu.r[0] = off;
            return;
        }
        if (name.equals("vm_query_operator_code")) {                // : fixed code "00101"
            kind.put(name, "SRC");
            int f = argOf(cpu, 0);
            String code = "00101";
            if (f != 0 && mem.mapped(f, code.length() + 1)) {
                for (int w = 0; w < code.length(); w++) mem.w8(f + w, code.charAt(w));
                mem.w8(f + code.length(), 0);
                cpu.r[0] = 0;
            } else {
                cpu.r[0] = -1;
            }
            return;
        }
        if (name.equals("vm_graphic_getcolor")) { kind.put(name, "SRC"); cpu.r[0] = gfx.currentColor; return; }  // 
        if (name.equals("vm_graphic_is_r2l_state")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }             // left-to-right text only
        if (name.equals("vm_global_get_max_alloc_size")) {          // 
            kind.put(name, "SRC"); cpu.r[0] = (int) Math.min(heap.largestFreeBlock(), 2147483647L); return;
        }
        if (name.equals("vm_get_mre_total_mem_size")) {             // 
            kind.put(name, "SRC"); cpu.r[0] = (int) Math.min(heap.capacity(), 2147483647L); return;
        }
        if (name.equals("vm_res_init")) {                           // 
            kind.put(name, "SRC"); cpu.r[0] = resourceBlobSize > 0 ? 0 : -1; return;
        }
        if (name.equals("vm_open_wap_url")) { kind.put(name, "SRC"); cpu.r[0] = -1; return; }   // 
        if (name.equals("vm_dd_set_clip")) {                        // 
            kind.put(name, "SRC");
            int x = argOf(cpu,0), y = argOf(cpu,1), w = argOf(cpu,2), h = argOf(cpu,3);
            cpu.r[0] = gfx.setClip(x, y, x + w - 1, y + h - 1);
            return;
        }
        if (name.equals("vm_dd_reset_clip")) { kind.put(name, "SRC"); cpu.r[0] = gfx.resetClip(); return; }   // 
        if (name.equals("vm_dd_active_layer")) { kind.put(name, "SRC"); cpu.r[0] = gfx.activeLayer(argOf(cpu,0)); return; }  // 
        // Volume: the game sets a value and reads it back. Nothing is played through a volume level.
        if (name.equals("vm_set_volume")) { kind.put(name, "SRC"); volumeLevel = argOf(cpu, 0); cpu.r[0] = 0; return; }
        if (name.equals("vm_get_volume")) { kind.put(name, "SRC"); cpu.r[0] = volumeLevel; return; }
        if (name.equals("vm_set_key_tone_state")) {   // stores the state the game chose; no sound is played
            kind.put(name, "SRC"); keyToneState = argOf(cpu, 0); cpu.r[0] = 0; return;
        }
        if (name.equals("vm_get_key_tone_state")) { kind.put(name, "SRC"); cpu.r[0] = keyToneState; return; }
        // Capability queries: the emulator targets a keypad phone with no pen, GPS sensor, camera or Wi-Fi.
        if (name.equals("vm_is_support_keyborad")) { kind.put(name, "SRC"); cpu.r[0] = 1; return; }
        if (name.equals("vm_is_support_pen_touch") || name.equals("vm_is_finger_touch_version")
                || name.equals("vm_is_support_gsensor") || name.equals("vm_is_support_camera_sensor")
                || name.equals("vm_is_support_wifi")) { kind.put(name, "SRC"); cpu.r[0] = 0; return; }
        if (NOOP.contains(name)) { kind.put(name, "NOOP"); cpu.r[0] = 0; return; }
        if (known.contains(name)) {
            kind.put(name, "UNIMPLEMENTED");
            throw new UnsupportedApi(name, new StringBuffer().append("unimplemented API ").append(name)
                    .append(" (MRE runtime registers it; not ported) at r0=0x").append(Str.hex(r0))
                    .append(" r1=0x").append(Str.hex(cpu.r[1]))
                    .append(" r2=0x").append(Str.hex(cpu.r[2]))
                    .append(" lr=0x").append(Str.hex(cpu.r[14])).toString());
        }
        kind.put(name, "COMPAT");
        compatCalls++;
        cpu.r[0] = 0;
    }

    /** fn_88: clamp 0..255. */
    /** te: 16-bit colour, or a pointer to a colour struct (jr). */
    int teColor(int v) {
        if (v >= 0 && v <= 65535) return v & 0xFFFF;
        if (v >= 1048576 && mem.mapped(v, 2)) return colorArg(v) & 0xFFFF;
        return v & 0xFFFF;
    }

    /** charsetConvertCompat: 0 on success, -1 when a pointer is unmapped. */
    int charsetConvert(Cpu cpu) {
        int t = cpu.r[0], r = cpu.r[1], n = cpu.r[2], a = cpu.r[3];
        if (!mem.mapped(n, 1) || !mem.mapped(a, 1)) return -1;
        boolean o = mem.mapped(n, 4) && mem.r8(n + 1) == 0 && mem.r8(n + 3) == 0;
        boolean l = r == 38 || (!o && r != t);
        int u = n, c = a, h = 0;
        if (l) {
            while (h < 2047 && mem.mapped(u, 1) && mem.mapped(c, 2)) {
                int ch = mem.r8(u);
                u++;
                mem.w16(c, ch);
                c += 2;
                if (ch == 0) break;
                h++;
            }
            int d = a + h * 2;
            if (mem.mapped(d, 2)) mem.w16(d, 0);
        } else {
            while (h < 2047 && mem.mapped(u, 2) && mem.mapped(c, 1)) {
                int ch = mem.r16(u);
                u += 2;
                if (ch == 0) { mem.w8(c, 0); break; }
                mem.w8(c, ch >= 1 && ch <= 255 ? ch : 63);
                c++;
                h++;
            }
            int d = a + h;
            if (mem.mapped(d, 1)) mem.w8(d, 0);
        }
        return 0;
    }

    /** ge: UCS-2 path that starts with a drive letter C: or E: (either case). */
    boolean isDrivePath(int p) {
        if (p == 0 || !mem.mapped(p, 6)) return false;
        String f = ucs2(p, 260);
        return f.length() >= 2 && f.charAt(1) == ':' && (f.charAt(0) == 'C' || f.charAt(0) == 'E' || f.charAt(0) == 'c' || f.charAt(0) == 'e');
    }

    /** clamp(x, 0, 1<<20) as Nt in */
    static int clampLimit(int v) { return v < 0 ? 0 : v > (1 << 20) ? (1 << 20) : v; }

    /** Reverse of GbTable: UCS-2 unit -> GB2312 pair (lead << 8 | trail). Built once, on first use. */
    private static IntMap gbByUnit;
    static IntMap gbByUnitForTests() { return gbByUnit(); }

    static IntMap gbByUnit() {
        if (gbByUnit == null) {
            IntMap m = new IntMap();
            for (int lead = 0xA1; lead <= 0xF7; lead++) {
                for (int trail = 0xA1; trail <= 0xFE; trail++) {
                    int u = GbTable.unit(lead, trail);
                    if (u != 0xFFFD && !m.containsKey(u)) m.put(u, new Integer((lead << 8) | trail));
                }
            }
            gbByUnit = m;
        }
        return gbByUnit;
    }

    /**
     * vm_ucs2_to_gb2312 (MRE SDK): UCS-2 string at r2 -> GB2312 bytes at r0, limit r1, NUL-terminated.
     * ASCII stays one byte; characters with a GB2312 code (Cyrillic, Greek, Chinese) become two bytes;
     * anything else becomes '?'. MRE runtime compatibility path (ucs2ToAscii) turned every value above 255 into '?'.
     */
    int ucs2ToGb2312(Cpu cpu) {
        int dst = cpu.r[0];
        int rLim = clampLimit(cpu.r[1]);
        int src = cpu.r[2];
        if (!mem.mapped(dst, 1) || !mem.mapped(src, 2)) return 0;
        int maxOut = rLim > 0 ? Math.max(rLim - 1, 0) : 2047;
        IntMap table = gbByUnit();
        int o = src, w = dst, out = 0;
        while (mem.mapped(o, 2)) {
            int c = mem.r16(o);
            o += 2;
            if (c == 0) break;
            int[] bytes;
            if (c < 0x80) {
                bytes = new int[] { c };
            } else {
                Object pair = table.get(c);
                bytes = pair == null ? new int[] { 0x3F } : new int[] { ((Integer) pair).intValue() >> 8, ((Integer) pair).intValue() & 0xFF };
            }
            if (out + bytes.length > maxOut) break;
            for (int i = 0; i < bytes.length; i++) mem.w8(w++, bytes[i]);
            out += bytes.length;
        }
        if (mem.mapped(w, 1)) mem.w8(w, 0);
        return out;
    }

    /** ucs2ToAsciiCompat: UCS-2 to 8-bit, values above 255 become '?'. MRE runtime uses it for vm_ucs2_to_gb2312 too. */
    int ucs2ToAscii(Cpu cpu) {
        int t = cpu.r[0];
        int rLim = clampLimit(cpu.r[1]);
        int n = cpu.r[2];
        if (!mem.mapped(t, 1) || !mem.mapped(n, 2)) return 0;
        int a = rLim > 0 ? Math.max(rLim - 1, 0) : 2047;
        int o = n, l = t, u = 0;
        while (u < a && mem.mapped(o, 2) && mem.mapped(l, 1)) {
            int c = mem.r16(o);
            o += 2;
            if (c == 0) { mem.w8(l, 0); return u; }
            mem.w8(l, c >= 1 && c <= 255 ? c : 63);
            l++;
            u++;
        }
        if (mem.mapped(l, 1)) mem.w8(l, 0);
        return u;
    }

    /** resourceGetData: copies size bytes of the resource blob (mapped at 0x50000000). Returns size or -1. */
    int resourceGetData(Cpu cpu) {
        int t = cpu.r[0], r = cpu.r[1], n = cpu.r[2];
        boolean inRange = r >= 0 && n >= 0 && r + n <= resourceBlobSize;
        boolean dstOk = n == 0 || (t != 0 && mem.mapped(t, n));
        if (!inRange || !dstOk) return -1;
        if (n > 0) {
            int src = 0x50000000 + r;
            if (!mem.mapped(src, n)) return -1;
            for (int i = 0; i < n; i++) mem.w8(t + i, mem.r8(src + i));
        }
        return n;
    }

    static int fn88(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    /** fn_89: RGB888 -> RGB565 (round to nearest on each channel). */
    static int fn89(int r, int g, int b) { return Gfx.rgb565(r, g, b); }

    /**
     * fn_222: colour argument. A pointer to an RGBA struct when mapped and the
     * alpha-word is set, otherwise the low 16 bits of the value itself.
     */
    int colorArg(int p) {
        if (!mem.mapped(p, 2)) return p & 0xFFFF;
        int v16 = mem.r16(p);
        if (mem.mapped(p, 4) && mem.r16(p + 2) != 0) {
            int a = mem.r8(p), r = mem.r8(p + 1), g = mem.r8(p + 2), b = mem.r8(p + 3);
            if ((a == 255 || a == 0) && (r != 0 || g != 0 || b != 0)) return fn89(r, g, b);
        }
        return v16;
    }

    /** Resource blob: named table and blob size. */
    public RawImage.Resource[] namedResources = new RawImage.Resource[0];
    public int resourceBlobSize;

    /** installElfVmResources: named table from .vm_res, blob = section and the rest of the file. */
    public void installElfResources(byte[] blob, int sectionOffset) {
        resourceBlobSize = blob.length;
        namedResources = ElfLoader.parseVmRes(blob, sectionOffset);
        if (blob.length > 0 && !mem.mapped(RawImage.RES_BASE, blob.length)) {
            int padded = (blob.length + 4095) & ~4095;
            byte[] copy = new byte[padded];
            System.arraycopy(blob, 0, copy, 0, blob.length);
            mem.load(RawImage.RES_BASE, copy, false);
        }
    }

    public void installResources(byte[] blob) {
        resourceBlobSize = blob.length;
        namedResources = RawImage.parseResources(blob);
    }

    /** Shared body of vm_graphic_load_image: copies the encoded image out of guest memory, caches resource images. */
    private void loadImageAt(int r0, int len, Cpu cpu) {
        if (r0 == 0 || len <= 0 || len > 33554432 || !mem.mapped(r0, len)) { cpu.r[0] = 0; return; }
        // Images read from the read-only resource blob are reused while their canvas is alive: the games
        // reload the same sprite every frame and do not always release it, which exhausts the 1.5 MiB arena.
        boolean fromResource = r0 >= 0x50000000 && r0 - 0x50000000 < resourceBlobSize;
        if (fromResource) {
            Object e = resourceImageCache.get(r0);
            if (e instanceof int[]) {
                int[] ent = (int[]) e;
                if (ent[0] == len && gfx.canvas(ent[1]) != null) { cpu.r[0] = ent[1]; return; }
            }
        }
        byte[] img = new byte[len];
        for (int i = 0; i < len; i++) img[i] = (byte) mem.r8(r0 + i);
        cpu.r[0] = gfx.loadImage(img);
        if (fromResource && cpu.r[0] != 0) resourceImageCache.put(r0, new int[]{len, cpu.r[0]});
    }

    /**
     * vm_get_vm_tag(short *filename, int tag, void *buf, int *buf_size), SDK vmgettag.c.
     * Only the running application's own package can be read; other names return GET_TAG_FILE_ERROR.
     * buf == NULL reports the value length in *buf_size; otherwise the value is copied when it fits.
     */
    int vmGetTag(int fileNamePtr, int tag, int buf, int sizePtr) {
        if (sizePtr == 0 || !mem.mapped(sizePtr, 4)) return VmTag.ERROR;
        if (fileNamePtr == 0) return VmTag.FILE_ERROR;
        String want = ucs2(fileNamePtr, 260);
        if (!want.equalsIgnoreCase(executableName)) return VmTag.FILE_ERROR;
        VmTag.Result r = VmTag.find(packageBytes, tag);
        if (r.status != VmTag.TRUE) return r.status;
        int len = r.value.length;
        if (buf == 0) { mem.w32(sizePtr, len); return VmTag.TRUE; }
        if (!mem.mapped(buf, len)) return VmTag.ERROR;
        if (mem.r32(sizePtr) < len) return VmTag.INSUFFICIENT_BUF;
        for (int i = 0; i < len; i++) mem.w8(buf + i, r.value[i] & 255);
        return VmTag.TRUE;
    }

    /** readStringAuto: UCS-2 when the bytes look like one ASCII char followed by NUL, twice; else C string. */
    String readStringAuto(int p, int max) {
        if (p == 0 || !mem.mapped(p, 1)) return "";
        boolean ucs2 = false;
        if (mem.mapped(p, 4)) {
            int a = mem.r8(p), b = mem.r8(p + 1), c = mem.r8(p + 2), d = mem.r8(p + 3);
            ucs2 = a >= 32 && a <= 126 && b == 0 && c >= 32 && c <= 126 && d == 0;
        }
        return ucs2 ? ucs2(p, max) : cstring(p, max);
    }

    /** loadNamedResource: returns blob address or 0; writes the size to sizePtr. */
    int loadNamedResource(int namePtr, int sizePtr) {
        if (sizePtr != 0 && !mem.mapped(sizePtr, 4)) return 0;
        String name = readStringAuto(namePtr, 256);
        int i = namedResourceIndex(name);
        if (i >= 0) {
            RawImage.Resource r = namedResources[i];
            if (sizePtr != 0) mem.w32(sizePtr, r.size);
            return 0x50000000 + r.offset;   // as in 12.14: the game reads the resource in place
        }
        if (sizePtr != 0) mem.w32(sizePtr, 0);
        return 0;
    }

    /**
     * Index of the named resource that is inside the blob, or -1. An exact name match wins;
     * otherwise the name is matched without regard to ASCII case, since games request names
     * such as TWEAKS.ARRAY for entries stored as tweaks.array (both occur in the same table).
     */
    int namedResourceIndex(String name) {
        int ci = -1;
        for (int i = 0; i < namedResources.length; i++) {
            RawImage.Resource r = namedResources[i];
            if (r.offset < 0 || r.size < 0 || (long) r.offset + r.size > resourceBlobSize) continue;
            if (r.name.equals(name)) return i;
            if (ci < 0 && r.name.equalsIgnoreCase(name)) ci = i;
        }
        return ci;
    }

    /** resourceFind: offset of the named resource, or -1. */
    int resourceFind(String name) {
        int i = namedResourceIndex(name);
        return i < 0 ? -1 : namedResources[i].offset;
    }

    /** fn_2533: writes a 32-bit value at ptr when mapped. */
    boolean fn2533(int ptr, int value) {
        if (ptr == 0 || !mem.mapped(ptr, 4)) return false;
        mem.w32(ptr, value);
        return true;
    }

    /** fn_2534: writes size to the out pointer; -1 when size is missing (negative), above 32 bits, or the pointer is bad. */
    int fn2534(long size, int ptr) {
        if (size < 0 || size > 4294967295L) return -1;
        return fn2533(ptr, (int) size) ? 0 : -1;
    }

    /** writeUcs2: UCS-2 string plus terminator; false when the target is not mapped. */
    boolean writeUcs2(int dst, String str) {
        if (dst == 0 || !mem.mapped(dst, (str.length() + 1) * 2)) return false;
        int a = dst;
        for (int i = 0; i < str.length(); i++) { mem.w16(a, str.charAt(i) & 0xFFFF); a += 2; }
        mem.w16(a, 0);
        return true;
    }

    /** vm_file_read: validates buffer and out pointer, returns 0 or -1. */
    int fileRead(Cpu cpu) {
        int h = cpu.r[0], buf = cpu.r[1], len = cpu.r[2], out = cpu.r[3];
        boolean ok = len >= 0 && len <= GuestFs.IO_LIMIT
                && (len == 0 || (buf != 0 && mem.mapped(buf, len)))
                && (out == 0 || mem.mapped(out, 4));
        byte[] data = ok ? fs.read(h, len) : null;
        if (data == null) { fn2533(out, 0); return -1; }
        for (int i = 0; i < data.length; i++) mem.w8(buf + i, data[i] & 0xFF);
        fn2533(out, data.length);
        return 0;
    }

    /** vm_file_write: returns 0 or -1 and writes the byte count to out. */
    int fileWrite(Cpu cpu) {
        int h = cpu.r[0], buf = cpu.r[1], len = cpu.r[2], out = cpu.r[3];
        boolean ok = len >= 0 && len <= GuestFs.IO_LIMIT
                && (len == 0 || (buf != 0 && mem.mapped(buf, len)))
                && (out == 0 || mem.mapped(out, 4));
        int ret = -1;
        if (ok) {
            byte[] data = new byte[len];
            for (int i = 0; i < len; i++) data[i] = (byte) mem.r8(buf + i);
            ret = fs.write(h, data);
        }
        fn2533(out, Math.max(0, ret));
        return ret >= 0 ? 0 : -1;
    }

    /** Per-handle property blocks block per image handle). */
    private final IntMap imgPropBlocks = new IntMap();

    /** imgProperty: writes the 24-byte block and returns its address, or 0. */
    /**
     * vm_graphic_get_img_property(hcanvas, frame_index), SDK vmddraw.c: returns a pointer to ONE static
     * struct frame_prop that is overwritten on every call. It is not heap memory: the game must not and
     * cannot free it, and an earlier pointer is only valid until the next call. frame_index 0 is invalid
     * (NULL). The block lives in its own mapped region outside the guest heap, so vm_free() on it is a no-op.
     */
    static final int FRAME_PROP_BASE = 0x3F000000;
    int imgProperty(int h, int frameIndex) {
        if (frameIndex == 0) return 0;
        int w = gfx.imageWidth(h), ht = gfx.imageHeight(h);
        if (w <= 0 || ht <= 0) return 0;
        if (!mem.mapped(FRAME_PROP_BASE, 32)) mem.map(FRAME_PROP_BASE, 4096, false);
        int a = FRAME_PROP_BASE;
        mem.w8(a + 0, 1);            // flag
        mem.w8(a + 1, 0);            // is_resize
        mem.w16(a + 2, 0);           // left
        mem.w16(a + 4, 0);           // top
        mem.w16(a + 6, w);           // width
        mem.w16(a + 8, ht);          // height
        mem.w16(a + 10, 0);          // delay_time
        mem.w8(a + 12, 0);           // trans_color_index
        mem.w16(a + 14, 0);          // trans_color
        mem.w32(a + 16, w * ht * 2); // offset (RGB565 frame size)
        return a;
    }

    /**
     * gbToUcs2Compat. r1 is the output limit in UCS-2 units, r2 the source; a limit below 2 means
     * "default" (4096 input bytes, 1023 output units). Input stops at the first zero byte.
     */
    int gb2312ToUcs2(int dst, int lenArg, int src) {
        if (!mem.mapped(dst, 2) || !mem.mapped(src, 1)) return 0;
        int maxIn = lenArg >= 2 ? lenArg : 4096;
        int maxOut = lenArg >= 2 ? Math.max(lenArg / 2 - 1, 0) : 1023;
        int n = 0;
        while (n < maxIn && mem.mapped(src + n, 1) && mem.r8(src + n) != 0) n++;
        int[] in = new int[n];
        for (int i = 0; i < n; i++) in[i] = mem.r8(src + i);
        int[] units = new int[n];
        int u = 0;
        for (int i = 0; i < n; ) {
            int b = in[i];
            if (b < 0x80) { units[u++] = b; i++; continue; }
            if (i + 1 < n && b >= 0x81) { units[u++] = GbTable.unit(b, in[i + 1]); i += 2; }
            else { units[u++] = 0xFFFD; i++; }
        }
        int h = 0, c = dst;
        for (int d = 0; d < u && h < maxOut && mem.mapped(c, 2); d++) {
            mem.w16(c, units[d]);
            c += 2;
            h++;
        }
        if (mem.mapped(c, 2)) mem.w16(c, 0);
        return h;
    }
}
