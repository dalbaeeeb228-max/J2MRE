package mre;

import java.util.Vector;
import javax.microedition.lcdui.*;

/**
 * Game menu, messages and the loading screen, drawn on a Canvas (English UI).
 * Keys: Up/Down or 2/8 move; holding a key keeps moving. Fire or 5 opens the selected app.
 * The selected name scrolls sideways when it does not fit. Touch is ignored here (touch is for apps only).
 */
public class GameMenuCanvas extends Canvas {
    public interface Listener {
        void open(String name);
        void settings();
        void exit();
    }

    private static final int PAD = 4;
    private static final int REPEAT_DELAY = 400;   // ms before a held key starts repeating
    private static final int REPEAT_EVERY = 120;   // ms between repeated moves
    private static final int TICK = 80;            // ms, animation and scroll step
    private static final int SCROLL_STEP = 2;      // px per tick
    private static final int SCROLL_PAUSE = 12;    // ticks to pause at both ends

    private final Listener listener;
    private final Font font = Font.getDefaultFont();
    private final Font smallFont = Font.getFont(Font.FACE_SYSTEM, Font.STYLE_PLAIN, Font.SIZE_SMALL);
    private final Command openCmd = new Command("Open", Command.OK, 1);
    private final Command settingsCmd = new Command("Settings", Command.SCREEN, 2);
    private final Command exitCmd = new Command("Exit", Command.EXIT, 2);
    private String[] games = new String[0];
    private int sel;
    private int top;
    private String title = "J2MRE";
    private String message;
    private long messageUntil;          // message disappears after MSG_MS (user request: errors and exit notices must not cover the list)
    private static final int MSG_MS = 2000;

    private volatile int holdDir;
    private long holdStart, lastStep;
    private long lastMoveAt;            // time of the last list move: OK right after scrolling is ignored
    private static final int OPEN_GUARD = 250;
    private volatile boolean alive = true;
    private volatile String loadingName;
    private int loadTick;
    private int scrollPx, scrollPause;
    private String scrollFor;
    private GameIcons icons;
    static final int ICON_GAP = 6;


    public GameMenuCanvas(Listener listener) {
        this.listener = listener;
        addCommand(openCmd);
        addCommand(settingsCmd);
        addCommand(exitCmd);
        setCommandListener(new CommandListener() {
            public void commandAction(Command c, Displayable d) {
                if (c == exitCmd) listener.exit();
                else if (c == settingsCmd) listener.settings();
                else if (c == openCmd) openSelected();
            }
        });
        Thread ticker = new Thread(new Runnable() {
            public void run() { tickLoop(); }
        });
        ticker.start();
    }

    /** Stops the animation thread. Called when the launcher is destroyed or exits. */
    public void stop() { alive = false; }

    /** Called when the menu is shown again: a key release that happened inside a game is never seen here, so clear the hold. */
    public void resetKeys() { holdDir = 0; }

    /** Replaces the game list. msg (may be null) is shown under the list, e.g. why no apps were found. */
    public void setGames(String[] names, String msg) {
        games = names == null ? new String[0] : names;
        sel = 0;
        top = 0;
        setMessageNow(msg);
        scrollFor = null;
        repaint();
    }

    /** Shows a message (error, stop reason) without changing the list. */
    public void setMessage(String msg) {
        setMessageNow(msg);
        repaint();
    }

    private void setMessageNow(String msg) {
        message = msg;
        messageUntil = msg == null ? 0 : System.currentTimeMillis() + MSG_MS;
    }

    /** Switches to the loading screen for one app (animated). */
    public void setLoading(String name) {
        loadTick = 0;
        loadingName = name;
        repaint();
    }

    public void clearLoading() {
        loadingName = null;
        repaint();
    }

    public String selectedName() {
        return games.length == 0 ? null : games[sel];
    }

    /** Puts the cursor on the named game, if the list has it. */
    public void selectName(String name) {
        if (name == null || games == null) return;
        for (int i = 0; i < games.length; i++) {
            if (name.equals(games[i])) { sel = i; repaint(); return; }
        }
    }

    private void openSelected() {
        String name = selectedName();
        if (name != null) listener.open(name);
    }

    // ---- keys ----

    protected void keyPressed(int code) {
        int dir = dirOf(code);
        if (dir != 0) {
            if (holdDir != dir) {
                holdDir = dir;
                holdStart = System.currentTimeMillis();
                lastStep = holdStart;
                move(dir);
            }
            return;
        }
        int action = getGameAction(code);
        if ((action == FIRE || code == '5') && System.currentTimeMillis() - lastMoveAt >= OPEN_GUARD) openSelected();
    }

    protected void keyReleased(int code) {
        int dir = dirOf(code);
        if (dir != 0 && dir == holdDir) holdDir = 0;
    }

