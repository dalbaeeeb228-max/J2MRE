package mre;

import javax.microedition.rms.RecordStore;
import vxp.Str;

/**
 * Persists a game's guest file system between launches in one MIDP RecordStore per game.
 * The store name is "fs" plus the hex hash of the game file name (RMS names are limited to 32 characters).
 * Read failures return null (the game starts with an empty file system); write failures are ignored.
 */
final class SaveStore {
    private SaveStore() {}

    static String storeName(String game) {
        return Str.of("fs", Str.hex(game.hashCode()));
    }

    static byte[] read(String game) {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore(storeName(game), false);
            if (rs.getNumRecords() < 1) return null;
            return rs.getRecord(1);
        } catch (Throwable e) {
            return null;
        } finally {
            closeQuietly(rs);
        }
    }

    static void write(String game, byte[] image) {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore(storeName(game), true);
            if (rs.getNumRecords() > 0) rs.setRecord(1, image, 0, image.length);
            else rs.addRecord(image, 0, image.length);
        } catch (Throwable e) {
            // no storage or quota: the game just starts empty next time
        } finally {
            closeQuietly(rs);
        }
    }

    private static void closeQuietly(RecordStore rs) {
        try { if (rs != null) rs.closeRecordStore(); } catch (Throwable ignore) { }
    }
}
