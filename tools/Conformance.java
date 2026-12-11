import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Differential test of the compiler: runs every test method in tests/conformance on the host JVM,
 * then compiles the same classes into a kernel, boots it in QEMU and checks it prints identical
 * results. A test is any non-private static method with no parameters returning a primitive or a
 * single-line String.
 *
 * <p>Run from the repository root with {@code make conformance}.
 */
public class Conformance {

    static final Path TESTS = Harness.ROOT.resolve("tests/conformance");
    static final Path OUT = Harness.ROOT.resolve("build/conformance");
    static final String PACKAGE = "duke.conformance";
    static final String DONE = "DUKE-CONFORMANCE-DONE";

    /** {@code --gc-stress N} collects every N allocations while the suite runs. */
    static int gcStress;
    /** {@code --shards N} splits the tests across N kernels, booted at once. */
    static int shards = 1;

    public static void main(String[] args) throws Exception {
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--gc-stress" -> gcStress = Integer.parseInt(args[i + 1]);
                case "--shards" -> shards = Integer.parseInt(args[i + 1]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        Harness.deleteRecursively(OUT);
        List<Path> testSources = Harness.javaFiles(TESTS);

        Path hostClasses = OUT.resolve("host");
        Harness.javac(List.of("-d", hostClasses.toString()), testSources);
        Map<String, Method> tests = new LinkedHashMap<>();
        Map<String, String> expected = new LinkedHashMap<>();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {hostClasses.toUri().toURL()})) {
            for (Path source : testSources) {
                String simpleName = source.getFileName().toString().replace(".java", "");
                Class<?> c = loader.loadClass(PACKAGE + "." + simpleName);
                Method[] methods = c.getDeclaredMethods();
                Arrays.sort(methods, Comparator.comparing(Method::getName));
                for (Method m : methods) {
                    int mods = m.getModifiers();
                    if (!Modifier.isStatic(mods) || Modifier.isPrivate(mods) || m.getParameterCount() != 0
                            || m.getReturnType() == void.class || m.isSynthetic()) {
                        continue;
                    }
                    m.setAccessible(true);
                    String name = simpleName + "." + m.getName();
                    tests.put(name, m);
                    expected.put(name, normalize(m.invoke(null)));
                }
            }
        }

