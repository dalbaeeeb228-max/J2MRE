package vxp;

/** String building without the plus operator (its compiled form needs a class CLDC 1.1 lacks). */
public final class Str {
    private Str() { }
    public static String i(int v) { return Integer.toString(v); }
    public static String l(long v) { return Long.toString(v); }
    public static String of(String a, String b) { return new StringBuffer(a).append(b).toString(); }
    public static String of(String a, String b, String c) { return new StringBuffer(a).append(b).append(c).toString(); }
    public static String of(String a, String b, String c, String d) {
        return new StringBuffer(a).append(b).append(c).append(d).toString();
    }
    public static String of(String a, String b, String c, String d, String e) {
        return new StringBuffer(a).append(b).append(c).append(d).append(e).toString();
    }
    public static String of(String a, String b, String c, String d, String e, String f) {
        return new StringBuffer(a).append(b).append(c).append(d).append(e).append(f).toString();
    }
    /** Unsigned lower-case hex without leading zeros (CLDC has no Integer.toHexString). */
    public static String hex(int v) {
        if (v == 0) return "0";
        StringBuffer sb = new StringBuffer();
        for (int s = 28; s >= 0; s -= 4) {
            int d = (v >>> s) & 15;
            if (d != 0 || sb.length() > 0) sb.append((char) (d < 10 ? '0' + d : 'a' + d - 10));
        }
        return sb.toString();
    }
    /** Two-digit lower-case hex of one byte value 0..255. */
    public static String hex2(int v) {
        int b = v & 255;
        StringBuffer sb = new StringBuffer();
        sb.append((char) ((b >> 4) < 10 ? '0' + (b >> 4) : 'a' + (b >> 4) - 10));
        sb.append((char) ((b & 15) < 10 ? '0' + (b & 15) : 'a' + (b & 15) - 10));
        return sb.toString();
    }
}
