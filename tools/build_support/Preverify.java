import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.Opcodes;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Preverification for CLDC: computes StackMapTable frames for every method (ASM COMPUTE_FRAMES).
 * Input classes are CLDC-version (45) files, obfuscated by ProGuard. Output is rewritten in place as version 52 with frames.
 * Usage: java --add-exports java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED Preverify <classesDir> <apiJar>...
 * Class hierarchy for merges is taken from the CLDC/MIDP API jars and the classes directory.
 */
public class Preverify {
    static ClassLoader loader;

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        List<URL> urls = new ArrayList<URL>();
        urls.add(dir.toURI().toURL());
        for (int i = 1; i < args.length; i++) {
            urls.add(new File(args[i]).toURI().toURL());
        }
        loader = new URLClassLoader(urls.toArray(new URL[0]), null);
        int n = 0;
        for (File f : walk(dir)) {
            byte[] in = Files.readAllBytes(f.toPath());
            ClassReader cr = new ClassReader(in);
            // A writer built without the reader recomputes every frame; one built from the reader copies javac's frames.
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    return commonSuper(a, b);
                }
            };
            // ASM writes frames only for class versions >= 50, so the version is set before writing.
            ClassVisitor v52 = new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public void visit(int version, int access, String name, String signature,
                        String superName, String[] interfaces) {
                    super.visit(Opcodes.V1_8, access, name, signature, superName, interfaces);
                }
            };
            cr.accept(v52, 0);
            Files.write(f.toPath(), cw.toByteArray());
            n++;
        }
        System.out.println("preverified " + n + " classes");
    }

    static String commonSuper(String a, String b) {
        try {
            Class<?> c1 = Class.forName(a.replace('/', '.'), false, loader);
            Class<?> c2 = Class.forName(b.replace('/', '.'), false, loader);
            if (c1.isAssignableFrom(c2)) {
                return a;
            }
            if (c2.isAssignableFrom(c1)) {
                return b;
            }
            if (c1.isInterface() || c2.isInterface()) {
                return "java/lang/Object";
            }
            do {
                c1 = c1.getSuperclass();
            } while (!c1.isAssignableFrom(c2));
            return c1.getName().replace('.', '/');
        } catch (Throwable t) {
            return "java/lang/Object";
        }
    }

    static List<File> walk(File dir) {
        List<File> out = new ArrayList<File>();
        File[] fs = dir.listFiles();
        if (fs == null) {
            return out;
        }
        for (File f : fs) {
            if (f.isDirectory()) {
                out.addAll(walk(f));
            } else if (f.getName().endsWith(".class")) {
                out.add(f);
            }
        }
        return out;
    }
}
