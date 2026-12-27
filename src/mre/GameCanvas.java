package mre;

import javax.microedition.lcdui.*;
import vxp.GameSession;

/**
 * Shows one running game on the whole device screen (scaled, aspect kept).
 *
 * Threading: every call into GameSession happens under one lock (lock). The game thread applies queued key
 * events and pumps the clock; the UI thread only queues keys and paints. The canvas has no commands, so the
 * soft keys reach the game (codes -6 and -7). The game ends by its own exit, or by an error; both go to
 * the listener once, through the generation check in MreLauncher.
 */
public class GameCanvas extends Canvas implements Runnable {
    public interface Listener {
        void gameStopped(String reason);
    }

    private static final int FRAME_MS = 20;
    /** Frame presentation cap: at most one repaint per this many ms (about 30 frames per second). */
    static final int PRESENT_MIN_MS = 33;
    private long lastPresentMs;
    private boolean framePending;
    private final Object lock = new Object();
    private final GameSession session;
    private final MidpAudio audio;
    private final Listener listener;
    private final KeyQueue keys = new KeyQueue();
    private final int[] keyOut = new int[2];
    private final int[] lut5 = new int[32];
    private final int[] lut6 = new int[64];
    private Layout layout;
    private int[] rowBuf;
    private volatile boolean running;
    private boolean halted;
    private int lastFlush = -1;
    private Thread worker;
    private boolean workerAlive;   // CLDC has no Thread.join(long); run() clears this on exit

    public GameCanvas(GameSession session, MidpAudio audio, Listener listener) {
        this.session = session;
        this.audio = audio;
        this.listener = listener;
        for (int i = 0; i < 32; i++) lut5[i] = (i << 3) | (i >> 2);
        for (int i = 0; i < 64; i++) lut6[i] = (i << 2) | (i >> 4);
    }

    /** Starts (or restarts after a pause) the game clock and the music. */
    public void start() {
        synchronized (lock) {
            if (running || halted) return;
            running = true;
            worker = new Thread(this);
            workerAlive = true;
        }
        audio.midiResume();
        worker.start();
    }

    /** Stops the clock and pauses the music, keeping the game. */
    public void pause() {
        synchronized (lock) {
            if (!running) return;
            running = false;
        }
        waitWorker();
        audio.midiPause();
    }

    /**
     * Stops the game for good without calling the listener. Waits for the game thread to leave, unless the
     * caller is that thread. After this the session may be closed by the caller.
     */
    public void halt() {
        synchronized (lock) {
            halted = true;
            running = false;
        }
        waitWorker();
    }

    /** Waits up to about one second for the game thread to leave run(). Never waits for itself. */
    private void waitWorker() {
        Thread w;
        synchronized (lock) { w = worker; }
        if (w == null || w == Thread.currentThread()) return;
        for (int i = 0; i < 100; i++) {
            synchronized (lock) { if (!workerAlive) return; }
            try { Thread.sleep(10); } catch (InterruptedException e) { return; }
        }
    }

    public void run() {
        try {
            loop();
        } finally {
            synchronized (lock) { workerAlive = false; }
        }
    }

