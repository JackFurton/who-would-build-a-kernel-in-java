import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Unmodified busybox in ring 3: builds it static against musl from the release tarball, puts it on
 * the sample disk at /bin/busybox, and checks each command line below prints the same and exits the
 * same on Duke as on Linux. Needs Docker. Run from the repository root with {@code make busybox-test}.
 */
public class BusyboxTest {

    static final Path ROOT = Path.of("").toAbsolutePath();
    static final Path OUT = ROOT.resolve("build/busybox");
    static final String VERSION = "1.37.0";
    static final String TARBALL = "busybox-" + VERSION + ".tar.bz2";
    static final String SHA256 = "3311dff32e746499f4df0d5df04d7eb396382d7e108bb9250e7b519b837043a4";
    static final String ALPINE = CTests.ALPINE;
    // tc needs the CBQ definitions Linux 6.8's headers dropped. Without its own line editor, which
    // wants raw mode and ANSI escapes the console doesn't draw, ash reads lines Duke's editor has
    // edited. Standalone, it runs applets with no links in PATH, which FAT can't hold, by running
    // /bin/busybox rather than /proc/self/exe. ls leaves out color unless asked, since the console
    // would show the escapes as text.
    static final String CONFIG = "sed -i 's/^CONFIG_TC=y/# CONFIG_TC is not set/; "
            + "s/^# CONFIG_STATIC is not set/CONFIG_STATIC=y/; "
            + "s/^CONFIG_FEATURE_EDITING=y/# CONFIG_FEATURE_EDITING is not set/; "
            + "s/^# CONFIG_FEATURE_PREFER_APPLETS is not set/CONFIG_FEATURE_PREFER_APPLETS=y/; "
            + "s/^# CONFIG_FEATURE_SH_STANDALONE is not set/CONFIG_FEATURE_SH_STANDALONE=y/; "
            + "s/^CONFIG_FEATURE_LS_COLOR_IS_DEFAULT=y/# CONFIG_FEATURE_LS_COLOR_IS_DEFAULT is not set/; "
            + "s|^CONFIG_BUSYBOX_EXEC_PATH=.*|CONFIG_BUSYBOX_EXEC_PATH=\"/bin/busybox\"|' .config; "
            + "yes '' | make -s oldconfig >/dev/null";

