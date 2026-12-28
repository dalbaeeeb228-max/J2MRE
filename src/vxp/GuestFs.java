package vxp;

import java.util.Enumeration;
import java.util.Enumeration;
import java.util.Hashtable;
import java.util.Vector;

/**
 * Port of MRE runtime virtual file system. CLDC 1.1 port.
 *
 * Source-confirmed: drives C and E, path normalization (normalizeGuestPath 4290..),
 * handle table (open 4382, max 256 handles, first handle 3), open-mode bits
 * (READ=1, WRITE=2, CREATE=4 truncate, APPEND=8), attribute bits (RO=1, HIDDEN=2,
 * SYSTEM=4, DIR=16, ARCHIVE=32), quota (128 MiB total, 64 MiB per file), find handles
 * (from 65536, max 128 searches), package files materialised on first lookup by basename.
 *
 * CLDC notes: no generics-based boxing. Absent results are -1 (size, time, tell, isEof) or null (arrays).
 * Wildcards are matched by a small matcher with ASCII-only case folding (same rule as Pattern.CASE_INSENSITIVE).
 *
 * Partly inferred (see docs/STAGE6_2.md "unverified"): the directory branch of retargetDrive
 * and the drive-only pattern branch of splitFindPattern.
 */
public final class GuestFs {
    public static final int ATTR_READ_ONLY = 1;   // num_131
    public static final int ATTR_HIDDEN = 2;      // num_132
    public static final int ATTR_SYSTEM = 4;      // num_133
    public static final int ATTR_DIR = 16;        // num_134
    public static final int ATTR_ARCHIVE = 32;    // num_135
    static final int SETTABLE = ATTR_READ_ONLY | ATTR_HIDDEN | ATTR_SYSTEM | ATTR_ARCHIVE;

    public static final int MODE_READ = 1;        // num_127
    public static final int MODE_WRITE = 2;       // num_128
    public static final int MODE_CREATE = 4;      // num_129
    public static final int MODE_APPEND = 8;      // num_130

    public static final int STORAGE_LIMIT = 134217728;   // 128 MiB, num_136 quota check
    public static final int FILE_LIMIT = 67108864;       // 64 MiB per file
    public static final int IO_LIMIT = 33554432;         // 32 MiB per read/write call
    public static final int MAX_HANDLES = 256;
    public static final int MAX_FIND = 128;
    public static final int MAX_PATH = 1024;
    static final int FIRST_HANDLE = 3;
    static final int FIRST_FIND = 65536;

    /** Host hook that supplies package file bytes by basename (MRE runtime setPackageFiles). */
    public interface PackageSource {
        byte[] fetch(String name);
    }

    static final class Node {
        final boolean dir;
        String name;
        String drive;                    // "C" or "E"
        final Hashtable children;        // dirs: key = lower-case name, value = Node
        byte[] data;                     // files
        int length;                      // files
        long modifiedSeconds;
        /** Node rebuilt from a snapshot (GuestFsStore): same fields as a node made at runtime. */
        static Node restored(boolean dir, String name, String drive, long modified) {
            Node n = new Node(dir, name, drive, modified);
            n.modifiedSeconds = modified;
            return n;
        }
        Node(boolean dir, String name, String drive, long now) {
            this.dir = dir;
            this.name = name;
            this.drive = drive;
            this.children = dir ? new Hashtable() : null;
            this.data = new byte[0];
            this.modifiedSeconds = now;
        }
    }

    static final class Handle {
        final Node file;
        final String path;
        int cursor;
        final boolean writable;
        final boolean append;
        Handle(Node file, String path, boolean writable, boolean append) {
            this.file = file; this.path = path; this.writable = writable; this.append = append;
        }
    }

    static final class Find {
        final Vector names;              // of String, sorted
        int index;
        Find(Vector names) { this.names = names; }
    }

    /** Result of findFirst: the handle and the first name. */
    public static final class Hit {
        public final int handle;
        public final String name;
        Hit(int handle, String name) { this.handle = handle; this.name = name; }
    }

