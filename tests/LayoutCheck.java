import mre.Layout;
public class LayoutCheck {
    static int fail = 0, pass = 0;
    static void ok(boolean c, String m) { if (c) pass++; else { fail++; System.out.println("FAIL " + m); } }
    public static void main(String[] a) {
        int[][] screens = { {128,128}, {128,160}, {176,208}, {240,320}, {320,240}, {240,400}, {480,800}, {640,360}, {1,1} };
        int[][] guests = { {240,320}, {320,240}, {176,208} };
        for (int[] g : guests) for (int[] d : screens) for (int mode = 0; mode <= 2; mode++) {
            String tag = "guest " + g[0] + "x" + g[1] + " on " + d[0] + "x" + d[1] + " mode " + mode;
            Layout l = new Layout(g[0], g[1], d[0], d[1], mode);
            ok(l.tw >= 1 && l.th >= 1, tag + " nonempty");
            ok(l.tw <= d[0] && l.th <= d[1], tag + " fits device");
            ok(l.ox >= 0 && l.oy >= 0 && l.ox + l.tw <= d[0] && l.oy + l.th <= d[1], tag + " centred inside");
            boolean inRange = true;
            for (int x : l.xmap) if (x < 0 || x >= g[0]) inRange = false;
            for (int y : l.ymap) if (y < 0 || y >= g[1]) inRange = false;
            ok(inRange, tag + " source indices in range");
            if (mode == 0 && d[0] > 1 && d[1] > 1) {
                double want = (double) g[0] / g[1], got = (double) l.tw / l.th;
                ok(Math.abs(want - got) < 0.05 * want + 0.02, tag + " aspect kept (" + l.tw + "x" + l.th + ")");
            }
        }
        Layout s = new Layout(240, 320, 320, 240, 0);
        System.out.println("240x320 guest on 320x240 device (fit): " + s.tw + "x" + s.th + " at " + s.ox + "," + s.oy);
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
    }
}
