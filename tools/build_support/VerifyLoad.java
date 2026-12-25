// Хост-проверка (не входит в MIDlet): загружает и связывает классы MIDlet
// с настоящими CLDC/MIDP/JSR-75 jar. Запуск: java -Xverify:all -cp ... VerifyLoad
public class VerifyLoad {
    public static void main(String[] args) throws Exception {
        String[] names = { "vxp.ZInflate", "vxp.RawMem", "vxp.RawImage", "vxp.VxpTags", "vxp.KaiMreOffsets", "vxp.KaiMreNames", "vxp.Gfx", "vxp.GuestHeap", "vxp.GuestFs", "vxp.Cpu", "vxp.KaiMreApi", "vxp.HostLoop", "vxp.GameSession", "mre.VxpCatalog", "mre.GameInspector", "vxp.AudioSink", "mre.MidpAudio", "mre.GameCanvas", "mre.MreLauncher" };
        for (int i = 0; i < names.length; i++) {
            // initialize=true -> линковка и верификация байткода
            Class c = Class.forName(names[i], true, VerifyLoad.class.getClassLoader());
            System.out.println("LOADED+LINKED " + c.getName() + "");
        }
    }
}