    public long totalBytes;
    private final long[] driveUsed = new long[2];          // index 0 = C, 1 = E
    final IntMap handles = new IntMap();                    // handle to Handle
    final IntMap findHandles = new IntMap();                // handle to Find
    final Hashtable attributeOverrides = new Hashtable();   // lower path to int[1]
    final Hashtable drives = new Hashtable();               // "C"/"E" to Node
    private PackageSource packageSource;
    private final long packageStamp;
    private int nextHandle = FIRST_HANDLE;
    private int nextFind = FIRST_FIND;

    public GuestFs(long nowSeconds) {
        this.packageStamp = nowSeconds;
        String[] ds = { "C", "E" };
        for (int i = 0; i < ds.length; i++) {
            drives.put(ds[i], new Node(true, Str.of(ds[i], ":\\"), ds[i], nowSeconds));
        }
    }

    /** Root of a drive ("C" or "E"). */
    Node drive(String d) { return (Node) drives.get(d); }

    /**
     * Installs a restored drive set (GuestFsStore.load). Only valid before the guest has opened anything:
     * open handles would still point at the old nodes.
     */
    void adoptDrives(Hashtable newDrives, long[] used, long total) {
        drives.clear();
        Enumeration en = newDrives.keys();
        while (en.hasMoreElements()) {
            Object k = en.nextElement();
            drives.put(k, newDrives.get(k));
        }
        driveUsed[0] = used[0];
        driveUsed[1] = used[1];
        totalBytes = total;
    }

    public void setPackageSource(PackageSource s) { this.packageSource = s; }

    public int openHandleCount() { return handles.size(); }

    public long storedBytes() { return totalBytes; }

    // ---- small helpers (CLDC has no Arrays / Locale / regex) ----

    static byte[] copyOfBytes(byte[] src, int n) {
        byte[] r = new byte[n];
        System.arraycopy(src, 0, r, 0, Math.min(n, src.length));
        return r;
    }

    static byte[] copyRange(byte[] src, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(src, from, r, 0, to - from);
        return r;
    }

    static void fillZero(byte[] a, int from, int to) {
        for (int i = from; i < to; i++) a[i] = 0;
    }

