// Host check of the on-device logic: prints what GameInspector.describeBytes returns for a sample game file.
import mre.GameInspector;
public class GameInspectorHost {
    public static void main(String[] a) throws Exception {
        byte[] f = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(a[0]));
        System.out.println(GameInspector.describeBytes(f));
    }
}
