package mre;

import java.io.ByteArrayInputStream;
import javax.microedition.media.Manager;
import javax.microedition.media.Player;
import javax.microedition.media.PlayerListener;
import vxp.AudioSink;

/**
 * MIDI backend on the MIDP 2.0 Player (content type audio/midi, a standard MIDI file).
 * One Player at a time: a new request closes the previous one. Stop and release close the Player.
 * A phone without audio/midi support refuses every request (play returns false, the game gets -1).
 */
public final class MidpAudio implements AudioSink {
    static final String MIDI_TYPE = "audio/midi";
    private Player player;
    private boolean finished;   // set at END_OF_MEDIA: a finished track is never restarted by resume
    private boolean paused;

    /** True when the device reports audio/midi as a supported content type. */
    public static boolean midiSupported() {
        try {
            String[] types = Manager.getSupportedContentTypes(null);
            for (int i = 0; i < types.length; i++) if (MIDI_TYPE.equals(types[i])) return true;
        } catch (Throwable t) {
            return false;
        }
        return false;
    }

    /** Fingerprint of the track last started (length and checksum), or -1 after a stop. */
    private int lastFp = -1;

    private static int fingerprint(byte[] d) {
        int h = d.length;
        for (int i = 0; i < d.length; i++) h = h * 31 + (d[i] & 0xFF);
        return h;
    }

    /** Set once a track has ended; cleared by midiStop. While set, the game cannot restart music by itself. */
    private boolean endedSinceStop;

    /** Content type from the first bytes: MIDI, WAV, MP3 or AMR. Unknown data is tried as MIDI. */
    static String typeOf(byte[] d) {
        if (d.length >= 4 && d[0] == 'M' && d[1] == 'T' && d[2] == 'h' && d[3] == 'd') return MIDI_TYPE;
        if (d.length >= 12 && d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'A' && d[10] == 'V' && d[11] == 'E') return "audio/x-wav";
        if (d.length >= 5 && d[0] == '#' && d[1] == '!' && d[2] == 'A' && d[3] == 'M' && d[4] == 'R') return "audio/amr";
        if (d.length >= 3 && d[0] == 'I' && d[1] == 'D' && d[2] == '3') return "audio/mpeg";
        if (d.length >= 2 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xE0) == 0xE0) return "audio/mpeg";
        return MIDI_TYPE;
    }

    public boolean midiPlay(byte[] data, boolean loop) {
        if (endedSinceStop) return true;   // the track already finished: no automatic restart
        closePlayer();
        try {
            String type = typeOf(data);
            if (!MIDI_TYPE.equals(type) && !supportedType(type)) return false;
            Player p = Manager.createPlayer(new ByteArrayInputStream(data), type);
            p.realize();
            p.setLoopCount(1);   // music never loops cyclically (user request): the loop flag is ignored
            finished = false;
            p.addPlayerListener(new PlayerListener() {
                public void playerUpdate(Player src, String event, Object data) {
                    if (PlayerListener.END_OF_MEDIA.equals(event)) {
                        finished = true;
                        endedSinceStop = true;
                        try { src.stop(); } catch (Throwable ignore) { }
                    }
                }
            });
            p.start();
            player = p;
            paused = false;
            return true;
        } catch (Throwable t) {
            closePlayer();
            return false;
        }
    }

    public boolean samplePlay(byte[] data, String contentType, boolean loop) {
        closePlayer();
        try {
            Player p = Manager.createPlayer(new ByteArrayInputStream(data), contentType);
            p.realize();
            p.prefetch();
            p.start();
            player = p;
            return true;
        } catch (Throwable t) {
            closePlayer();
            return false;
        }
    }

    public void midiStop() { lastFp = -1; endedSinceStop = false; closePlayer(); }

    static boolean supportedType(String type) {
        try {
            String[] types = Manager.getSupportedContentTypes(null);
            for (int i = 0; i < types.length; i++) if (type.equals(types[i])) return true;
        } catch (Throwable t) {
            return false;
        }
        return false;
    }

    public void midiPause() {
        if (player == null || paused) return;
        try { player.stop(); paused = true; } catch (Throwable t) { closePlayer(); }
    }

    public void midiResume() {
        if (player == null || !paused || finished) return;
        try { player.start(); paused = false; } catch (Throwable t) { closePlayer(); }
    }

    public void stopAll() { closePlayer(); }

    /** Frees the Player. Call when the game ends, the screen changes or the MIDlet is destroyed. */
    public void release() { closePlayer(); }

    private void closePlayer() {
        if (player == null) return;
        try { player.stop(); } catch (Throwable ignore) { }
        try { player.close(); } catch (Throwable ignore) { }
        player = null;
        paused = false;
        finished = false;
    }
}