    /** Each one argv after "busybox". No argument may hold a double quote, which the shell can't type. */
    static final List<List<String>> CASES = List.of(
            List.of("echo", "hello from busybox"),
            List.of("true"),
            List.of("false"),
            List.of("pwd"),
            List.of("uname", "-m"),
            List.of("cat", "/hello.txt", "/A Long File Name.md"),
            List.of("cat", "/nope"),
            List.of("wc", "-c", "/big.bin"),
            List.of("md5sum", "/big.bin"),
            List.of("sha256sum", "/big.bin"),
            List.of("seq", "3"),
            List.of("sort", "/hello.txt", "/README.TXT", "/docs/deeper/NOTES.TXT"),
            List.of("grep", "-c", "o", "/hello.txt"),
            List.of("sed", "s/FAT/fat/", "/hello.txt"),
            List.of("awk", "BEGIN { print 6 * 7 }"),
            List.of("expr", "6", "*", "7"),
            List.of("basename", "/docs/deeper/NOTES.TXT"),
            List.of("sleep", "0.1"),
            List.of("sh", "-c", "x=duke; echo $x $((6 * 7))"),
            List.of("sh", "-c", "for i in 1 2 3; do echo $i; done"),
            List.of("sh", "-c", "echo $(echo nested)"),
            List.of("printf", "%s-%d\\n", "a", "5"),
            List.of("printf", "%x\\n", "255"),
            List.of("sh", "-c", "/bin/busybox echo piped | /bin/busybox wc -c"),
            List.of("sh", "-c", "exit 3"),
            List.of("sh", "-c", "PATH=/bin; busybox echo found in PATH | busybox wc -c"),
            List.of("sh", "-c", "test -d /docs && echo dir; [ -f /hello.txt ] && echo file; [ -e /nope ] || echo missing"),
            List.of("ls", "-1", "/bin"),
            List.of("ls", "-1a", "/docs/deeper"),
            List.of("ls", "-1p", "/docs"),
            List.of("ls", "-1R", "/docs"),
            List.of("ls", "-1", "/hello.txt", "/docs"),
            List.of("ls", "/nope"),
            List.of("stat", "-c", "%n %s %F", "/hello.txt", "/empty.txt", "/big.bin"),
            List.of("stat", "-c", "%n %F", "/docs"),
            List.of("find", "/docs"),
            List.of("find", "/docs", "-type", "f"),
            List.of("sh", "-c", "/bin/busybox find /bin -name c* | /bin/busybox sort"),
            List.of("sh", "-c", "cd /docs && pwd && ls -1 deeper && cd .. && pwd"),
            List.of("sh", "-c", "cd docs/deeper; /bin/busybox pwd; /bin/busybox cat NOTES.TXT ../../hello.txt"),
            List.of("sh", "-c", "cd /docs && /bin/busybox find ."),
            List.of("sh", "-c", "cd /bin && ./busybox echo run by a relative path"),
            List.of("sh", "-c", "cd /nope"),
            List.of("sh", "-c", "cd /hello.txt"),
            // On Linux only / itself is writable (the sample's entries are mounted read-only) and
            // every case gets a fresh container, while on Duke files stay for the cases after. So
            // each of these writes to a name of its own, at the top.
            List.of("sh", "-c", "echo hello > /out.txt; cat /out.txt"),
            List.of("sh", "-c", "echo one > /append.txt; echo two >> /append.txt; cat /append.txt"),
            List.of("sh", "-c", "cp /hello.txt /copy.txt && cmp /hello.txt /copy.txt && echo same"),
            List.of("sh", "-c", "cp /big.bin /big-copy.bin && md5sum /big-copy.bin"),
            List.of("sh", "-c", "seq 2000 > /seq.txt; tail -n 2 /seq.txt; wc -c /seq.txt"),
            List.of("sh", "-c", "echo x > /docs/nope/y.txt"),
            List.of("sh", "-c", "echo x > /hello.txt/y"),
            List.of("sh", "-c", "echo gone > /rm.txt; rm /rm.txt; ls /rm.txt"),
            List.of("sh", "-c", "mkdir -p /made/a/b && echo deep > /made/a/b/f.txt && cat /made/a/b/f.txt && ls -1R /made"),
            List.of("sh", "-c", "mkdir /rmd && rmdir /rmd && ls -d /rmd"),
            List.of("sh", "-c", "mkdir /full && echo x > /full/x && rmdir /full"),
            List.of("sh", "-c", "mkdir /hello.txt"),
            List.of("sh", "-c", "rm /docs"),
            List.of("sh", "-c", "echo moved > /mv1.txt && mv /mv1.txt /mv2.txt && cat /mv2.txt && ls /mv1.txt"),
            List.of("sh", "-c", "mkdir -p /mvd/in && echo in > /mvd/in/f && mv /mvd/in /mvd-out && cat /mvd-out/f && ls -1 /mvd"),
            List.of("sh", "-c", "mkdir -p /rmr/a/b && echo x > /rmr/a/b/f && rm -r /rmr && ls /rmr"),
            // httpd goes into the background, and wget reaches it over loopback.
            List.of("sh", "-c", "/bin/busybox httpd -p 8081 -h /docs && /bin/busybox wget -qO- http://127.0.0.1:8081/deeper/NOTES.TXT"));

    /** Lines typed into an interactive busybox sh, each with what it prints. */
    static final List<List<String>> SESSION = List.of(
            List.of("echo hello from an interactive sh", "hello from an interactive sh\n"),
            List.of("cd /docs", ""),
            List.of("pwd", "/docs\n"),
            List.of("ls", "deeper\n"),
            List.of("cd deeper; cat NOTES.TXT", "nested\n"),
            List.of("exit", ""));

    public static void main(String[] args) throws Exception {
        Path busybox = build();
        Path root = OUT.resolve("root");
        deleteTree(root);
        FatImage.writeSampleDirectory(root);
        Files.copy(busybox, root.resolve("bin/busybox"));

        Map<String, byte[]> files = new LinkedHashMap<>(FatImage.sample());
        files.put("bin/busybox", Files.readAllBytes(busybox));
        List<String> lines = new ArrayList<>();
        for (List<String> argv : CASES) {
            StringBuilder line = new StringBuilder("run /bin/busybox");
            for (String arg : argv) {
                if (arg.contains("\"")) {
                    throw new IllegalArgumentException("can't type a double quote: " + arg);
                }
                line.append(' ').append(arg.contains(" ") || arg.isEmpty() ? "\"" + arg + "\"" : arg);
            }
            lines.add(line.toString());
        }
        StringBuilder typed = new StringBuilder("run /bin/busybox sh");
        // ash has no job control without process groups, and says so. Duke's line editor echoes
        // each key as the key, a space and a backspace, which the harness keeps.
        StringBuilder shown = new StringBuilder("sh: can't access tty; job control turned off\n");
        for (List<String> step : SESSION) {
            typed.append('\n').append(step.get(0));
            shown.append("# ").append(step.get(0).replaceAll("(.)", "$1 \b")).append('\n').append(step.get(1));
        }
        lines.add(typed.toString());
        Path dukeDir = OUT.resolve("duke");
        Files.createDirectories(dukeDir);
        List<JsTests.Result> onDuke = JsTests.runLinesOnDuke(dukeDir, "busybox.img", files, lines);

        int failures = 0;
        for (int i = 0; i < CASES.size(); i++) {
            int at = i;
            JsTests.Result expected = JsTests.run(onLinux(root, CASES.get(i)));
            failures += JsTests.check(String.join(" ", CASES.get(i)), "linux", "duke", expected,
                    () -> at < onDuke.size() ? onDuke.get(at)
                            : new JsTests.Result("not run: an earlier command hung the kernel\n", -1));
        }
        failures += JsTests.check("interactive sh", "expected", "duke", new JsTests.Result(shown.toString(), 0),
                () -> onDuke.size() > CASES.size() ? onDuke.get(CASES.size())
                        : new JsTests.Result("not run: an earlier command hung the kernel\n", -1));
        System.out.println("busybox-test: " + CASES.size() + " commands and a session, " + failures + " failures");
        if (failures > 0) {
            System.exit(1);
        }
    }

