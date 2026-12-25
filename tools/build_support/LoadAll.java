import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Host check of a finished JAR, independent of class names (works after obfuscation): loads and links every
 * .class entry, so the HotSpot verifier (-Xverify:all) sees all of them.
 * Usage: java -Xverify:all -cp LoadAll.jar:BCP LoadAll path/to/J2MRE.jar
 */
public class LoadAll {
    public static void main(String[] args) throws Exception {
        JarFile jar = new JarFile(args[0]);
        URLClassLoader loader = new URLClassLoader(new URL[] { new java.io.File(args[0]).toURI().toURL() },
            LoadAll.class.getClassLoader());
        int ok = 0, bad = 0;
        Enumeration en = jar.entries();
        while (en.hasMoreElements()) {
            JarEntry e = (JarEntry) en.nextElement();
            String n = e.getName();
            if (!n.endsWith(".class")) continue;
            String cn = n.substring(0, n.length() - 6).replace('/', '.');
            try {
                Class c = Class.forName(cn, true, loader);
                c.getDeclaredMethods();
                ok++;
            } catch (Throwable t) {
                bad++;
                System.out.println("BAD " + cn + ": " + t);
            }
        }
        System.out.println("LOADALL classes ok=" + ok + " bad=" + bad);
        System.out.println(bad == 0 && ok > 0 ? "LOADALL_OK" : "LOADALL_FAIL");
        if (bad != 0) System.exit(1);
    }
}