    private void loop() {
        Thread me = Thread.currentThread();
        int[] ev = keyOut;
        while (true) {
            boolean changed = false;
            String end = null;
            synchronized (lock) {
                if (!running || worker != me) return;
                try {
                    while (keys.pop(ev)) session.key(ev[0] == 1, ev[1]);
                    session.pump(System.currentTimeMillis());
                    if (!session.running()) {
                        // Normal exit: the menu comes back with no message at all.
                        running = false;
                        listener.gameStopped(session.urlTagMissing() ? "This game needs an update URL, and its file does not include one." : null);
                        return;
                    }
                    int f = session.flushCount();
                    if (f != lastFlush) { lastFlush = f; changed = true; }
                } catch (Throwable t) {
                    end = failText(t);
                }
            }
            if (end != null) {
                running = false;
                listener.gameStopped(end);
                return;
            }
            if (changed) framePending = true;
            // Present a pending frame only when the cap allows it. A frame that is held back is
            // shown on a later tick, so the newest picture always reaches the screen.
            if (framePending) {
                long now = System.currentTimeMillis();
                if (lastPresentMs == 0 || now - lastPresentMs >= PRESENT_MIN_MS) {
                    framePending = false;
                    lastPresentMs = now;
                    countFrame();
                    repaint();
                }
            }
            try {
                Thread.sleep(FRAME_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    static String failText(Throwable t) {
        String m = t.getMessage();
        return new StringBuffer("App stopped: ").append(Messages.friendly(m != null ? m : t.getClass().getName())).toString();
    }

    protected void keyPressed(int code) { queue(true, code); }

    protected void keyReleased(int code) { queue(false, code); }

    /** Touch goes to the guest pen callback only while a game runs. Coordinates are mapped from the device screen
     *  into the guest screen; taps outside the scaled picture are ignored. */
    protected void pointerPressed(int x, int y) { pen(GameSession.PEN_TAP, x, y); }

    protected void pointerReleased(int x, int y) { pen(GameSession.PEN_RELEASE, x, y); }

    protected void pointerDragged(int x, int y) { pen(GameSession.PEN_MOVE, x, y); }

    private void pen(int type, int x, int y) {
        int dw = getWidth(), dh = getHeight();
        if (dw <= 0 || dh <= 0) return;
        synchronized (lock) {
            if (!running) return;
            Layout l = layout;
            if (l == null || l.dw != dw || l.dh != dh || l.sw != session.width() || l.sh != session.height()) {
                l = new Layout(session.width(), session.height(), dw, dh, Settings.scaleMode);
            }
            int gx = x - l.ox, gy = y - l.oy;
            if (gx < 0 || gy < 0 || gx >= l.tw || gy >= l.th) return;
            int sx = (int) ((long) gx * l.sw / l.tw), sy = (int) ((long) gy * l.sh / l.th);
            session.pen(type, sx, sy);
        }
    }

    private void queue(boolean press, int code) {
        if (code == 0) return;
        int mapped = KeyCodes.map(code, getGameAction(code), Settings.keyScheme, Settings.keyMap);
        synchronized (lock) {
            if (running) keys.push(press, mapped);
        }
    }

    /** Frames the game presented in the last full second (the FPS counter shows this). */
    private int fpsFrames, fpsValue;
    private long fpsSince;

    /** Called once for each new game frame (the game flushed its screen). */
    private void countFrame() {
        fpsFrames++;
        long now = System.currentTimeMillis();
        if (fpsSince == 0) fpsSince = now;
        if (now - fpsSince >= 1000) {
            fpsValue = (int) (fpsFrames * 1000L / (now - fpsSince));
            fpsFrames = 0;
            fpsSince = now;
        }
    }

    protected void paint(Graphics g) {
        try {
            drawFrame(g);
        } catch (Throwable t) {
            // a painting fault must not take the MIDlet down: show it instead
            g.setColor(Settings.bg());
            g.fillRect(0, 0, getWidth(), getHeight());
            g.setColor(Settings.fg());
            g.drawString(failText(t), 2, 2, Graphics.TOP | Graphics.LEFT);
        }
        if (Settings.showFps) {
            Font f = Font.getDefaultFont();
            String s = new StringBuffer("FPS ").append(fpsValue).toString();
            g.setColor(Settings.fg());
            g.fillRect(0, 0, f.stringWidth(s) + 4, f.getHeight());
            g.setColor(Settings.bg());
            g.setFont(f);
            g.drawString(s, 2, 0, Graphics.TOP | Graphics.LEFT);
        }
    }

    private void drawFrame(Graphics g) {
        int dw = getWidth(), dh = getHeight();
        if (dw <= 0 || dh <= 0) return;
        synchronized (lock) {
            if (layout == null || layout.dw != dw || layout.dh != dh
                    || layout.sw != session.width() || layout.sh != session.height() || layout.mode != Settings.scaleMode) {
                layout = new Layout(session.width(), session.height(), dw, dh, Settings.scaleMode);
                rowBuf = new int[layout.tw * layout.rowsPerChunk()];
            }
            g.setColor(Settings.bg());
            g.fillRect(0, 0, dw, dh);
            if (session.closed()) return;
            int[] fb = session.framebuffer();
            int sw = layout.sw, tw = layout.tw, th = layout.th;
            int chunk = layout.rowsPerChunk();
            for (int y0 = 0; y0 < th; y0 += chunk) {
                int rows = Math.min(chunk, th - y0);
                for (int r = 0; r < rows; r++) {
                    int srcRow = layout.ymap[y0 + r] * sw;
                    int dst = r * tw;
                    for (int x = 0; x < tw; x++) {
                        int v = fb[srcRow + layout.xmap[x]];
                        rowBuf[dst + x] = 0xFF000000 | (lut5[(v >> 11) & 31] << 16)
                            | (lut6[(v >> 5) & 63] << 8) | lut5[v & 31];
                    }
                }
                g.drawRGB(rowBuf, 0, tw, layout.ox, layout.oy + y0, tw, rows, false);
            }
        }
    }
}
