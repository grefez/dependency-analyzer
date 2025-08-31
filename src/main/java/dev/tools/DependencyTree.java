package dev.tools;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

public class DependencyTree {

    enum OsKind { WINDOWS, UNIX }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Uso:");
            System.err.println("  java -jar jar-deps-tree.jar <ruta.jar> <clase-raiz> <src-root> [--os windows|unix]");
            System.err.println();
            System.err.println("Ejemplo:");
            System.err.println("  java -jar jar-deps-tree.jar build/libs/app.jar com.ejemplo.Main src/main/java");
            System.exit(1);
        }

        Path jarPath = Paths.get(args[0]);
        String fqcn = args[1];
        Path srcRoot = Paths.get(args[2]);
        OsKind os = parseOsArg(args);

        if (!Files.exists(jarPath)) {
            System.err.println("No existe el JAR: " + jarPath);
            System.exit(2);
        }
        if (!Files.exists(srcRoot)) {
            System.err.println("No existe la carpeta de fuentes: " + srcRoot);
            System.exit(2);
        }

        Map<String, byte[]> jarClasses = loadJarClasses(jarPath);

        String rootInternalName = fqcn.replace('.', '/');
        if (!jarClasses.containsKey(rootInternalName)) {
            System.err.println("La clase raíz no está dentro del JAR: " + fqcn);
            System.exit(3);
        }

        Map<String, Set<String>> graph = buildDependencyGraph(jarClasses);

        Set<String> reachable = new LinkedHashSet<>();
        Map<String, List<String>> treeChildren = new LinkedHashMap<>();
        buildReachableTree(rootInternalName, graph, reachable, treeChildren);

        Set<String> all = new TreeSet<>(jarClasses.keySet());
        Set<String> unused = new TreeSet<>(all);
        unused.removeAll(reachable);

        System.out.println("ÁRBOL DE DEPENDENCIAS dentro de " + jarPath.getFileName());
        printTree(rootInternalName, treeChildren, new HashSet<>(), "");

        System.out.println();
        System.out.println("== Clases NO usadas (no alcanzables desde " + fqcn + ") ==");
        if (unused.isEmpty()) {
            System.out.println("(ninguna)");
        } else {
            for (String u : unused) System.out.println(u.replace('/', '.'));
        }

        List<Path> javaToDelete = toTopLevelJavaPaths(unused, srcRoot);

        System.out.println();
        System.out.println("== Comandos para borrar .java ==");
        if (javaToDelete.isEmpty()) {
            System.out.println("(no hay ficheros .java candidatos en " + srcRoot + ")");
        } else {
            List<String> cmds = buildDeleteCommands(javaToDelete, os);
            for (String c : cmds) System.out.println(c);
        }
    }

    private static OsKind parseOsArg(String[] args) {
        for (String a : args) {
            if (a.equalsIgnoreCase("--os=windows") || a.equalsIgnoreCase("--os windows")) return OsKind.WINDOWS;
            if (a.equalsIgnoreCase("--os=unix") || a.equalsIgnoreCase("--os unix")) return OsKind.UNIX;
        }
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return (osName.contains("win")) ? OsKind.WINDOWS : OsKind.UNIX;
    }

    private static Map<String, byte[]> loadJarClasses(Path jarPath) throws IOException {
        Map<String, byte[]> map = new HashMap<>();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                if (!e.isDirectory() && e.getName().endsWith(".class")) {
                    String internalName = e.getName().substring(0, e.getName().length() - ".class".length());
                    try (InputStream in = jar.getInputStream(e)) {
                        map.put(internalName, in.readAllBytes());
                    }
                }
            }
        }
        return map;
    }

    private static Map<String, Set<String>> buildDependencyGraph(Map<String, byte[]> jarClasses) {
        Map<String, Set<String>> graph = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : jarClasses.entrySet()) {
            String owner = entry.getKey();
            Set<String> deps = analyzeClassDependencies(entry.getValue());
            deps.removeIf(d -> !jarClasses.containsKey(d));
            graph.put(owner, deps);
        }
        return graph;
    }

    private static void buildReachableTree(String root,
                                           Map<String, Set<String>> graph,
                                           Set<String> visited,
                                           Map<String, List<String>> treeChildren) {
        Deque<String> stack = new ArrayDeque<>();
        stack.push(root);
        visited.add(root);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            Set<String> deps = graph.getOrDefault(cur, Collections.emptySet());
            List<String> sorted = new ArrayList<>(deps);
            Collections.sort(sorted);
            treeChildren.put(cur, sorted);
            for (String d : sorted) {
                if (visited.add(d)) stack.push(d);
            }
        }
    }

    private static void printTree(String node,
                                  Map<String, List<String>> children,
                                  Set<String> seen,
                                  String indent) {
        boolean repeated = !seen.add(node);
        String display = node.replace('/', '.');
        System.out.println(indent + (repeated ? "↩ " : "• ") + display);
        if (repeated) return;

        List<String> kids = children.getOrDefault(node, Collections.emptyList());
        for (int i = 0; i < kids.size(); i++) {
            String child = kids.get(i);
            String prefix = (i == kids.size() - 1) ? "└─ " : "├─ ";
            printTree(child, children, seen, indent + prefix);
        }
        
    }

    private static List<Path> toTopLevelJavaPaths(Set<String> internalNames, Path srcRoot) {
        LinkedHashSet<Path> set = new LinkedHashSet<>();
        for (String internal : internalNames) {
            String topLevel = internal.split("\\$")[0];
            Path p = srcRoot.resolve(topLevel.replace('/', FileSystems.getDefault().getSeparator().charAt(0)) + ".java");
            set.add(p.normalize());
        }
        return new ArrayList<>(set);
    }

    private static List<String> buildDeleteCommands(List<Path> files, OsKind os) {
        List<String> cmds = new ArrayList<>(files.size());
        if (os == OsKind.WINDOWS) {
            for (Path p : files) {
                cmds.add("del /Q " + p.toString().replace('/', '\\'));
            }
        } else {
            for (Path p : files) {
                cmds.add("rm -f '" + p.toString().replace("'", "'\\''") + "'");
            }
        }
        return cmds;
    }

    private static Set<String> analyzeClassDependencies(byte[] classBytes) {
        Set<String> deps = new HashSet<>();
        ClassNode cn = new ClassNode();
        new ClassReader(classBytes).accept(cn, 0);

        addIfNotNull(deps, cn.superName);
        if (cn.interfaces != null) deps.addAll(cn.interfaces);

        collectFromAnnotations(deps, cn.visibleAnnotations);
        collectFromAnnotations(deps, cn.invisibleAnnotations);
        collectFromTypeAnnotations(deps, cn.visibleTypeAnnotations);
        collectFromTypeAnnotations(deps, cn.invisibleTypeAnnotations);

        if (cn.fields != null) {
            for (FieldNode f : cn.fields) {
                collectFromDescAndSig(deps, f.desc, f.signature);
                collectFromAnnotations(deps, f.visibleAnnotations);
                collectFromAnnotations(deps, f.invisibleAnnotations);
                collectFromTypeAnnotations(deps, f.visibleTypeAnnotations);
                collectFromTypeAnnotations(deps, f.invisibleTypeAnnotations);
            }
        }

        if (cn.methods != null) {
            for (MethodNode m : cn.methods) {
                collectFromDescAndSig(deps, m.desc, m.signature);
                collectFromAnnotations(deps, m.visibleAnnotations);
                collectFromAnnotations(deps, m.invisibleAnnotations);
                collectFromTypeAnnotations(deps, m.visibleTypeAnnotations);
                collectFromTypeAnnotations(deps, m.invisibleTypeAnnotations);
                collectFromParameterAnnotations(deps, m.visibleParameterAnnotations);
                collectFromParameterAnnotations(deps, m.invisibleParameterAnnotations);

                if (m.instructions != null) {
                    for (AbstractInsnNode insn : m.instructions) {
                        if (insn instanceof TypeInsnNode tin) {
                            addTypeDescriptor(deps, "L" + tin.desc + ";");
                        } else if (insn instanceof MethodInsnNode min) {
                            addIfNotNull(deps, min.owner);
                            collectFromDescAndSig(deps, min.desc, null);
                        } else if (insn instanceof FieldInsnNode fin) {
                            addIfNotNull(deps, fin.owner);
                            addTypeDescriptor(deps, fin.desc);
                        } else if (insn instanceof LdcInsnNode ldc) {
                            if (ldc.cst instanceof Type t) addAsmType(deps, t);
                        } else if (insn instanceof MultiANewArrayInsnNode man) {
                            addTypeDescriptor(deps, man.desc);
                        }
                    }
                }
            }
        }

        if (cn.recordComponents != null) {
            for (RecordComponentNode rc : cn.recordComponents) {
                collectFromDescAndSig(deps, rc.descriptor, rc.signature);
                collectFromAnnotations(deps, rc.visibleAnnotations);
                collectFromAnnotations(deps, rc.invisibleAnnotations);
            }
        }

        if (cn.innerClasses != null) {
            for (InnerClassNode ic : cn.innerClasses) {
                addIfNotNull(deps, ic.name);
                addIfNotNull(deps, ic.outerName);
            }
        }

        deps.remove(null);
        return deps;
    }

    private static void collectFromDescAndSig(Set<String> deps, String desc, String signature) {
        if (desc != null) addTypeDescriptor(deps, desc);
        if (signature != null) addSignature(deps, signature);
    }

    private static void addTypeDescriptor(Set<String> deps, String desc) {
        Type t = Type.getType(desc);
        addAsmType(deps, t);
    }

    private static void addSignature(Set<String> deps, String sig) {
        int i = 0;
        while (i < sig.length()) {
            int l = sig.indexOf('L', i);
            if (l == -1) break;
            int semi = sig.indexOf(';', l);
            if (semi == -1) break;
            String internal = sig.substring(l + 1, semi);
            addIfNotNull(deps, internal);
            i = semi + 1;
        }
    }

    private static void addAsmType(Set<String> deps, Type t) {
        switch (t.getSort()) {
            case Type.OBJECT -> addIfNotNull(deps, t.getInternalName());
            case Type.ARRAY -> addAsmType(deps, t.getElementType());
            case Type.METHOD -> {
                addAsmType(deps, t.getReturnType());
                for (Type arg : t.getArgumentTypes()) addAsmType(deps, arg);
            }
            default -> { }
        }
    }

    private static void collectFromAnnotations(Set<String> deps, List<AnnotationNode> anns) {
        if (anns == null) return;
        for (AnnotationNode an : anns) {
            if (an.desc != null) addTypeDescriptor(deps, an.desc);
            if (an.values != null) {
                for (Object v : an.values) {
                    if (v instanceof Type t) addAsmType(deps, t);
                }
            }
        }
    }

    private static void collectFromTypeAnnotations(Set<String> deps, List<TypeAnnotationNode> anns) {
        if (anns == null) return;
        for (TypeAnnotationNode an : anns) {
            if (an.desc != null) addTypeDescriptor(deps, an.desc);
        }
    }

    private static void collectFromParameterAnnotations(Set<String> deps, List<AnnotationNode>[] pans) {
        if (pans == null) return;
        for (List<AnnotationNode> l : pans) collectFromAnnotations(deps, l);
    }

    private static void addIfNotNull(Set<String> deps, String internalName) {
        if (internalName != null) deps.add(internalName);
    }
}
