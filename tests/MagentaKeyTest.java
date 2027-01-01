import vxp.Gfx;

/** A decoded image with no mask of its own: magenta pixels are transparent, other pixels are opaque. */
public class MagentaKeyTest {
    public static void main(String[] args) {
        int magenta = Gfx.MAGENTA_565;
        int red = 0xF800;
        int[] px = {magenta, red, magenta, 0x07E0};
        byte[] a = Gfx.magentaKeyAlpha(px);
        check("magenta pixels are transparent", a[0] == 0 && a[2] == 0, true);
        check("other pixels stay opaque", a[1] == (byte) 255 && a[3] == (byte) 255, true);
        check("image without magenta has no mask", Gfx.magentaKeyAlpha(new int[] {red, 0x07E0}) == null, true);
        System.out.println(fail == 0 ? "RESULT pass=" + pass + " fail=0" : "RESULT pass=" + pass + " fail=" + fail);
    }
    static int pass, fail;
    static void check(String label, boolean ok, boolean want) {
        boolean good = ok == want;
        System.out.println((good ? "PASS " : "FAIL ") + label);
        if (good) pass++; else fail++;
    }
}
