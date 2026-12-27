package mre;

/** Turns raw emulator error text into messages a user can read. Keep the wording short and in English. */
public final class Messages {
    private Messages() { }

    public static String friendly(String raw) {
        if (raw == null) return "unknown error";
        if (startsWith(raw, "fault: ")) {
            return "The game crashed.";
        }
        if (startsWith(raw, "unimplemented API ")) {
            return "This game is not supported yet.";
        }
        if (startsWith(raw, "boot failed (ELF): vm_exit_app")) {
            return "This game closes itself while loading. The game's own code decides this.";
        }
        if (raw.indexOf("instruction budget") >= 0) {
            return "The app ran too long without returning control.";
        }
        if (raw.indexOf("wall watchdog") >= 0) {
            return "The app stopped responding.";
        }
        // Anything else may carry memory addresses or internal class names: show a plain sentence instead.
        return "The game stopped unexpectedly.";
    }

    static boolean startsWith(String s, String p) { return s.length() >= p.length() && s.substring(0, p.length()).equals(p); }

    static String rest(String s, String p) { return s.substring(p.length()); }
}