    /** Splits on backslash, keeping empty segments (no trailing-empty removal needed by callers). */
    static String[] splitBackslash(String s) {
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\\') n++;
        String[] out = new String[n];
        int k = 0, start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\\') { out[k++] = s.substring(start, i); start = i + 1; }
        }
        out[k] = s.substring(start);
        return out;
    }

    static String join(Vector segs) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < segs.size(); i++) {
            if (i > 0) sb.append('\\');
            sb.append((String) segs.elementAt(i));
        }
        return sb.toString();
    }

    static String lower(String s) { return s.toLowerCase(); }

    static char asciiLower(char c) { return (c >= 'A' && c <= 'Z') ? (char) (c + 32) : c; }

    /** Insertion sort of strings by lower-case key (case-insensitive order used by list/findFirst). */
    static void sortByLower(Vector v) {
        for (int i = 1; i < v.size(); i++) {
            for (int k = i; k > 0; k--) {
                String a = (String) v.elementAt(k - 1), b = (String) v.elementAt(k);
                if (lower(a).compareTo(lower(b)) <= 0) break;
                v.setElementAt(b, k - 1);
                v.setElementAt(a, k);
            }
        }
    }

    // ---- drive accounting ----

    static int driveIndex(String d) { return "E".equals(d) ? 1 : 0; }

    /** Bytes charged to a drive ("C" or "E"). */
    public long driveBytesOf(String drive) { return driveUsed[driveIndex(drive)]; }

    private void addDrive(String drive, long delta) {
        int i = driveIndex(drive);
        long v = driveUsed[i] + delta;
        driveUsed[i] = v < 0 ? 0 : v;
    }

    // ---- attribute overrides ----

    /** Override value for a lower-case path, or -1 when none. */
    int overrideOf(String key) {
        int[] v = (int[]) attributeOverrides.get(key);
        return v == null ? -1 : v[0];
    }

    void setOverride(String key, int value) { attributeOverrides.put(key, new int[] { value }); }

    // ---- paths ----

    /** fn_140: characters < 32 and < > : " | ? * become '_'. */
    static String sanitize(String seg) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            boolean bad = c < 32 || c == '<' || c == '>' || c == ':' || c == '"' || c == '|' || c == '?' || c == '*';
            sb.append(bad ? '_' : c);
        }
        return sb.toString();
    }

    /** normalizeGuestPath: returns null for invalid paths and any ".." segment. */
    public String normalize(String path) {
        if (path == null) return null;
        String s = path.replace('/', '\\').trim();
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == 0) end--;
        s = s.substring(0, end);
        if (s.length() == 0 || s.length() > MAX_PATH) return null;
        boolean hasDrive = s.length() >= 2 && s.charAt(1) == ':';
        char d = hasDrive ? s.charAt(0) : 'C';
        String drive = String.valueOf(Character.toUpperCase(d));
        String rest = hasDrive ? s.substring(2) : s;
        Vector segs = new Vector();
        String[] parts = splitBackslash(rest);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.length() == 0 || part.equals(".")) continue;
            if (part.equals("..")) return null;
            segs.addElement(sanitize(part));
        }
        if (segs.size() == 0) return Str.of(drive, ":\\");
        return Str.of(drive, ":\\", join(segs));
    }

    /** driveKey: "E" for E, otherwise "C". */
    static String driveKey(char c) { return Character.toUpperCase(c) == 'E' ? "E" : "C"; }

    Node rootOf(char c) { return (Node) drives.get(driveKey(c)); }

    public String filename(String path) {
        String n = normalize(path);
        if (n == null) return null;
        return n.length() <= 3 ? "" : n.substring(n.lastIndexOf('\\') + 1);
    }

    public String parentPath(String path) {
        String n = normalize(path);
        if (n == null) return null;
        if (n.length() <= 3) return n;
        int idx = n.lastIndexOf('\\');
        return idx <= 2 ? n.substring(0, 3) : n.substring(0, idx + 1);
    }

    // ---- lookup ----

    /** walk (4700s): lookup of a normalized path without package materialisation. */
    Node walk(String n) {
        Node node = rootOf(n.charAt(0));
        if (node == null) return null;
        if (n.length() <= 3) return node;
        String[] segs = splitBackslash(n.substring(3));
        for (int i = 0; i < segs.length; i++) {
            if (!node.dir) return null;
            Node child = (Node) node.children.get(lower(segs[i]));
            if (child == null) return null;
            node = child;
        }
        return node;
    }

    /** resolve: walk, then package materialisation (materializePackageFile). */
    Node resolveNormalized(String n) {
        Node node = walk(n);
        return node != null ? node : materializePackage(n);
    }

    Node resolve(String path) {
        String n = normalize(path);
        return n == null ? null : resolveNormalized(n);
    }

    Node materializePackage(String n) {
        if (packageSource == null || n.length() <= 3) return null;
        String name = n.substring(n.lastIndexOf('\\') + 1);
        if (name.length() == 0) return null;
        byte[] data = packageSource.fetch(name);
        if (data == null || data.length > FILE_LIMIT) return null;
        Node parent = ensureParents(n);
        if (parent == null) return null;
        Node f = new Node(false, name, driveKey(n.charAt(0)), packageStamp);
        f.data = copyOfBytes(data, data.length);
        f.length = data.length;
        if (!chargeBytes(f)) return null;
        parent.children.put(lower(name), f);
        return f;
    }

    public boolean exists(String path) { return resolve(path) != null; }

    /** parentOf (4760): the parent directory node, or null. */
    Node parentOf(String n) {
        String p = parentPath(n);
        if (p == null || p.equals(n)) return null;
        String q = p.endsWith("\\") ? p.substring(0, p.length() - 1) : p;
        String qn = normalize(q);
        if (qn == null) return null;
        Node node = resolveNormalized(qn);
        return node != null && node.dir ? node : null;
    }

    /** ensureParents (4766): creates missing directories; null if a parent is a file. */
    Node ensureParents(String n) {
        Node cur = rootOf(n.charAt(0));
        if (cur == null) return null;
        if (n.length() <= 3) return cur;
        String[] segs = splitBackslash(n.substring(3));
        for (int i = 0; i < segs.length - 1; i++) {
            Node child = (Node) cur.children.get(lower(segs[i]));
            if (child == null) {
                child = new Node(true, segs[i], cur.drive, packageStamp);
                cur.children.put(lower(segs[i]), child);
            } else if (!child.dir) {
                return null;
            }
            cur = child;
        }
        return cur;
    }

    // ---- quota (chargeBytes 1802.., ensureCapacity 4791, setLength 4809, releaseBytes 4840) ----

    boolean chargeBytes(Node f) {
        if (totalBytes + f.length > STORAGE_LIMIT) return false;
        totalBytes += f.length;
        addDrive(f.drive, f.length);
        return true;
    }

    void releaseBytes(Node f) {
        totalBytes = Math.max(0, totalBytes - f.length);
        addDrive(f.drive, -f.length);
    }

    boolean ensureCapacity(Node f, long cap) {
        if (cap > FILE_LIMIT || cap > STORAGE_LIMIT - totalBytes + f.length) return false;
        if (cap <= f.data.length) return true;
        long grow = f.data.length + (f.data.length >> 1) + 64;
        if (grow < cap) grow = cap;
        if (grow > FILE_LIMIT) grow = FILE_LIMIT;
        if (grow < cap) return false;
        byte[] nd = new byte[(int) grow];
        System.arraycopy(f.data, 0, nd, 0, f.length);
        f.data = nd;
        return true;
    }

    boolean setLength(Node f, long len) {
        if (len < 0 || len > FILE_LIMIT) return false;
        long delta = len - f.length;
        if ((delta > 0 && totalBytes + delta > STORAGE_LIMIT) || (len > f.data.length && !ensureCapacity(f, len)))
            return false;
        if (delta > 0) fillZero(f.data, f.length, (int) len);
        f.length = (int) len;
        totalBytes += delta;
        addDrive(f.drive, delta);
        return true;
    }

    // ---- attributes ----

    /** attributesForNode (4330s): dir/archive base bit, override bits, '.' names are hidden. */
    int attributesForNode(String n) {
        Node node = resolveNormalized(n);
        if (node == null) return -1;
        int base = node.dir ? ATTR_DIR : ATTR_ARCHIVE;
        int ov = overrideOf(lower(n));
        int v = base | ((ov < 0 ? 0 : ov) & SETTABLE);
        if (node.name.startsWith(".")) v |= ATTR_HIDDEN;
        return v;
    }

    public int attributes(String path) {
        String n = normalize(path);
        return n == null ? -1 : attributesForNode(n);
    }

    public int setAttributes(String path, int attr) {
        String n = normalize(path);
        if (n == null) return -1;
        Node node = resolveNormalized(n);
        if (node == null) return -1;
        int dirBit = node.dir ? ATTR_DIR : 0;
        int m = attr & SETTABLE;
        if (node.dir) m &= ~ATTR_ARCHIVE;
        setOverride(lower(n), dirBit | m);
        return 0;
    }

    /** Modification time in seconds, or -1 when the path does not exist. */
    public long modifyTimeSeconds(String path) {
        String n = normalize(path);
        Node node = n == null ? null : resolveNormalized(n);
        return node == null ? -1 : node.modifiedSeconds;
    }

    public int setModifyTimeSeconds(String path, long seconds) {
        if (seconds < 0) return -1;
        Node node = resolve(path);
        if (node == null) return -1;
        node.modifiedSeconds = seconds;
        return 0;
    }

    // ---- directories and files by path ----

    public int mkdir(String path) {
        String n = normalize(path);
        if (n == null) return -1;
        Node existing = resolveNormalized(n);
        if (existing != null) return existing.dir ? 0 : -1;
        Node parent = ensureParents(n);
        if (parent == null) return -1;
        String name = n.substring(n.lastIndexOf('\\') + 1);
        parent.children.put(lower(name), new Node(true, name, parent.drive, packageStamp));
        return 0;
    }

    public int delete(String path) {
        String n = normalize(path);
        if (n == null) return -1;
        Node node = resolveNormalized(n);
        if (node == null || node.dir || (attributesForNode(n) & ATTR_READ_ONLY) != 0) return -1;
        Node parent = parentOf(n);
        if (parent == null) return -1;
        parent.children.remove(lower(node.name));
        releaseBytes(node);
        removeMetadataPrefix(lower(n));
        return 0;
    }

    public int rmdir(String path) {
        String n = normalize(path);
        if (n == null) return -1;
        Node node = resolveNormalized(n);
        if (node == null || !node.dir || !isEmptyDir(node)
                || rootOf(n.charAt(0)) == node || (attributesForNode(n) & ATTR_READ_ONLY) != 0) return -1;
        Node parent = parentOf(n);
        if (parent == null) return -1;
        parent.children.remove(lower(node.name));
        removeMetadataPrefix(lower(n));
        return 0;
    }

    static boolean isEmptyDir(Node d) { return d.children.size() == 0; }

    boolean isInsideDir(Node target, String n) {
        Node cur = rootOf(n.charAt(0));
        if (cur == null) return false;
        if (cur == target) return true;
        if (n.length() <= 3) return false;
        String[] segs = splitBackslash(n.substring(3));
        for (int i = 0; i < segs.length; i++) {
            if (!cur.dir) return false;
            Node child = (Node) cur.children.get(lower(segs[i]));
            if (child == null) return false;
            cur = child;
            if (cur == target) return true;
        }
        return false;
    }

    /** retargetDrive (4854): moves byte accounting of a node to another drive. Dir branch recurses (inferred). */
    void retargetDrive(Node node, String drive) {
        if (node.dir) {
            Enumeration en = node.children.elements();
            while (en.hasMoreElements()) retargetDrive((Node) en.nextElement(), drive);
            node.drive = drive;
            return;
        }
        addDrive(node.drive, -node.length);
        node.drive = drive;
        addDrive(drive, node.length);
    }

    /** moveMetadataPrefix (4895). */
    void moveMetadataPrefix(String from, String to) {
        Vector keys = new Vector();
        Vector vals = new Vector();
        String fromSlash = Str.of(from, "\\");
        Enumeration en = attributeOverrides.keys();
        while (en.hasMoreElements()) {
            String k = (String) en.nextElement();
            if (k.equals(from) || k.startsWith(fromSlash)) {
                keys.addElement(k);
                vals.addElement(attributeOverrides.get(k));
            }
        }
        for (int i = 0; i < keys.size(); i++) attributeOverrides.remove((String) keys.elementAt(i));
        for (int i = 0; i < keys.size(); i++) {
            String k = (String) keys.elementAt(i);
            attributeOverrides.put(Str.of(to, k.substring(from.length())), vals.elementAt(i));
        }
    }

    /** removeMetadataPrefix (4904). */
    void removeMetadataPrefix(String prefix) {
        String slash = Str.of(prefix, "\\");
        Vector doomed = new Vector();
        Enumeration en = attributeOverrides.keys();
        while (en.hasMoreElements()) {
            String k = (String) en.nextElement();
            if (k.equals(prefix) || k.startsWith(slash)) doomed.addElement(k);
        }
        for (int i = 0; i < doomed.size(); i++) attributeOverrides.remove((String) doomed.elementAt(i));
    }

    public int rename(String src, String dst) {
        String s = normalize(src), d = normalize(dst);
        if (s == null || d == null) return -1;
        Node node = resolveNormalized(s);
        if (node == null || (attributesForNode(s) & ATTR_READ_ONLY) != 0) return -1;
        if (s.equals(d)) return 0;
        if (node.dir && isInsideDir(node, d)) return -1;
        Node existing = resolveNormalized(d);
        if (existing != null && existing.dir != node.dir) return -1;
        if (existing != null && !existing.dir && (attributesForNode(d) & ATTR_READ_ONLY) != 0) return -1;
        Node parentSrc = parentOf(s);
        Node parentDst = ensureParents(d);
        if (parentSrc == null || parentDst == null) return -1;
        if (existing != null && !existing.dir) releaseBytes(existing);
        parentSrc.children.remove(lower(node.name));
        node.name = d.substring(d.lastIndexOf('\\') + 1);
        if (node.dir) retargetDrive(node, driveKey(d.charAt(0)));
        else {
            String dk = driveKey(d.charAt(0));
            if (!dk.equals(node.drive)) retargetDrive(node, dk);
        }
        parentDst.children.put(lower(node.name), node);
        node.modifiedSeconds = packageStamp;
        moveMetadataPrefix(lower(s), lower(d));
        return 0;
    }

    public int copy(String src, String dst) {
        String s = normalize(src), d = normalize(dst);
        if (s == null || d == null) return -1;
        Node node = resolveNormalized(s);
        if (node == null || node.dir || node.length > FILE_LIMIT) return -1;
        if (s.equals(d)) return 0;
        Node existing = resolveNormalized(d);
        if (existing != null && existing.dir) return -1;
        if (existing != null && (attributesForNode(d) & ATTR_READ_ONLY) != 0) return -1;
        Node parent = ensureParents(d);
        if (parent == null) return -1;
        Node copy = new Node(false, d.substring(d.lastIndexOf('\\') + 1), driveKey(d.charAt(0)), packageStamp);
        copy.data = copyOfBytes(node.data, node.length);
        copy.length = node.length;
        if (!chargeBytes(copy)) return -1;
        if (existing != null) releaseBytes(existing);
        parent.children.put(lower(copy.name), copy);
        int ov = overrideOf(lower(s));
        if (ov >= 0) setOverride(lower(d), ov);
        return 0;
    }

    public long freeSpace(String path) {
        String n = normalize(path);
        if (n == null) return 0;
        long used = driveBytesOf(driveKey(n.charAt(0)));
        long free = Integer.MAX_VALUE - used;
        return free > 0 ? Math.min(free, Integer.MAX_VALUE) : 0;
    }

    /** readAll (4773): whole file contents by path, or null. */
    public byte[] readAll(String path, int limit) {
        if (limit < 0 || limit > IO_LIMIT) return null;
        Node node = resolve(path);
        if (node == null || node.dir || node.length > limit) return null;
        return copyOfBytes(node.data, node.length);
    }

    /** list: entry names of a directory, sorted case-insensitively; empty when missing or a file. */
    public Vector list(String path) {
        Vector out = new Vector();
        Node node = resolve(path);
        if (node == null || !node.dir) return out;
        Enumeration en = node.children.elements();
        while (en.hasMoreElements()) out.addElement(((Node) en.nextElement()).name);
        sortByLower(out);
        return out;
    }

    // ---- handles (open 4382 .. isEof 4727) ----

    int allocHandle() {
        while (nextHandle < 0 || handles.containsKey(nextHandle)) nextHandle++;
        return nextHandle++;
    }

    /**
     * open. Returns the handle, or -1. Writable opens create the file when
     * MODE_CREATE or MODE_APPEND is set; MODE_CREATE truncates an existing file to zero.
     */
    public int open(String path, int mode) {
        if (handles.size() >= MAX_HANDLES) return -1;
        String n = normalize(path);
        if (n == null) return -1;
        boolean writable = (mode & (MODE_WRITE | MODE_CREATE | MODE_APPEND)) != 0;
        boolean append = (mode & MODE_APPEND) != 0;
        if (!writable && (mode & MODE_READ) == 0) return -1;
        Node node = resolveNormalized(n);
        if (writable) {
            if ((node != null && !node.dir && (attributesForNode(n) & ATTR_READ_ONLY) != 0)
                    || (node != null && node.dir)
                    || (node == null && (mode & (MODE_CREATE | MODE_APPEND | MODE_WRITE)) == 0))  // MODE_WRITE creates a missing file (fpmre/MREmu behaviour)
                return -1;
            Node parent = ensureParents(n);
            if (parent == null) return -1;
            if (node == null) {
                String name = n.substring(n.lastIndexOf('\\') + 1);
                node = new Node(false, name, driveKey(n.charAt(0)), packageStamp);
                parent.children.put(lower(name), node);
            }
        } else if (node == null || node.dir) {
            return -1;
        }
        if ((mode & MODE_CREATE) != 0 && !setLength(node, 0)) return -1;
        int h = allocHandle();
        handles.put(h, new Handle(node, n, writable, append));
        return h;
    }

    public int close(int h) { return handles.remove(h) != null ? 0 : -1; }

    Handle openFile(int h) { return (Handle) handles.get(h); }

    /** Length of an open file, or -1 for an invalid handle. */
    public long size(int h) {
        Handle hd = openFile(h);
        return hd == null ? -1 : hd.file.length;
    }

    /** Length of a file by path, or -1 when missing or a directory. */
    public long sizeByPath(String path) {
        Node node = resolve(path);
        return node != null && !node.dir ? node.length : -1;
    }

    public int truncate(int h, long len) {
        if (len < 0 || len > FILE_LIMIT) return -1;
        Handle hd = openFile(h);
        if (hd == null || !hd.writable || (attributesForNode(hd.path) & ATTR_READ_ONLY) != 0 || !setLength(hd.file, len))
            return -1;
        if (hd.cursor > len) hd.cursor = (int) len;
        return 0;
    }

    /**
     * read (4454): an invalid handle yields an empty array, exactly as does
     * (vm_file_read then reports success with 0 bytes). Null only for a bad length.
     */
    public byte[] read(int h, int n) {
        if (n < 0 || n > IO_LIMIT) return null;
        Handle hd = openFile(h);
        if (hd == null) return new byte[0];
        int avail = Math.max(0, hd.file.length - hd.cursor);
        int cnt = Math.min(n, avail);
        byte[] out = copyRange(hd.file.data, hd.cursor, hd.cursor + cnt);
        hd.cursor += cnt;
        return out;
    }

    /** write (4463): returns bytes written, or -1. */
    public int write(int h, byte[] bytes) {
        Handle hd = openFile(h);
        if (hd == null || !hd.writable || bytes.length > IO_LIMIT || (attributesForNode(hd.path) & ATTR_READ_ONLY) != 0)
            return -1;
        if (bytes.length == 0) return 0;
        if (hd.append) hd.cursor = hd.file.length;
        long end = (long) hd.cursor + bytes.length;
        if (end > FILE_LIMIT || !ensureCapacity(hd.file, end)) return -1;
        if (hd.cursor > hd.file.length) fillZero(hd.file.data, hd.file.length, hd.cursor);
        System.arraycopy(bytes, 0, hd.file.data, hd.cursor, bytes.length);
        if (end > hd.file.length) {
            long grow = end - hd.file.length;
            totalBytes += grow;
            addDrive(hd.file.drive, grow);
            hd.file.length = (int) end;
        }
        hd.cursor = (int) end;
        hd.file.modifiedSeconds = packageStamp;
        return bytes.length;
    }

    /** seek (4493): whence 0 = set, 1 = current, 2/3 = end. Returns new position, or -1 on failure. */
    public long seek(int h, long offset, int whence) {
        Handle hd = openFile(h);
        if (hd == null) return -1;
        long len = hd.file.length;
        long base;
        if (whence == 0) base = 0;
        else if (whence == 1) base = hd.cursor;
        else if (whence == 2 || whence == 3) base = len;
        else return -1;
        long target = base + offset;
        if (hd.writable) {
            if (target < 0) return -1;
            hd.cursor = (int) target;
            return target;
        }
        long pos;
        // SDK: moving past the file bounds is an error and leaves the position unchanged.
        if (target < 0 || target > len) return -1;
        pos = target;
        hd.cursor = (int) pos;
        return pos;
    }

    /** Cursor position, or -1 for an invalid handle. */
    public long tell(int h) {
        Handle hd = openFile(h);
        return hd == null ? -1 : hd.cursor;
    }

    /** 1 at end of file, 0 before it, -1 for an invalid handle. */
    public int isEof(int h) {
        Handle hd = openFile(h);
        if (hd == null) return -1;
        return hd.cursor >= hd.file.length ? 1 : 0;
    }

    public int commit(int h) { return openFile(h) == null ? -1 : 0; }

    // ---- find (4677 .. 4702) ----

    /** splitFindPattern (4835s): directory part and wildcard mask. */
    static String[] splitFindPattern(String raw) {
        String s = raw.replace('/', '\\').trim();
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == 0) end--;
        s = s.substring(0, end);
        if (s.trim().length() == 0 || s.length() > MAX_PATH) return null;
        int idx = s.lastIndexOf('\\');
        if (idx >= 0) {
            String mask = s.substring(idx + 1);
            return new String[] { s.substring(0, idx + 1), mask.length() == 0 ? "*" : mask };
        }
        if (s.length() >= 2 && s.charAt(1) == ':') {
            String mask = s.substring(2);   // drive-only branch: inferred
            return new String[] { Str.of(s.substring(0, 2), "\\"), mask.length() == 0 ? "*" : mask };
        }
        return new String[] { "C:\\", s };
    }

    /**
     * fn_141 wildcard match: '*' is any run, '?' one character, everything else literal.
     * Whole-name match, ASCII case-insensitive (same rule as the former regex with CASE_INSENSITIVE).
     */
    static boolean wildMatch(String mask, String name) {
        return wm(mask, 0, name, 0);
    }

    private static boolean wm(String p, int pi, String s, int si) {
        while (pi < p.length()) {
            char c = p.charAt(pi);
            if (c == '*') {
                for (int k = si; k <= s.length(); k++) if (wm(p, pi + 1, s, k)) return true;
                return false;
            }
            if (si >= s.length()) return false;
            char sc = s.charAt(si);
            if (c != '?' && asciiLower(c) != asciiLower(sc)) return false;
            pi++;
            si++;
        }
        return si == s.length();
    }

    public Hit findFirst(String pattern) {
        if (findHandles.size() >= MAX_FIND) return null;
        String[] sp = splitFindPattern(pattern);
        if (sp == null) return null;
        String dirPath = normalize(sp[0]);
        Node dir = dirPath == null ? null : resolveNormalized(dirPath);
        if (dir == null || !dir.dir) return null;
        Vector names = new Vector();
        Enumeration en = dir.children.elements();
        while (en.hasMoreElements()) {
            Node c = (Node) en.nextElement();
            if (wildMatch(sp[1], c.name)) names.addElement(c.name);
        }
        sortByLower(names);
        if (names.size() == 0) return null;
        while (findHandles.containsKey(nextFind)) nextFind++;
        int h = nextFind++;
        findHandles.put(h, new Find(names));
        return new Hit(h, (String) names.elementAt(0));
    }

    public String findNext(int h) {
        Find f = (Find) findHandles.get(h);
        if (f == null) return null;
        int next = f.index + 1;
        if (next >= f.names.size()) return null;
        f.index = next;
        return (String) f.names.elementAt(next);
    }

    public int findClose(int h) { return findHandles.remove(h) != null ? 0 : -1; }
}
