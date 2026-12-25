package mre;

import java.util.Enumeration;
import java.util.Hashtable;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.CommandListener;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;

/**
 * Key editor: choose a game action, press OK, then press the phone key that should send it.
 * The map is saved with the other settings when the screen closes.
 */
final class KeyRemapCanvas extends Canvas {
    interface Listener { void done(); }

    /** Game actions and the MRE runtime codes they send. */
    static final String[] NAMES = { "Up", "Down", "Left", "Right", "Fire", "Left soft", "Right soft",
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "#" };
    static final int[] CODES = { -1, -2, -3, -4, -5, -6, -7, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 42, 35 };

    private final Listener listener;
    private final Font font = Font.getDefaultFont();
    private final Command backCmd = new Command("Back", Command.BACK, 1);
    private final Command resetCmd = new Command("Reset", Command.SCREEN, 2);
    private int sel;
    private boolean waiting;

    KeyRemapCanvas(Listener listener) {
        this.listener = listener;
        addCommand(backCmd);
        addCommand(resetCmd);
        setCommandListener(new CommandListener() {
            public void commandAction(Command c, Displayable d) {
                if (c == backCmd) { Settings.save(); listener.done(); }
                else if (c == resetCmd) { Settings.keyMap.clear(); waiting = false; repaint(); }
            }
        });
    }

    /** The phone key assigned to a game action, or -1 when none is assigned. */
    private static int phoneKeyFor(int target) {
        Enumeration e = Settings.keyMap.keys();
        while (e.hasMoreElements()) {
            Integer k = (Integer) e.nextElement();
            if (((Integer) Settings.keyMap.get(k)).intValue() == target) return k.intValue();
        }
        return -1;
    }

    static String keyName(int code) {
        if (code >= 48 && code <= 57) return new StringBuffer().append((char) code).toString();
        if (code == 42) return "*";
        if (code == 35) return "#";
        return new StringBuffer("code ").append(code).toString();
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight(), lh = font.getHeight(), pad = 3;
        g.setColor(Settings.bg());
        g.fillRect(0, 0, w, h);
        g.setFont(font);
        int rowH = lh + 2 * pad;
        int rows = Math.max(1, (h - rowH) / rowH);
        int top = Math.max(0, Math.min(sel - rows / 2, NAMES.length - rows));
        for (int i = 0; i < rows && top + i < NAMES.length; i++) {
            int idx = top + i, y = i * rowH;
            if (idx == sel) {
                g.setColor(Settings.sel());
                g.fillRect(0, y, w, rowH);
            }
            g.setColor(Settings.fg());
            int pk = phoneKeyFor(CODES[idx]);
            String right = waiting && idx == sel ? "press a key..."
                    : (pk < 0 ? "-" : keyName(pk));
            g.drawString(NAMES[idx], pad + 2, y + pad, Graphics.TOP | Graphics.LEFT);
            g.drawString(right, w - pad - 2, y + pad, Graphics.TOP | Graphics.RIGHT);
        }
    }

    protected void keyPressed(int code) {
        if (waiting) {
            // The next key becomes the key for the selected action; the old key for it is removed.
            int target = CODES[sel];
            Enumeration e = Settings.keyMap.keys();
            Hashtable drop = new Hashtable();
            while (e.hasMoreElements()) {
                Integer k = (Integer) e.nextElement();
                if (((Integer) Settings.keyMap.get(k)).intValue() == target) drop.put(k, k);
            }
            Enumeration d = drop.keys();
            while (d.hasMoreElements()) Settings.keyMap.remove(d.nextElement());
            Settings.keyMap.put(new Integer(code), new Integer(target));
            waiting = false;
            repaint();
            return;
        }
        int action = getGameAction(code);
        if (action == UP || code == '2') { sel = (sel + NAMES.length - 1) % NAMES.length; repaint(); return; }
        if (action == DOWN || code == '8') { sel = (sel + 1) % NAMES.length; repaint(); return; }
        if (action == FIRE || code == '5') { waiting = true; repaint(); }
    }
}
