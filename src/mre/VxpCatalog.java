package mre;

import java.util.Enumeration;
import java.util.Hashtable;
import java.util.Vector;
import javax.microedition.io.Connector;
import javax.microedition.io.file.FileConnection;

/**
 * Finds .vxp files in every known storage root, recursively (global search).
 * A game is listed by its path relative to the root (unique), and urlFor(name) gives the escaped file URL.
 */
public class VxpCatalog {
    static final String[] ROOTS = {
        "fs:/c/",
        "file:///c:/",
        "file:///sdcard/",
        "file:///storage/emulated/0/",
        "file:///storage/sdcard0/"
    };
    static final int MAX_DEPTH = 4;
    static final int MAX_DIRS = 400;
    static final int MAX_GAMES = 300;

    /** Human-readable log of every root tried, filled by scan(). */
    public String lastError;
    /** First root that produced games, or null. */
    public String usedRoot;

    private final Hashtable urls = new Hashtable();
    private int dirsSeen;

    public String[] scan() {
        Vector found = new Vector();
        StringBuffer log = new StringBuffer();
        usedRoot = null;
        urls.clear();
        dirsSeen = 0;
        for (int i = 0; i < ROOTS.length && found.size() < MAX_GAMES; i++) {
            int before = found.size();
            String result = scanRoot(ROOTS[i], "", MAX_DEPTH, found);
            log.append(ROOTS[i]).append(" -> ").append(result).append('\n');
            if (found.size() > before && usedRoot == null) usedRoot = ROOTS[i];
        }
        lastError = found.size() > 0 ? null : log.toString();
        String[] out = new String[found.size()];
        found.copyInto(out);
        sortIgnoreCase(out);
        return out;
    }

    /** Insertion sort, case-insensitive: the game list is shown in alphabetical order. */
    static void sortIgnoreCase(String[] a) {
        for (int i = 1; i < a.length; i++) {
            String k = a[i];
            int j = i - 1;
            while (j >= 0 && a[j].toLowerCase().compareTo(k.toLowerCase()) > 0) { a[j + 1] = a[j]; j--; }
            a[j + 1] = k;
        }
    }

    /** Escaped file URL for a name returned by scan(), or null. */
    public String urlFor(String name) {
        return (String) urls.get(name);
    }

    /** Lists .vxp files under root+rel and recurses into folders. Returns a short status for the log. */
    private String scanRoot(String root, String rel, int depth, Vector found) {
        if (found.size() >= MAX_GAMES || dirsSeen >= MAX_DIRS) return "limit reached";
        FileConnection dir = null;
        int before = found.size();
        try {
            dir = (FileConnection) Connector.open(new StringBuffer(root).append(escape(rel)).toString(), Connector.READ);
            if (!dir.exists()) return "folder missing";
            if (!dir.isDirectory()) return "not a folder";
            dirsSeen++;
            Enumeration e = dir.list("*", false);
            Vector subdirs = new Vector();
            while (e.hasMoreElements()) {
                String n = (String) e.nextElement();
                if (n.length() == 0 || n.charAt(0) == '.') continue;
                if (n.endsWith("/")) {
                    String d = n.substring(0, n.length() - 1);
                    if (!skipFolder(d)) subdirs.addElement(d);
                } else if (endsWithIgnoreCase(n, ".vxp")) {
                    String name = new StringBuffer(rel).append(n).toString();
                    if (urls.get(name) == null) {
                        urls.put(name, new StringBuffer(root).append(escape(name)).toString());
                        found.addElement(name);
                    }
                }
            }
            if (depth > 0) {
                for (int i = 0; i < subdirs.size() && found.size() < MAX_GAMES; i++) {
                    String sub = new StringBuffer(rel).append((String) subdirs.elementAt(i)).append("/").toString();
                    scanRoot(root, sub, depth - 1, found);
                }
            }
            int n = found.size() - before;
            return n == 0 ? "no .vxp" : new StringBuffer("ok (").append(n).append(" files)").toString();
        } catch (Exception ex) {
            return new StringBuffer("unavailable: ").append(ex.toString()).toString();
        } finally {
            try { if (dir != null) dir.close(); } catch (Exception ignore) { }
        }
    }

    /** Folders that never hold game files (system and app data). */
    static boolean skipFolder(String d) {
        return d.equalsIgnoreCase("Android") || d.equalsIgnoreCase("data") || d.equalsIgnoreCase("LOST.DIR")
            || d.equalsIgnoreCase("System Volume Information");
    }

    static boolean endsWithIgnoreCase(String s, String suffix) {
        return s.length() >= suffix.length() && s.substring(s.length() - suffix.length()).equalsIgnoreCase(suffix);
    }

    /** Escapes '%' so a literal percent in a file name survives the file:// URL. */
    static String escape(String s) {
        StringBuffer b = new StringBuffer();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') b.append("%25"); else b.append(c);
        }
        return b.toString();
    }
}