        // Dealt round-robin, so each shard gets a share of every test class's slow methods.
        Path gen = OUT.resolve("gen");
        List<String> names = new ArrayList<>(tests.keySet());
        int count = Math.max(1, Math.min(shards, names.size()));
        List<String> mains = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            Map<String, Method> share = new LinkedHashMap<>();
            for (int i = s; i < names.size(); i += count) {
                share.put(names.get(i), tests.get(names.get(i)));
            }
            String main = count == 1 ? "Main" : "Main" + s;
            writeMain(gen, share, main);
            mains.add(main);
        }

        // One javac for every shard; dukec then compiles what each Main reaches.
        Path kernelClasses = OUT.resolve("kclasses");
        Harness.compileKernel(kernelClasses, List.of(TESTS, gen));
        List<Path> dirs = new ArrayList<>();
        List<Future<Integer>> boots = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(count);
        for (String main : mains) {
            Path dir = count == 1 ? OUT : OUT.resolve(main.toLowerCase());
            Files.createDirectories(dir);
            dirs.add(dir);
            boots.add(pool.submit(() -> {
                Path esp = Harness.buildImage(kernelClasses, PACKAGE.replace('.', '/') + "/" + main + ".main", dir);
                // The whole GC-stress run took 150 s on a fast CI runner and over twice that on a slow one.
                return Harness.runStatus(dir.resolve("boot.txt"), "tools/boot-test.sh", esp.toString(),
                        dir.resolve("serial.log").toString(), DONE, "600");
            }));
        }
        pool.shutdown();
        Map<String, String> actual = new LinkedHashMap<>();
        List<Path> failedBoots = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            if (boots.get(s).get() != 0) {
                failedBoots.add(dirs.get(s));
            }
            actual.putAll(parse(dirs.get(s).resolve("serial.log")));
        }
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String got = actual.get(e.getKey());
            if (got == null) {
                failures.add(e.getKey() + ": no result (kernel stopped before reaching it)");
            } else if (!got.equals(e.getValue())) {
                failures.add(e.getKey() + ": expected \"" + e.getValue() + "\", got \"" + got + "\"");
            }
        }

        int passed = expected.size() - failures.size();
        failures.forEach(f -> System.out.println("FAIL " + f));
        for (Path dir : failedBoots) {
            System.out.println(Files.readString(dir.resolve("boot.txt")));
        }
        String summary = "conformance" + (gcStress > 0 ? " (GC every " + gcStress + " allocations)" : "")
                + (count > 1 ? " in " + count + " shards" : "") + ": " + passed + "/" + expected.size() + " passed";
        System.out.println(summary);
        writeStepSummary(summary, failures);
        System.exit(failures.isEmpty() && failedBoots.isEmpty() ? 0 : 1);
    }

    static String normalize(Object value) {
        return switch (value) {
            case null -> "null";
            case Boolean b -> b ? "1" : "0";
            case Character c -> Long.toString(c);
            case Number n -> Long.toString(n.longValue());
            case String s -> {
                if (s.contains("\n")) {
                    throw new IllegalArgumentException("string results must be single-line: " + s);
                }
                yield s;
            }
            default -> throw new IllegalArgumentException("unsupported test result type " + value.getClass());
        };
    }

    static void writeMain(Path gen, Map<String, Method> tests, String className) throws IOException {
        StringBuilder src = new StringBuilder();
        src.append("package ").append(PACKAGE).append(";\n\n");
        src.append("import duke.kernel.Console;\nimport duke.kernel.Kernel;\n\n");
        // Full bring-up, so the suite runs on the real memory system (paging, growable heap).
        src.append("final class ").append(className).append(" {\n    static void main() throws Exception {\n        Kernel.init();\n");
        if (gcStress > 0) {
            src.append("        duke.rt.Heap.stress(").append(gcStress).append(");\n");
        }
        for (Map.Entry<String, Method> e : tests.entrySet()) {
            String call = e.getKey() + "()";
            Class<?> type = e.getValue().getReturnType();
            String value;
            if (type == boolean.class) {
                value = "(" + call + " ? 1L : 0L)";
            } else if (type == String.class) {
                value = "String.valueOf((Object) " + call + ")";
            } else {
                value = "(long) " + call;
            }
            src.append("        Console.print(\"").append(e.getKey()).append("=\");\n");
            src.append("        Console.print(").append(value).append(");\n");
            src.append("        Console.println(\"\");\n");
        }
        src.append("        Console.println(\"gc: \" + duke.rt.Heap.collections() + \" collections, timer: \"\n"
                + "                + duke.kernel.time.Timer.ticks() + \" interrupts taken\");\n");
        src.append("        Console.println(\"").append(DONE).append("\");\n    }\n}\n");
        Path file = gen.resolve(PACKAGE.replace('.', '/')).resolve(className + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, src);
    }

    static Map<String, String> parse(Path serial) throws IOException {
        Map<String, String> results = new LinkedHashMap<>();
        Pattern line = Pattern.compile("([A-Za-z0-9_]+\\.[A-Za-z0-9_]+)=(.*)");
        for (String l : Harness.readSerial(serial).split("\n")) {
            Matcher m = line.matcher(l);
            if (m.matches()) {
                results.put(m.group(1), m.group(2));
            }
        }
        return results;
    }

    static void writeStepSummary(String summary, List<String> failures) throws IOException {
        String path = System.getenv("GITHUB_STEP_SUMMARY");
        if (path == null) {
            return;
        }
        StringBuilder md = new StringBuilder("### " + summary + "\n");
        for (String f : failures) {
            md.append("- ").append(f).append('\n');
        }
        Files.writeString(Path.of(path), md, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }
}
