import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/** Shared steps for the test harnesses in this directory: compile, link, lay out an ESP, boot. */
final class Harness {

    static final Path ROOT = Path.of("").toAbsolutePath();
    static final Path KERNEL_SOURCES = ROOT.resolve("kernel/src");
    static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private Harness() {
    }

    /** Runs a shell script through {@link #scriptCommand}, for checking the Windows bash lookup. */
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("usage: java tools/Harness.java <script> [args...]");
        }
        run(null, scriptCommand(args[0], Arrays.copyOfRange(args, 1, args.length)).toArray(String[]::new));
    }

    /** Compiles the kernel plus extra source roots as one java.base module. */
    static void compileKernel(Path out, List<Path> extraRoots) throws IOException {
        List<Path> roots = new ArrayList<>(List.of(KERNEL_SOURCES));
        roots.addAll(extraRoots);
        List<Path> sources = new ArrayList<>();
        for (Path root : roots) {
            sources.addAll(javaFiles(root));
        }
        String sourcePath = "java.base=" + String.join(File.pathSeparator, roots.stream().map(Path::toString).toList());
        // Same flags as KERNEL_JAVAC in the Makefile.
        javac(List.of("--system", "none", "-XDstringConcat=inline", "--module-source-path", sourcePath,
                "-d", out.toString()), sources);
    }

    static void javac(List<String> options, List<Path> sources) {
        List<String> args = new ArrayList<>(options);
        sources.forEach(p -> args.add(p.toString()));
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new));
        if (status != 0) {
            throw new IllegalStateException("javac failed");
        }
    }

    /** Runs dukec and lays the result out as a bootable ESP directory under {@code dir}. */
    static Path buildImage(Path classes, String entry, Path dir, String... extraFlags) throws Exception {
        Path elf = dir.resolve("kernel.elf");
        String compiler = ROOT.resolve("compiler/build/install/dukec/bin/dukec" + (WINDOWS ? ".bat" : "")).toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(compiler);
        if (extraFlags.length > 0) {
            cmd.addAll(Arrays.asList(extraFlags));
        } else {
            String envFlags = System.getenv("DUKEC_FLAGS");
            if (envFlags != null && !envFlags.isBlank()) {
                cmd.addAll(Arrays.asList(envFlags.trim().split("\\s+")));
            }
        }
        cmd.addAll(List.of("--classes", classes.toString(), "--entry", entry,
                "--output", elf.toString(), "--map", dir.resolve("kernel.map").toString()));
        run(dir.resolve("dukec.txt"), cmd.toArray(String[]::new));
        Path esp = dir.resolve("esp");
        run(null, scriptCommand("tools/make-esp.sh", ROOT.relativize(esp).toString(), "build/limine/BOOTX64.EFI",
            "boot/limine.conf", ROOT.relativize(elf).toString()).toArray(String[]::new));
        return esp;
    }

    static List<String> scriptCommand(String script, String... args) {
        List<String> command = new ArrayList<>();
        if (WINDOWS) {
            command.add(bash());
        }
        command.add(script);
        for (String arg : args) {
            command.add(WINDOWS ? arg.replace('\\', '/') : arg);
        }
        return command;
    }

    /**
     * Finds a non-WSL bash on Windows: {@code BASH} if exported, then {@code bash.exe} on PATH
     * outside System32/SysWOW64 (where WSL's launcher shadows Git's), then Git's sibling bin dirs.
     */
    static String bash() {
        String configured = System.getenv("BASH");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            systemRoot = "C:\\Windows";
        }
        String system32 = Path.of(systemRoot, "System32").toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        String syswow64 = Path.of(systemRoot, "SysWOW64").toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) {
            pathEnv = System.getenv("Path");
        }
        List<Path> dirs = new ArrayList<>();
        if (pathEnv != null) {
            for (String raw : pathEnv.split(File.pathSeparator)) {
                String trimmed = raw.trim();
                if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                    trimmed = trimmed.substring(1, trimmed.length() - 1);
                }
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    Path dir = Path.of(trimmed).toAbsolutePath().normalize();
                    if (!isSystemDir(dir, system32, syswow64)) {
                        dirs.add(dir);
                    }
                } catch (InvalidPathException ignored) {
                }
            }
        }
        for (Path dir : dirs) {
            Path candidate = dir.resolve("bash.exe");
            if (Files.isRegularFile(candidate)) {
                return candidate.toString();
            }
        }
        // Git for Windows puts cmd/ on PATH; bash.exe lives in sibling bin/ or usr/bin/.
        for (Path dir : dirs) {
            if (Files.isRegularFile(dir.resolve("git.exe"))) {
                Path parent = dir.getParent();
                if (parent != null) {
                    for (String rel : new String[] {"bin/bash.exe", "usr/bin/bash.exe"}) {
                        Path candidate = parent.resolve(rel);
                        if (Files.isRegularFile(candidate)) {
                            return candidate.toString();
                        }
                    }
                }
            }
        }
        return "bash";
    }

    private static boolean isSystemDir(Path dir, String system32, String syswow64) {
        String lower = dir.toString().toLowerCase(Locale.ROOT);
        return lower.equals(system32) || lower.equals(syswow64)
                || lower.startsWith(system32 + File.separator)
                || lower.startsWith(syswow64 + File.separator);
    }

    static void run(Path log, String... command) throws Exception {
        if (runStatus(log, command) != 0) {
            if (log != null) {
                System.out.print(Files.readString(log));
            }
            throw new IllegalStateException("command failed: " + String.join(" ", command));
        }
    }

    static int runStatus(Path log, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command).directory(ROOT.toFile()).redirectErrorStream(true);
        if (log != null) {
            Files.createDirectories(log.getParent());
            pb.redirectOutput(log.toFile());
        } else {
            pb.inheritIO();
        }
        return pb.start().waitFor();
    }

    /** Serial output with the terminal escape sequences Limine leaves behind removed. */
    static String readSerial(Path log) throws IOException {
        if (!Files.exists(log)) {
            return "";
        }
        return Files.readString(log).replaceAll("\\x1b\\[[0-9;=?]*[A-Za-z]", "").replace("\r", "");
    }

    static List<Path> javaFiles(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
