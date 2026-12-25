package mre;

import javax.microedition.lcdui.*;

/**
 * Start screen shown before each app: the J2MRE pixel logo drops in letter by letter,
 * then a short bar fills. When finished it calls done(), and the launcher shows the app.
 */
public class SplashCanvas extends Canvas implements Runnable {
    public interface Done { void done(); }

    private static final int TOTAL_MS = 1600, FRAME_MS = 50, SCALE = 6, GAP = 12;
    // 5x7 pixel letters for J, 2, M, R, E (1 = pixel).
    private static final String[][] GLYPHS = {
        {"00111", "00010", "00010", "00010", "10010", "10010", "01100"},
        {"01110", "10001", "00001", "00010", "00100", "01000", "11111"},
        {"10001", "11011", "10101", "10101", "10001", "10001", "10001"},
        {"11110", "10001", "10001", "11110", "10100", "10010", "10001"},
        {"11111", "10000", "10000", "11110", "10000", "10000", "11111"},
    };
    private final Done done;
    private int elapsed;

    public SplashCanvas(Done done) {
        this.done = done;
    }

    /** Starts the animation on its own thread. */
    public void start() {
        new Thread(this).start();
    }

    public void run() {
        while (elapsed < TOTAL_MS) {
            repaint();
            try { Thread.sleep(FRAME_MS); } catch (InterruptedException e) { break; }
            elapsed += FRAME_MS;
        }
        done.done();
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        g.setColor(0x0B1B33);
        g.fillRect(0, 0, w, h);

        int letterW = 5 * SCALE, letterH = 7 * SCALE;
        int totalW = GLYPHS.length * letterW + (GLYPHS.length - 1) * GAP;
        int x0 = (w - totalW) / 2, y0 = h / 2 - letterH;
        for (int i = 0; i < GLYPHS.length; i++) {
            // Each letter starts 180 ms after the previous one and drops from above the screen.
            int start = i * 180;
            int t = elapsed - start;
            if (t < 0) continue;
            int drop = t >= 400 ? 0 : (400 - t) * (y0 + letterH + 10) / 400;
            drawGlyph(g, GLYPHS[i], x0 + i * (letterW + GAP), y0 - drop, 0x5CD1FF);
        }

        // Progress bar fills while the splash runs.
        int barW = w * 2 / 3, bx = (w - barW) / 2, by = y0 + letterH + 24;
        g.setColor(0x1E3A5F);
        g.fillRect(bx, by, barW, 6);
        g.setColor(0x5CD1FF);
        int filled = Math.min(barW, barW * elapsed / TOTAL_MS);
        g.fillRect(bx, by, filled, 6);
    }

    private void drawGlyph(Graphics g, String[] rows, int x, int y, int color) {
        g.setColor(color);
        for (int r = 0; r < rows.length; r++) {
            String row = rows[r];
            for (int c = 0; c < row.length(); c++) {
                if (row.charAt(c) == '1') g.fillRect(x + c * SCALE, y + r * SCALE, SCALE, SCALE);
            }
        }
    }
}
