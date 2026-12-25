package mre;

import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;

/** Settings screen: FPS counter on/off and game icons in the list on/off. OK or fire toggles the item. */
final class SettingsCanvas extends Canvas {
    interface Listener { void done(); void keys(); }

    private static final int ITEMS = 6;
    private final Listener listener;
    private final Font font = Font.getDefaultFont();
    private int sel;
    private final Command backCmd = new Command("Back", Command.BACK, 1);

    SettingsCanvas(Listener listener) {
        this.listener = listener;
        addCommand(backCmd);
        setCommandListener(new javax.microedition.lcdui.CommandListener() {
            public void commandAction(Command c, Displayable d) {
                if (c == backCmd) back();
            }
        });
    }

    private void back() {
        Settings.save();
        listener.done();
    }

    private String label(int i) {
        if (i == 0) return new StringBuffer("FPS counter: ").append(Settings.showFps ? "On" : "Off").toString();
        if (i == 1) return new StringBuffer("Game icons: ").append(Settings.showIcons ? "On" : "Off").toString();
        if (i == 2) {
            String[] modes = { "Fit", "Whole multiple", "Stretch" };
            return new StringBuffer("Screen: ").append(modes[Settings.scaleMode]).toString();
        }
        if (i == 3) {
            String[] keys = { "Default", "Digits as arrows", "Soft keys swapped" };
            return new StringBuffer("Key scheme: ").append(keys[Settings.keyScheme]).toString();
        }
        if (i == 4) return "Edit keys...";
        return new StringBuffer("Theme: ").append(Settings.dark ? "Dark" : "Light").toString();
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight(), lh = font.getHeight(), pad = 4;
        g.setColor(Settings.bg());
        g.fillRect(0, 0, w, h);
        g.setFont(font);
        for (int i = 0; i < ITEMS; i++) {
            int y = pad + i * (lh + 2 * pad);
            if (i == sel) {
                g.setColor(Settings.sel());
                g.fillRect(0, y, w, lh + 2 * pad);
            }
            g.setColor(Settings.fg());
            g.drawString(label(i), pad + 2, y + pad, Graphics.TOP | Graphics.LEFT);
        }
    }

    protected void keyPressed(int code) {
        int action = getGameAction(code);
        if (action == UP || code == '2') { sel = (sel + ITEMS - 1) % ITEMS; repaint(); return; }
        if (action == DOWN || code == '8') { sel = (sel + 1) % ITEMS; repaint(); return; }
        if (action == FIRE || code == '5') {
            if (sel == 0) Settings.showFps = !Settings.showFps;
            else if (sel == 1) Settings.showIcons = !Settings.showIcons;
            else if (sel == 2) Settings.scaleMode = (Settings.scaleMode + 1) % 3;
            else if (sel == 3) Settings.keyScheme = (Settings.keyScheme + 1) % 3;
            else if (sel == 4) listener.keys();
            else Settings.dark = !Settings.dark;
            repaint();
        }
    }
}
