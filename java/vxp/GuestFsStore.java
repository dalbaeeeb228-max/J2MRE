package vxp;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Enumeration;
import java.util.Hashtable;

/**
 * Snapshot of the guest file system (drives C and E) for persistence between launches.
 *
 * Format (big-endian, java.io Data streams):
 *   u32 magic 'J2FS' | u16 version (1) | u32 payloadLength | payload | u32 FNV-1a checksum of the payload
 * payload: for each drive ("C", "E"): node tree. Node = bool dir | UTF name | UTF drive | i64 modified |
 *   dir: i32 childCount, children | file: i32 length, length bytes.
 *
 * The snapshot stores file names and bytes only. It does not interpret any file's contents.
 * load() is all-or-nothing: the image is parsed into new nodes and installed only when the whole image
 * is valid; a corrupt or truncated image leaves the file system unchanged and returns the reason.
 */
public final class GuestFsStore {
    static final int MAGIC = 0x4A324653;   // "J2FS"
    static final int VERSION = 1;
    static final int MAX_DEPTH = 64;

    private GuestFsStore() {}

    public static byte[] save(GuestFs fs) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        DataOutputStream p = new DataOutputStream(payload);
        writeNode(p, fs.drive("C"), 0);
        writeNode(p, fs.drive("E"), 0);
        p.flush();
        byte[] body = payload.toByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 14);
        DataOutputStream o = new DataOutputStream(out);
        o.writeInt(MAGIC);
        o.writeShort(VERSION);
        o.writeInt(body.length);
        o.write(body, 0, body.length);
        o.writeInt(fnv1a(body));
        o.flush();
        return out.toByteArray();
    }

    /** Returns null when the image was installed, otherwise the reason it was rejected (file system unchanged). */
    public static String load(GuestFs fs, byte[] image) {
        if (image == null || image.length < 14) return "snapshot missing or too short";
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(image));
            if (in.readInt() != MAGIC) return "not a J2MRE file-system snapshot";
            int version = in.readShort() & 0xFFFF;
            if (version != VERSION) return Str.of("unsupported snapshot version ", Str.i(version));
            int len = in.readInt();
            if (len < 0 || len > image.length - 14) return "snapshot length does not match the file";
            byte[] body = new byte[len];
            in.readFully(body);
            int sum = in.readInt();
            if (sum != fnv1a(body)) return "snapshot checksum mismatch";
            DataInputStream p = new DataInputStream(new ByteArrayInputStream(body));
            Hashtable drives = new Hashtable();
            long[] used = new long[2];
            GuestFs.Node c = readNode(p, 0, used, 0);
            GuestFs.Node e = readNode(p, 0, used, 1);
            if (!c.dir || !e.dir) return "drive root is not a directory";
            if (p.available() != 0) return "unexpected data after the drives";
            drives.put("C", c);
            drives.put("E", e);
            long total = used[0] + used[1];
            if (total > GuestFs.STORAGE_LIMIT) return "snapshot exceeds the storage quota";
            fs.adoptDrives(drives, used, total);
            return null;
        } catch (IOException ex) {
            return "snapshot truncated or damaged";
        } catch (RuntimeException ex) {
            return "snapshot damaged";
        }
    }

    private static void writeNode(DataOutputStream p, GuestFs.Node n, int depth) throws IOException {
        p.writeBoolean(n.dir);
        p.writeUTF(n.name);
        p.writeUTF(n.drive);
        p.writeLong(n.modifiedSeconds);
        if (n.dir) {
            p.writeInt(n.children.size());
            Enumeration en = n.children.elements();
            while (en.hasMoreElements()) writeNode(p, (GuestFs.Node) en.nextElement(), depth + 1);
        } else {
            p.writeInt(n.length);
            p.write(n.data, 0, n.length);
        }
    }

    private static GuestFs.Node readNode(DataInputStream p, int parentDepth, long[] used, int driveIndex) throws IOException {
        int depth = parentDepth + 1;
        if (depth > MAX_DEPTH) throw new IOException("directory nesting too deep");
        boolean dir = p.readBoolean();
        String name = p.readUTF();
        String drive = p.readUTF();
        long modified = p.readLong();
        if (!"C".equals(drive) && !"E".equals(drive)) throw new IOException("bad drive");
        if (dir) {
            GuestFs.Node n = GuestFs.Node.restored(true, name, drive, modified);
            int count = p.readInt();
            if (count < 0 || count > 65536) throw new IOException("bad child count");
            for (int i = 0; i < count; i++) {
                GuestFs.Node child = readNode(p, depth, used, driveIndex);
                n.children.put(child.name.toLowerCase(), child);
            }
            return n;
        }
        int length = p.readInt();
        if (length < 0 || length > GuestFs.FILE_LIMIT) throw new IOException("bad file length");
        GuestFs.Node n = GuestFs.Node.restored(false, name, drive, modified);
        n.data = new byte[length];
        p.readFully(n.data);
        n.length = length;
        used[GuestFs.driveIndex(drive)] += length;
        return n;
    }

    static int fnv1a(byte[] b) {
        int h = 0x811C9DC5;
        for (int i = 0; i < b.length; i++) { h ^= (b[i] & 0xFF); h *= 0x01000193; }
        return h;
    }
}
