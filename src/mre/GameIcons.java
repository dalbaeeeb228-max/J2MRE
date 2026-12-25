package mre;

import java.util.Hashtable;
import javax.microedition.lcdui.Image;
import vxp.AppIcon;

/**
 * Per-game data for the menu: icon, title and author. Read in a background thread, so painting never
 * waits for a file. Until a file is read, the title is the file name without folder and .vxp, and the
 * icon is the default .vxp file icon.
 */
class GameIcons {
    /** At most this many games are read; the rest keep the file name and the default icon. */
    static final int CACHE_LIMIT = 120;

    /** What is known about one game after its file was read. */
    static final class Entry {
        final Image icon;
        final String title;
        final String author;
        Entry(Image icon, String title, String author) { this.icon = icon; this.title = title; this.author = author; }
    }

    private static final Object NONE = new Object();

    /** Icon edge in pixels for a screen width: scales from 24 px at 240 wide. */
    static int iconSize(int screenWidth) {
        int s = screenWidth / 10;
        return s < 16 ? 16 : (s > 48 ? 48 : s);
    }

    private final VxpCatalog cat;
    private final int size;
    private final Hashtable cache = new Hashtable();
    private final Hashtable baseTitle = new Hashtable();

    GameIcons(VxpCatalog cat, String[] names, int size) {
        this.cat = cat;
        this.size = size;
        for (int i = 0; i < names.length; i++) baseTitle.put(names[i], GameMenuCanvas.baseName(names[i]));
    }

    int size() { return size; }

    /** Icon for a game, or the default .vxp icon. Never reads a file. */
    Image icon(String name) {
        Object o = cache.get(name);
        if (o instanceof Entry && ((Entry) o).icon != null) return ((Entry) o).icon;
        return vxpIcon(size);
    }

    /** Title from the file, else the file name without folder and .vxp. Never reads a file. */
    String title(String name) {
        Object o = cache.get(name);
        if (o instanceof Entry && ((Entry) o).title != null) return ((Entry) o).title;
        String b = (String) baseTitle.get(name);
        return b != null ? b : name;
    }

    /** Author from the file, or null. Never reads a file. */
    String author(String name) {
        Object o = cache.get(name);
        return o instanceof Entry ? ((Entry) o).author : null;
    }

    /** Reads every game in the background and calls repaint() on the menu as they arrive. */
    void loadAll(final String[] names, final GameMenuCanvas repaintTarget) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                int done = 0;
                for (int i = 0; i < names.length && cache.size() < CACHE_LIMIT; i++) {
                    if (cache.get(names[i]) != null) continue;
                    Entry value;
                    try {
                        String url = cat.urlFor(names[i]);
                        byte[] file = url == null ? null : GameInspector.readAll(url);
                        int[] px = AppIcon.argb(file, size);
                        Image icon = px == null ? null : Image.createRGBImage(px, size, size, true);
                        String[] info = file == null ? new String[2] : vxp.GameInfo.read(file);
                        value = new Entry(icon, info[0], info[1]);
                    } catch (Throwable ignore) {
                        value = new Entry(null, null, null);
                    }
                    cache.put(names[i], value);
                    done++;
                    // Repaint the list rarely (each repaint redraws every row), and yield between files.
                    if (repaintTarget != null && (done % 8 == 0 || i == names.length - 1)) repaintTarget.repaint();
                    try { Thread.sleep(40); } catch (InterruptedException ignore) { }
                }
            }
        });
        t.start();
    }

    private static Image vxpImage;
    private static int vxpSize;

    /** Default icon: a document page with a folded corner, a blue band and the letters VXP, drawn once per size. */
    static synchronized Image vxpIcon(int s) {
        if (vxpImage != null && vxpSize == s) return vxpImage;
        int[] px = new int[s * s];
        final int paper = 0xFFFFFFFF, outline = 0xFF2B3A4C, band = 0xFF1E5AA0, ink = 0xFFFFFFFF;
        int m = Math.max(1, s / 12);            // margin around the page
        int fold = Math.max(3, s / 4);          // size of the cut corner at the top right
        // page: white inside, dark outline, top right corner cut away and drawn as a fold
        for (int y = m; y < s - m; y++) {
            for (int x = m; x < s - m; x++) {
                int fromRight = (s - m - 1) - x, fromTop = y - m;
                boolean cut = fromRight + fromTop < fold;             // corner outside the page
                if (cut) continue;
                boolean edge = x == m || y == m || x == s - m - 1 || y == s - m - 1
                        || fromRight + fromTop == fold;                // outline and the fold line
                px[y * s + x] = edge ? outline : paper;
            }
        }
        // blue band across the middle, with the letters VXP in it
        int k = s >= 32 ? 2 : 1;                 // letter scale: 1 px per cell, 2 px on large icons
        int letterH = 5 * k, letterW = 3 * k, gap = k;
        int textW = 3 * letterW + 2 * gap;
        int bandH = letterH + 2 * k + 2;
        int bandTop = (s - bandH) / 2;
        int left = m + 1, right = s - m - 1;
        for (int y = bandTop; y < bandTop + bandH && y < s; y++)
            for (int x = left; x < right; x++) px[y * s + x] = band;
        int startX = (s - textW) / 2, startY = bandTop + (bandH - letterH) / 2;
        String word = "VXP";
        for (int g = 0; g < 3; g++) {
            int[] glyph = glyph(word.charAt(g));
            int gx = startX + g * (letterW + gap);
            for (int r = 0; r < 5; r++) {
                for (int col = 0; col < 3; col++) {
                    if ((glyph[r] & (1 << (2 - col))) == 0) continue;
                    for (int dy = 0; dy < k; dy++)
                        for (int dx = 0; dx < k; dx++) {
                            int x = gx + col * k + dx, y = startY + r * k + dy;
                            if (x >= 0 && x < s && y >= 0 && y < s) px[y * s + x] = ink;
                        }
                }
            }
        }
        vxpImage = Image.createRGBImage(px, s, s, true);
        vxpSize = s;
        return vxpImage;
    }

    /** 3x5 bitmap rows (bit 2 is the left column) for V, X and P. */
    static int[] glyph(char c) {
        switch (c) {
            case 'V': return new int[]{5, 5, 5, 5, 2};
            case 'X': return new int[]{5, 5, 2, 5, 5};
            case 'P': return new int[]{6, 5, 6, 4, 4};
            default: return new int[]{0, 0, 0, 0, 0};
        }
    }
}
