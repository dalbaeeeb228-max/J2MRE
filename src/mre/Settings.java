package mre;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Hashtable;
import javax.microedition.rms.RecordStore;

/** Emulator settings, kept in one record store record. Defaults: FPS counter off, game icons on. */
final class Settings {
    private static final String STORE = "J2MRE_CFG";
    static boolean showFps = false;
    static boolean showIcons = true;
    /** 0 fit, 1 whole-number multiple, 2 stretch. */
    static int scaleMode = 0;
    /** Dark theme is the default; false gives the light theme. */
    static boolean dark = true;

    static int bg() { return dark ? 0x101418 : 0xFFFFFF; }
    static int fg() { return dark ? 0xE6E8EB : 0x000000; }
    static int sel() { return dark ? 0x2A4A6B : 0xCFE3F7; }

    /** Key scheme, see KeyCodes.map: 0 default, 1 digits as arrows, 2 soft keys swapped. */
    static int keyScheme = 0;
    /** The user's key map: phone key code (Integer) to game key code (Integer). Persisted as record 3. */
    static Hashtable keyMap = new Hashtable();
    /** File name of the game played last, or null. */
    static String lastGame;

    private Settings() { }

    static void load() {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore(STORE, true);
            if (rs.getNumRecords() >= 1) {
                byte[] b = rs.getRecord(1);
                if (b != null && b.length >= 3) {
                    showFps = b[0] == 1;
                    showIcons = b[1] == 1;
                    scaleMode = b[2] < 0 || b[2] > 2 ? 0 : b[2];
                    if (b.length >= 4) keyScheme = b[3] < 0 || b[3] > 2 ? 0 : b[3];
                    if (b.length >= 5) dark = b[4] != 0;
                }
            }
            if (rs.getNumRecords() >= 2) {
                byte[] g = rs.getRecord(2);
                lastGame = (g == null || g.length == 0) ? null : new String(g);
            }
            if (rs.getNumRecords() >= 3) {
                byte[] k = rs.getRecord(3);
                if (k != null && k.length >= 4) {
                    DataInputStream in = new DataInputStream(new ByteArrayInputStream(k));
                    int n = in.readInt();
                    Hashtable m = new Hashtable();
                    for (int i = 0; i < n && i < 256; i++) m.put(new Integer(in.readInt()), new Integer(in.readInt()));
                    keyMap = m;
                }
            }
        } catch (Throwable ignore) {
            // no store yet or no access: keep the defaults
        } finally {
            close(rs);
        }
    }

    static void save() {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore(STORE, true);
            byte[] b = new byte[] { (byte) (showFps ? 1 : 0), (byte) (showIcons ? 1 : 0), (byte) scaleMode, (byte) keyScheme, (byte) (dark ? 1 : 0) };
            if (rs.getNumRecords() >= 1) rs.setRecord(1, b, 0, b.length);
            else rs.addRecord(b, 0, b.length);
            byte[] g = lastGame == null ? new byte[0] : lastGame.getBytes();
            if (rs.getNumRecords() >= 2) rs.setRecord(2, g, 0, g.length);
            else rs.addRecord(g, 0, g.length);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bo);
            out.writeInt(keyMap.size());
            java.util.Enumeration keys = keyMap.keys();
            while (keys.hasMoreElements()) {
                Integer k = (Integer) keys.nextElement();
                out.writeInt(k.intValue());
                out.writeInt(((Integer) keyMap.get(k)).intValue());
            }
            out.flush();
            byte[] kb = bo.toByteArray();
            if (rs.getNumRecords() >= 3) rs.setRecord(3, kb, 0, kb.length);
            else rs.addRecord(kb, 0, kb.length);
        } catch (Throwable ignore) {
            // settings simply do not persist on this phone
        } finally {
            close(rs);
        }
    }

    private static void close(RecordStore rs) {
        if (rs == null) return;
        try { rs.closeRecordStore(); } catch (Throwable ignore) { }
    }
}
