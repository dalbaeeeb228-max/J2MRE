import java.util.zip.Deflater;
import java.util.zip.Inflater;
import vxp.ZInflate;

/** Host-only test: compares ZInflate with java.util.zip on generated and real data. Not part of the MIDlet. */
public class ZInflateTest {
    static int fails = 0, checks = 0;
    static void check(boolean ok, String what) { checks++; if (!ok) { fails++; System.out.println("FAIL " + what); } }

    static byte[] deflate(byte[] data, int level) {
        Deflater d = new Deflater(level);
        d.setInput(data); d.finish();
        byte[] buf = new byte[data.length * 2 + 64];
        int n = 0;
        while (!d.finished()) n += d.deflate(buf, n, buf.length - n);
        d.end();
        byte[] r = new byte[n];
        System.arraycopy(buf, 0, r, 0, n);
        return r;
    }

    static void roundTrip(String name, byte[] data, int level) throws Exception {
        byte[] comp = deflate(data, level);
        int[] used = new int[1];
        byte[] got = ZInflate.inflateZlib(comp, 0, 1 << 26, used);
        check(java.util.Arrays.equals(got, data), name + " level " + level + " data");
        check(used[0] == comp.length, name + " level " + level + " consumed " + used[0] + " of " + comp.length);
    }

    public static void main(String[] args) throws Exception {
        byte[] empty = new byte[0];
        byte[] text = new byte[200000];
        for (int i = 0; i < text.length; i++) text[i] = (byte) ("abcabcabd the quick brown fox ".charAt(i % 30));
        java.util.Random rnd = new java.util.Random(42);
        byte[] rand = new byte[100000];
        rnd.nextBytes(rand);
        byte[] mixed = new byte[300000];
        for (int i = 0; i < mixed.length; i++) mixed[i] = (i / 5000) % 2 == 0 ? (byte) rnd.nextInt(4) : (byte) (i & 0x3f);
        for (int lvl = 0; lvl <= 9; lvl += 3) {
            roundTrip("empty", empty, lvl);
            roundTrip("text", text, lvl);
            roundTrip("random", rand, lvl);
            roundTrip("mixed", mixed, lvl);
        }
        // Negative: corrupt one byte of compressed data; must throw or not match the original.
        byte[] comp = deflate(text, 6);
        for (int k = 2; k < comp.length; k += 97) {
            byte[] bad = comp.clone();
            bad[k] ^= 0x5a;
            try {
                byte[] got = ZInflate.inflateZlib(bad, 0, 1 << 26, new int[1]);
                check(!java.util.Arrays.equals(got, text), "corrupt byte " + k + " silently accepted");
            } catch (ZInflate.ZInflateException e) {
                checks++;
            }
        }
        // Negative: truncated stream must throw.
        boolean threw = false;
        try { ZInflate.inflateZlib(java.util.Arrays.copyOf(comp, comp.length / 2), 0, 1 << 26, new int[1]); }
        catch (ZInflate.ZInflateException e) { threw = true; }
        check(threw, "truncated stream accepted");
        // Negative: output limit must throw.
        threw = false;
        try { ZInflate.inflateZlib(comp, 0, 1000, new int[1]); }
        catch (ZInflate.ZInflateException e) { threw = true; }
        check(threw, "output limit not enforced");

        // Real data: every zlib stream candidate in a sample game file, cross-checked with java.util.zip.
        byte[] f = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(args.length > 0 ? args[0] : "tests/data/sample.vxp"));
        int found = 0, agreed = 0;
        for (int off = 0; off + 2 < f.length; off++) {
            int cmf = f[off] & 0xff, flg = f[off + 1] & 0xff;
            if ((cmf & 0x0f) != 8 || (((cmf << 8) | flg) % 31) != 0) continue;
            int[] used = new int[1];
            byte[] mine;
            try { mine = ZInflate.inflateZlib(f, off, 1 << 24, used); }
            catch (ZInflate.ZInflateException e) { continue; }
            // MRE runtime
            Inflater inf = new Inflater();
            inf.setInput(f, off, f.length - off);
            byte[] ref = new byte[mine.length + 16];
            int n = 0;
            while (!inf.finished() && n < ref.length) { int k = inf.inflate(ref, n, ref.length - n); if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break; n += k; }
            inf.end();
            found++;
            boolean same = n == mine.length && java.util.Arrays.equals(java.util.Arrays.copyOf(ref, n), mine);
            if (same) agreed++;
            check(same, "sample game stream at 0x" + Integer.toHexString(off) + " differs from java.util.zip");
            System.out.println("stream off=0x" + Integer.toHexString(off) + " in=" + used[0] + " out=" + mine.length);
            off += used[0] - 1;
        }
        System.out.println("sample game streams decoded: " + found + ", agreeing with java.util.zip: " + agreed);
        System.out.println("ZInflateTest checks=" + checks + " fails=" + fails);
        if (fails != 0) System.exit(1);
    }
}
