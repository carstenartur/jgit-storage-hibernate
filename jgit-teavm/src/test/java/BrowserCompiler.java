import java.io.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.teavm.tooling.*;

public final class BrowserCompiler {
    static final String JG = "org/eclipse/jgit/";
    static final Map<String,String> types = Map.of(
        "java/nio/channels/Channels", "Platform",
        "java/util/concurrent/locks/Lock", "Platform$Mutex",
        "java/security/MessageDigest", JG+"util/sha1/BrowserDigest",
        "java/security/DigestOutputStream", "Platform$DigestStream",
        "java/util/concurrent/locks/ReentrantLock", "Platform$Lock",
        "java/util/concurrent/locks/ReentrantReadWriteLock", "Platform$RW",
        "java/util/concurrent/locks/ReentrantReadWriteLock$WriteLock", "Platform$Lock",
        "java/util/concurrent/locks/ReentrantReadWriteLock$ReadLock", "Platform$Lock",
        "java/util/concurrent/atomic/AtomicReferenceArray", "Platform$Cells",
        "org/slf4j/LoggerFactory", "Platform$Log");
    static byte[] adapt(InputStream stream) throws IOException {
        ClassReader reader = new ClassReader(stream);
        ClassWriter writer = new ClassWriter(0);
        ClassVisitor mapping = new ClassRemapper(writer, new Remapper(Opcodes.ASM9) {
            @Override public String map(String name) {
                if (name.equals("java/util/zip/DeflaterOutputStream")) return "Platform$Compressor";
                if (name.equals("java/net/InetAddress")) return "Platform$Host";
                if (name.equals("java/util/concurrent/TimeoutException")) return "Platform$Timeout";
                return types.getOrDefault(name,name);
            }
        });
        reader.accept(new ClassVisitor(Opcodes.ASM9, mapping) {
            @Override public MethodVisitor visitMethod(int access,String name,String desc,String sig,String[] ex) {
                var mv = super.visitMethod(access,name,desc,sig,ex);
                String owner = reader.getClassName();
                if (owner.equals(JG+"lib/Config") && name.equals("allValuesOf")) {
                    mv.visitCode();
                    mv.visitVarInsn(Opcodes.ALOAD,0);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,"java/lang/Object","getClass","()Ljava/lang/Class;",false);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,"java/lang/Class","getEnumConstants","()[Ljava/lang/Object;",false);
                    mv.visitInsn(Opcodes.ARETURN); mv.visitMaxs(1,1); mv.visitEnd();
                    return null;
                }
                if (owner.equals(JG+"lib/RepositoryCache") && name.equals("configureEviction")) {
                    mv.visitCode(); mv.visitInsn(Opcodes.RETURN); mv.visitMaxs(0,2); mv.visitEnd();
                    return null;
                }
                if (owner.equals(JG+"util/SystemReader") && Set.of("getUserConfig","getSystemConfig","getJGitConfig").contains(name)) {
                    mv.visitCode();
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,"Platform","config",desc,false);
                    mv.visitInsn(Opcodes.ARETURN); mv.visitMaxs(1,1); mv.visitEnd();
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9,mv) {
                    @Override public void visitMethodInsn(int op,String cls,String method,String descriptor,boolean itf) {
                        if (method.equals("readNBytes") && descriptor.equals("([BII)I")) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,"Platform",method,"(Ljava/io/InputStream;[BII)I",false);
                            return;
                        }
                        if (cls.equals("java/lang/Long") && method.equals("parseUnsignedLong"))
                            cls = "Platform";
                        super.visitMethodInsn(op,cls,method,descriptor,itf);
                    }
                };
            }
        },0);
        return writer.toByteArray();
    }
    public static void main(String[] args) throws Exception {
        var path = new ArrayList<File>();
        var overlay = new File("target/browser-jgit.jar");
        for (String file : System.getProperty("java.class.path").split(File.pathSeparator)) {
            var input = new File(file);
            if (!input.getName().startsWith("org.eclipse.jgit-")) { path.add(input); continue; }
            try (var jar = new JarFile(input); var out = new JarOutputStream(new FileOutputStream(overlay))) {
                for (var entry : Collections.list(jar.entries())) {
                    if (!entry.getName().startsWith(JG) || entry.isDirectory()) continue;
                    out.putNextEntry(new JarEntry(entry.getName()));
                    try (var stream = jar.getInputStream(entry)) {
                        if (entry.getName().endsWith(".class")) out.write(adapt(stream));
                        else stream.transferTo(out);
                    }
                    out.closeEntry();
                }
            }
            path.add(overlay);
        }
        TeaVMTool tool = new TeaVMTool();
        tool.setClassPath(path);
        tool.setTargetType(TeaVMTargetType.JAVASCRIPT);
        tool.setTargetDirectory(new File("target/js"));
        tool.setTargetFileName("GitText.js");
        tool.setMainClass("GitText");
        tool.setObfuscated(false);
        var log = new ConsoleTeaVMToolLog(false);
        tool.setLog(log);
        tool.generate();
        TeaVMProblemRenderer.describeProblems(tool.getDependencyInfo().getCallGraph(),tool.getProblemProvider(),log);
        if (!tool.getProblemProvider().getSevereProblems().isEmpty()) throw new IllegalStateException("TeaVM failed");
    }
}