    private int dirOf(int code) {
        int action = getGameAction(code);
        if (action == UP || code == '2') return -1;
        if (action == DOWN || code == '8') return 1;
        return 0;
    }

    private void move(int d) {
        lastMoveAt = System.currentTimeMillis();
        if (games.length == 0) return;
        sel += d;
        if (sel < 0) sel = games.length - 1;
        if (sel >= games.length) sel = 0;
        repaint();
    }

    // ---- animation thread: key repeat, text scroll, loading animation ----

    private void tickLoop() {
        while (alive) {
            try {
                Thread.sleep(TICK);
            } catch (InterruptedException e) {
                return;
            }
            boolean dirty = false;
            int d = holdDir;
            if (d != 0) {
                long now = System.currentTimeMillis();
                if (isShown() && now - holdStart >= REPEAT_DELAY && now - lastStep >= REPEAT_EVERY) {
                    lastStep = now;
                    move(d);
                }
            }
            if (loadingName != null) {
                loadTick++;
                dirty = true;
            }
            String sel2 = selectedName();
            if (sel2 != null) {
                if (!sel2.equals(scrollFor)) {
                    scrollFor = sel2;
                    scrollPx = 0;
                    scrollPause = SCROLL_PAUSE;
                    dirty = true;
                }
                if (font.stringWidth(icons == null ? baseName(games[sel]) : icons.title(games[sel])) > textAvail()) {
                    int max = font.stringWidth(icons == null ? baseName(games[sel]) : icons.title(games[sel])) - textAvail();
                    if (scrollPause > 0) {
                        scrollPause--;
                    } else if (scrollPx < max) {
                        scrollPx += SCROLL_STEP;
                        if (scrollPx > max) scrollPx = max;
                    } else {
                        scrollPx = 0;
                        scrollPause = SCROLL_PAUSE;
                    }
                    dirty = true;
                }
            }
            if (message != null && messageUntil != 0 && System.currentTimeMillis() >= messageUntil) {
                message = null;
                messageUntil = 0;
                dirty = true;
            }
            if (dirty) repaint();
        }
    }

    /** File name without its folder and the .vxp extension. */
    static String baseName(String name) {
        int slash = name.lastIndexOf('/');
        String b = slash >= 0 ? name.substring(slash + 1) : name;
        if (b.length() > 4 && b.substring(b.length() - 4).equalsIgnoreCase(".vxp")) b = b.substring(0, b.length() - 4);
        return b;
    }

    /** Row height: the icon, or two text lines (title and author), whichever is taller. */
    private int rowHeight(int w, int lh) {
        int ic = icons == null ? GameIcons.iconSize(w) : icons.size();
        return Math.max(ic + 2 * PAD, lh + smallFont.getHeight() + 2 * PAD);
    }

    /** Width available for the text on one row. */
    private int textAvail() { int w = getWidth(); return w - textX(w) - PAD; }

    /** x where the text starts: after the icon and a gap. */
    private int textX(int w) {
        if (!Settings.showIcons) return PAD;
        return 2 * PAD + GameIcons.iconSize(w) + ICON_GAP - PAD;
    }

    /** Attaches the icon source and starts loading icons for the current list. */
    public void setIcons(GameIcons gi) {
        icons = gi;
        if (gi != null) gi.loadAll(games, this);
    }

    // ---- painting ----

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        g.setColor(Settings.bg());
        g.fillRect(0, 0, w, h);
        if (loadingName != null) {
            paintLoading(g, w, h);
            return;
        }
        int lh = font.getHeight();
        g.setFont(font);

        int listTop = PAD;   // no header bar: the list starts at the top
        String[] lines = message == null ? new String[0] : wrap(message, w - 2 * PAD);
        int msgH = lines.length * lh + PAD;   // no separate panel: the message sits at the bottom edge
        int rowH = rowHeight(w, lh);
        int rows = Math.max(1, (h - listTop - msgH) / rowH);
        // Stretch the rows so the list reaches the bottom: no empty strip under the last game.
        rowH = Math.max(rowH, (h - listTop - msgH) / rows);
        if (sel < top) top = sel;
        if (sel >= top + rows) top = sel - rows + 1;

