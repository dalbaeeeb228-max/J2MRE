package mre;

import java.io.IOException;
import java.io.InputStream;
import javax.microedition.io.Connector;
import javax.microedition.io.file.FileConnection;
import vxp.ZInflate;

/**
 * Reads a .vxp file through FileConnection and lists its zlib streams.
 * Heuristic scan (same rule as the host test): every offset with a valid zlib header is tried.
 */
public final class GameInspector {
    static final int MAX_FILE = 8 * 1024 * 1024;
    static final int MAX_STREAM = 2 * 1024 * 1024;

    private GameInspector() { }

    public static String describe(String url) {
        try {
            return describeBytes(readAll(url));
        } catch (IOException e) {
            return new StringBuffer("read error: ").append(e.toString()).toString();
        } catch (OutOfMemoryError e) {
            return "out of memory while reading";
        }
    }

    static byte[] readAll(String url) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(url, Connector.READ);
        try {
            long size = fc.fileSize();
            if (size < 0 || size > MAX_FILE) throw new IOException(new StringBuffer("file size not supported: ").append(size).toString());
            InputStream is = fc.openInputStream();
            try {
                byte[] buf = new byte[(int) size];
                int got = 0;
                while (got < buf.length) {
                    int k = is.read(buf, got, buf.length - got);
                    if (k < 0) break;
                    got += k;
                }
                if (got != buf.length) throw new IOException(new StringBuffer("short read: ").append(got).append(" of ").append(buf.length).toString());
                return buf;
            } finally {
                is.close();
            }
        } finally {
            fc.close();
        }
    }

    public static String describeBytes(byte[] f) {
        StringBuffer sb = new StringBuffer();
        sb.append("size ").append(f.length).append(" bytes\n");
        int count = 0;
        for (int off = 0; off + 2 < f.length; off++) {
            int cmf = f[off] & 0xff, flg = f[off + 1] & 0xff;
            if ((cmf & 0x0f) != 8 || (((cmf << 8) | flg) % 31) != 0) continue;
            int[] used = new int[1];
            byte[] d;
            try {
                d = ZInflate.inflateZlib(f, off, MAX_STREAM, used);
            } catch (ZInflate.ZInflateException e) {
                continue;
            }
            count++;
            sb.append("0x").append(Integer.toHexString(off))
              .append(": in ").append(used[0]).append(" out ").append(d.length).append('\n');
            off += used[0] - 1;
        }
        sb.append("zlib streams: ").append(count);
        return sb.toString();
    }
}
