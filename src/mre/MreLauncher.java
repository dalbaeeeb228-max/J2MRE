package mre;

import javax.microedition.lcdui.*;
import javax.microedition.midlet.MIDlet;
import vxp.GameSession;

/**
 * J2MRE entry point. Lifecycle: startApp / pauseApp (keeps the game, pauses clock and music) / destroyApp.
 * The game menu and all messages (errors, loading, stop reasons) are a Canvas (GameMenuCanvas), in English.
 * Game list: fs:/c/vxp/ and fallbacks (VxpCatalog). Opening starts the real VM (GameSession) and the MIDI backend.
 * A game ends by its own exit or by an error; either returns to the menu with the reason shown.
 *
 * Each game has a generation number. Only the current generation may end the game, so a late message from an
 * old game thread cannot touch a newer game.
 */
public class MreLauncher extends MIDlet implements GameMenuCanvas.Listener {
    private Display display;
    private GameMenuCanvas menu;
    private boolean started;
    private VxpCatalog catalog;
    private GameCanvas gameCanvas;
    private GameSession session;
    private MidpAudio audio;
    private final Object genLock = new Object();
    private int generation;

    protected void startApp() {
        if (display == null) {
            display = Display.getDisplay(this);
            catalog = new VxpCatalog();
        }
        if (!started) {
            started = true;
            vxp.HostLoop.TRACE = false;   // phone build: no per-call trace strings (see HostLoop.LOG_CAP)
            showMenu();
        } else if (gameCanvas != null) {
            display.setCurrent(gameCanvas);
            gameCanvas.start();
        }
    }

    protected void pauseApp() {
        GameCanvas c = gameCanvas;
        if (c != null) c.pause();
    }

    protected void destroyApp(boolean unconditional) {
        releaseGame();
        if (menu != null) menu.stop();
        display = null;
        menu = null;
    }

    private void showMenu() {
        Settings.load();
        String[] names = catalog.scan();
        String msg = names.length == 0 ? (catalog.lastError != null ? catalog.lastError : "No .vxp files found") : null;
        menu = new GameMenuCanvas(this);
        menu.setGames(names, msg);
        // Always start on the first game in the list (no restore of the last selection).
        menu.setIcons(new GameIcons(catalog, names, GameIcons.iconSize(menu.getWidth())));
        { menu.resetKeys(); display.setCurrent(menu); }
    }

    /** GameMenuCanvas.Listener: the user chose a game. */
    public void open(String name) {
        Settings.lastGame = name;
        Settings.save();
        openGame(name);
    }

    /** GameMenuCanvas.Listener: the Settings soft key was pressed. */
    public void settings() {
        showSettings();
    }

    private void showSettings() {
        display.setCurrent(new SettingsCanvas(new SettingsCanvas.Listener() {
            public void done() { showMenu(); }
            public void keys() { showKeys(); }
        }));
    }

    private void showKeys() {
        display.setCurrent(new KeyRemapCanvas(new KeyRemapCanvas.Listener() {
            public void done() { showSettings(); }
        }));
    }

    /** GameMenuCanvas.Listener: the user chose Exit. */
    public void exit() {
        releaseGame();
        menu.stop();
        notifyDestroyed();
    }

    private void openGame(final String name) {
        releaseGame();
        final int gen;
        synchronized (genLock) { gen = ++generation; }
        menu.setLoading(name);
        { menu.resetKeys(); display.setCurrent(menu); }
        // Loading runs on its own thread, so the loading screen keeps animating meanwhile.
        new Thread(new Runnable() {
            public void run() { loadGame(gen, name); }
        }).start();
    }

    private void loadGame(int gen, String name) {
        MidpAudio a = null;
        GameSession s = null;
        try {
            String url = catalog.urlFor(name);   // escaped file URL from the catalog table
            if (url == null) throw new java.io.IOException(new StringBuffer("game not found: ").append(name).toString());
            byte[] file = GameInspector.readAll(url);
            GameSession.Config cfg = GameSession.Config.phone();   // as in 12.14
            cfg.fsImage = SaveStore.read(name);
            s = new GameSession(file, name, System.currentTimeMillis(), cfg);
            a = new MidpAudio();
            s.setAudioSink(a);
            GameCanvas c = new GameCanvas(s, a, new Ender(gen));
            synchronized (genLock) {
                if (gen != generation) { c.halt(); a.release(); s.close(); return; }
                session = s;
                audio = a;
                gameCanvas = c;
            }
            menu.clearLoading();
            // J2MRE splash first, then the app (as on the original MRE phones).
            final GameCanvas app = c;
            final int startGen = gen;
            SplashCanvas splash = new SplashCanvas(new SplashCanvas.Done() {
                public void done() {
                    synchronized (genLock) { if (startGen != generation) return; }
                    display.setCurrent(app);
                    app.start();
                }
            });
            display.setCurrent(splash);
            splash.start();
        } catch (Throwable e) {
            if (a != null) a.release();
            if (s != null) s.close();
            synchronized (genLock) { if (gen != generation) return; }
            releaseGame();
            menu.clearLoading();
            showError(name, e);
        }
    }

    /** Stops the game thread, frees the Player and drops the guest memory. Safe to call any time, any thread. */
    private void releaseGame() {
        GameCanvas c;
        MidpAudio a;
        GameSession s;
        synchronized (genLock) {
            generation++;
            c = gameCanvas;
            a = audio;
            s = session;
            gameCanvas = null;
            audio = null;
            session = null;
        }
        if (c != null) c.halt();
        if (a != null) a.release();
        if (s != null) {
            try { SaveStore.write(s.name(), s.exportFs()); } catch (Throwable ignore) { }
            s.close();
        }
    }

    private void showError(String title, Throwable e) {
        String msg = Messages.friendly(e.getMessage() != null ? e.getMessage() : e.getClass().getName());
        if (menu != null) {
            menu.setMessage(new StringBuffer("Could not start ").append(GameMenuCanvas.baseName(title)).append(". ").append(msg).toString());
            if (display != null) { menu.resetKeys(); display.setCurrent(menu); }
        }
    }

    /** Ends the game of one generation. Stale calls (an older game) are ignored. */
    private void endGame(int gen, String reason) {
        synchronized (genLock) {
            if (gen != generation || gameCanvas == null) return;
        }
        releaseGame();
        if (display == null || menu == null) return;
        if (reason != null) menu.setMessage(reason);   // a normal exit shows no message at all
        { menu.resetKeys(); display.setCurrent(menu); }
    }

    /** Listener for one game generation. */
    private final class Ender implements GameCanvas.Listener {
        private final int gen;
        Ender(int gen) { this.gen = gen; }
        public void gameStopped(String reason) { endGame(gen, reason); }
    }
}