        if (games.length == 0) {
            g.setColor(Settings.fg());
            g.drawString("No apps found", PAD, listTop, Graphics.TOP | Graphics.LEFT);
        } else {
            int tx = textX(w);
            int ic = icons == null ? GameIcons.iconSize(w) : icons.size();
            for (int i = 0; i < rows && top + i < games.length; i++) {
                int idx = top + i, y = listTop + i * rowH;
                if (idx == sel) {
                    g.setColor(Settings.sel());
                    g.fillRect(0, y, w, rowH);
                }
                g.setColor(Settings.fg());
                if (Settings.showIcons) {
                    Image img = icons == null ? GameIcons.vxpIcon(ic) : icons.icon(games[idx]);
                    g.drawImage(img, PAD, y + Math.max(0, (rowH - ic) / 2), Graphics.TOP | Graphics.LEFT);
                }
                String title = icons == null ? baseName(games[idx]) : icons.title(games[idx]);
                if (idx == sel && font.stringWidth(title) > w - tx - PAD) {
                    // The selected title scrolls sideways so the whole text can be read.
                    g.setClip(tx, y, w - tx, lh);
                    g.drawString(title, tx - scrollPx, y + PAD, Graphics.TOP | Graphics.LEFT);
                    g.setClip(0, 0, w, h);
                } else {
                    g.drawString(clip(title, w - tx - PAD), tx, y + PAD, Graphics.TOP | Graphics.LEFT);
                }
                String author = icons == null ? null : icons.author(games[idx]);
                if (author != null) {
                    g.setFont(smallFont);
                    g.setClip(tx, y, w - tx, rowH);
                    g.drawString(author, tx, y + PAD + lh, Graphics.TOP | Graphics.LEFT);
                    g.setClip(0, 0, w, h);
                    g.setFont(font);
                }
            }
        }
        if (lines.length > 0) {
            int y = h - msgH;
            g.setColor(Settings.fg());
            for (int i = 0; i < lines.length; i++) g.drawString(lines[i], PAD, y + PAD + i * lh, Graphics.TOP | Graphics.LEFT);
        }
    }

    private void paintLoading(Graphics g, int w, int h) {
        int lh = font.getHeight();
        g.setFont(font);
        g.setColor(Settings.fg());
        g.drawString("Loading", PAD, PAD, Graphics.TOP | Graphics.LEFT);

        int y = h / 2 - 2 * lh;
        g.setColor(Settings.fg());
        String[] name = wrap(loadingName == null ? "" : loadingName, w - 2 * PAD);
        for (int i = 0; i < name.length; i++) {
            int tw = font.stringWidth(name[i]);
            g.drawString(name[i], (w - tw) / 2, y + i * lh, Graphics.TOP | Graphics.LEFT);
        }
        y += (name.length + 1) * lh;

        // Bar with a block that bounces left and right, plus dots that grow while loading.
        int barW = w - 4 * PAD * 3, barH = 8, bx = 2 * PAD * 3, by = y + lh;
        g.setColor(0xD0D0D0);
        g.fillRect(bx, by, barW, barH);
        int block = Math.max(10, barW / 5), span = barW - block;
        int period = Math.max(1, span * 2);
        int pos = (loadTick * 6) % period;
        int x = pos <= span ? pos : period - pos;
        g.setColor(0x1E5AA0);
        g.fillRect(bx + x, by, block, barH);

        StringBuffer dots = new StringBuffer("Please wait");
        for (int i = 0; i < (loadTick / 4) % 4; i++) dots.append('.');
        g.setColor(Settings.fg());
        String text = dots.toString();
        g.drawString(text, (w - font.stringWidth(text)) / 2, by + barH + PAD, Graphics.TOP | Graphics.LEFT);
    }

    private String clip(String s, int maxW) {
        if (font.stringWidth(s) <= maxW) return s;
        int n = s.length();
        while (n > 0 && font.stringWidth(new StringBuffer(s.substring(0, n)).append("...").toString()) > maxW) n--;
        return new StringBuffer(s.substring(0, n)).append("...").toString();
    }

    /** Word wrap for CLDC: splits on spaces, breaks long words by characters. */
    private String[] wrap(String s, int maxW) {
        Vector out = new Vector();
        StringBuffer line = new StringBuffer();
        int i = 0;
        while (i <= s.length()) {
            int end = s.indexOf(' ', i);
            if (end < 0) end = s.length();
            String word = s.substring(i, end);
            String candidate = line.length() == 0 ? word : new StringBuffer(line.toString()).append(" ").append(word).toString();
            if (font.stringWidth(candidate) <= maxW) {
                line = new StringBuffer(candidate);
            } else {
                if (line.length() > 0) out.addElement(line.toString());
                line = new StringBuffer();
                String rest = word;
                while (font.stringWidth(rest) > maxW && rest.length() > 1) {
                    int n = rest.length() - 1;
                    while (n > 1 && font.stringWidth(rest.substring(0, n)) > maxW) n--;
                    out.addElement(rest.substring(0, n));
                    rest = rest.substring(n);
                }
                line = new StringBuffer(rest);
            }
            i = end + 1;
        }
        if (line.length() > 0 || out.size() == 0) out.addElement(line.toString());
        String[] r = new String[out.size()];
        out.copyInto(r);
        return r;
    }
}
