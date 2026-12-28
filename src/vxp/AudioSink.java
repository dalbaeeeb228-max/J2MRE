package vxp;

/**
 * Where the game's MIDI and audio requests go. The core only forwards the calls; the phone backend
 * (mre.MidpAudio) plays them with the MIDP Player. Returns false when the backend cannot play the request.
 */
public interface AudioSink {
    /** vm_midi_play_by_bytes: data is the game's buffer (a standard MIDI file starts with "MThd"). */
    boolean midiPlay(byte[] data, boolean loop);
    void midiStop();
    void midiPause();
    void midiResume();
    /** vm_audio_play_bytes for a sampled format; contentType is the MIDP type (audio/x-wav, audio/mpeg, audio/amr, audio/aac).
     *  Returns false when the backend cannot play it. */
    boolean samplePlay(byte[] data, String contentType, boolean loop);
    /** vm_audio_stop_all. */
    void stopAll();
}