    /**
     * The same tree at the same paths: each top-level entry of {@code root} mounted at /, its bin
     * over Alpine's, so a command line means the same file on both sides.
     */
    static List<String> onLinux(Path root, List<String> argv) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker", "run", "-q", "--rm", "--platform", "linux/amd64"));
        try (Stream<Path> entries = Files.list(root)) {
            for (Path entry : entries.sorted().toList()) {
                command.add("-v");
                command.add(entry + ":/" + entry.getFileName() + ":ro");
            }
        }
        command.add(ALPINE);
        // Docker carries stdout and stderr as two streams and interleaves them as they arrive, so
        // a line of each can come out swapped. Joined inside the container, they keep their order.
        command.addAll(List.of("/bin/busybox", "sh", "-c", "exec \"$0\" \"$@\" 2>&1", "/bin/busybox"));
        command.addAll(argv);
        return command;
    }

    /** The binary, built once per version and configuration and kept in build/busybox. */
    static Path build() throws Exception {
        Path binary = OUT.resolve("busybox");
        Path stamp = OUT.resolve("built-from");
        String recipe = TARBALL + " " + SHA256 + "\n" + ALPINE + "\n" + CONFIG + "\n";
        if (Files.exists(binary) && Files.exists(stamp) && Files.readString(stamp).equals(recipe)) {
            return binary;
        }
        Files.createDirectories(OUT);
        Path tarball = OUT.resolve(TARBALL);
        if (!Files.exists(tarball) || !sha256(tarball).equals(SHA256)) {
            System.out.println("busybox-test: downloading " + TARBALL);
            download(tarball);
        }
        System.out.println("busybox-test: building busybox " + VERSION + " (a few minutes the first time)");
        // Under Docker on an arm64 Mac, x86 gcc runs in qemu-user and now and then segfaults on a
        // file it compiles fine the next time, so a crash gets another go where the build left off.
        String script = "set -e; apk add -q gcc make musl-dev linux-headers bzip2 perl >/dev/null; "
                + "mkdir /src; tar xjf /b/" + TARBALL + " -C /src --strip-components 1; cd /src; "
                + "make -s defconfig >/dev/null 2>&1; " + CONFIG + "; "
                + "for try in $(seq 20); do "
                + "if make -s -j$(nproc) busybox >/tmp/build.log 2>&1; then cp busybox /b/busybox; exit 0; fi; "
                + "grep -q 'Segmentation fault' /tmp/build.log || break; done; tail -40 /tmp/build.log; exit 1";
        JsTests.Result built = JsTests.run(List.of("docker", "run", "--rm", "--platform", "linux/amd64",
                "-v", OUT + ":/b", ALPINE, "sh", "-c", script));
        if (built.exit() != 0) {
            System.out.println("FAIL building busybox\n" + built.output().indent(4));
            System.exit(1);
        }
        Files.writeString(stamp, recipe);
        return binary;
    }

    /** busybox.net goes unreachable from CI for stretches, and Debian keeps the identical tarball. */
    static final List<String> MIRRORS = List.of("https://busybox.net/downloads/" + TARBALL,
            "https://deb.debian.org/debian/pool/main/b/busybox/busybox_" + VERSION + ".orig.tar.bz2");

    static void download(Path tarball) throws Exception {
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30)).build();
        List<String> failures = new ArrayList<>();
        for (String url : MIRRORS) {
            try {
                HttpResponse<Path> got = http.send(HttpRequest.newBuilder(URI.create(url)).build(),
                        HttpResponse.BodyHandlers.ofFile(tarball));
                if (got.statusCode() == 200 && sha256(tarball).equals(SHA256)) {
                    return;
                }
                failures.add(url + ": HTTP " + got.statusCode() + (got.statusCode() == 200 ? ", the wrong sha256" : ""));
            } catch (IOException e) {
                failures.add(url + ": " + e);
            }
            Files.deleteIfExists(tarball);
        }
        throw new IllegalStateException("couldn't download " + TARBALL + "\n" + String.join("\n", failures));
    }

    static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.delete(p);
            }
        }
    }
}
