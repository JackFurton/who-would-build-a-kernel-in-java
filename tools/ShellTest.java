import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Drives the real kernel's shell: boots it with the serial port on pipes and the QEMU monitor (a
 * Unix socket, or loopback TCP on Windows), types commands over serial and as PS/2 keystrokes
 * (monitor "sendkey"), and checks the replies. Covers IOAPIC routing, both interrupt handlers, the
 * input ring and the shell.
 *
 * <p>Run from the repository root with {@code make shell-test}.
 */
public class ShellTest {

    static final Path ESP = Harness.ROOT.resolve("build/esp");
    static final Path OUT = Harness.ROOT.resolve("build/shell-test");
    static final int FONT_WIDTH = 8;
    static final int FONT_HEIGHT = 16;
    static final long TIMEOUT_MILLIS = 120_000;

    /** What the churn command's second loop adds up: the ids 0, 100, ... plus the lengths of "item<id>". */
    static long sumIds() {
        long sum = 0;
        for (int i = 0; i < 200000; i += 100) {
            sum += i + ("item" + i).length();
        }
        return sum;
    }

    static final StringBuffer output = new StringBuffer();
    static int checks;

    public static void main(String[] args) throws Exception {
        Harness.deleteRecursively(OUT);
        Files.createDirectories(OUT);
        // For nc: QEMU's user network takes connections to the gateway's address to the host's loopback.
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread serving = new Thread(() -> serve(server));
        serving.setDaemon(true);
        serving.start();
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = probe.getLocalPort();
        }
        int httpPort;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            httpPort = probe.getLocalPort();
        }
        Postmortem postmortem = Postmortem.in(OUT, ESP.resolveSibling("kernel.map"));
        Path fat32 = OUT.resolve("fat32.img");
        FatImage.writeSample(fat32);
        List<String> command = new ArrayList<>(Harness.scriptCommand("tools/qemu.sh", ESP.toString(), "-serial", "stdio",
                "-drive", "if=none,id=fat32,format=raw,snapshot=on,file=" + fat32,
                "-device", "virtio-blk-pci,drive=fat32",
                // Not QEMU's default 10.0.2.0/24, so only an address from DHCP reaches the gateway.
                "-netdev", "user,id=net0,net=10.0.3.0/24,hostfwd=tcp:127.0.0.1:" + httpPort + "-:80", "-device", "virtio-net-pci,netdev=net0"));
        command.addAll(postmortem.qemuArguments());
        int failures = 0;
        Process panicQemu = new ProcessBuilder(command)
                .directory(Harness.ROOT.toFile())
                .redirectErrorStream(true)
                .start();
        Thread panicReader = new Thread(() -> pump(panicQemu.getInputStream()));
        panicReader.setDaemon(true);
        panicReader.start();
        try {
            if (await("duke> ", 0)) {
                failures += check("panic", () -> type(panicQemu.getOutputStream(), "panic\n"),
                        "PANIC: requested from the shell");
            } else {
                failures++;
                System.out.println("FAIL panic: the kernel never reached its prompt");
            }
        } finally {
            stopQemu(panicQemu);
        }
        panicReader.join();
        output.setLength(0);

        Process qemu = new ProcessBuilder(command)
                .directory(Harness.ROOT.toFile())
                .redirectErrorStream(true)
                .start();
        Thread reader = new Thread(() -> pump(qemu.getInputStream()));
        reader.setDaemon(true);
        reader.start();
        OutputStream serial = qemu.getOutputStream();
        try {
            if (!await("duke> ", 0)) {
                // A triple fault exits silently under -no-reboot, which looks just like a hang.
                String state = qemu.isAlive() ? "still running" : "exited with status " + qemu.exitValue();
                System.out.println("shell-test: " + Runtime.getRuntime().availableProcessors() + " cores; busiest processes:");
                new ProcessBuilder("sh", "-c", "ps -eo pid,pcpu,etime,args --sort=-pcpu 2>/dev/null | head -12 || ps -Ao pid,pcpu,etime,command -r | head -12")
                        .inheritIO().start().waitFor();
                System.out.print(postmortem.report());
                stopQemu(qemu);
                Files.writeString(OUT.resolve("serial.log"), output.toString());
                System.out.println("shell-test: the kernel never reached its prompt (QEMU " + state + "); QEMU said:\n"
                        + clean(output.toString()).indent(4));
                System.exit(1);
            }
            failures += check("serial", () -> type(serial, "echo hello over serial\n"), "hello over serial");
            failures += check("serial editing", () -> type(serial, "ecxx\u007f\u007fho fixed\n"), "fixed");
            failures += check("serial left arrow insert", () -> type(serial, "echo due\u001b[Dk\n"), "\nduke\n");
            failures += check("serial right arrow", () -> type(serial,
                    "echo duk\u001b[D\u001b[Ce\n"), "\nduke\n");
            failures += check("serial home", () -> type(serial,
                    "duke\u001b[Hecho \n"), "\nduke\n");
            failures += check("serial end", () -> type(serial,
                    "echo duk\u001b[D\u001b[D\u001b[Fe\n"), "\nduke\n");
            failures += check("serial delete", () -> type(serial,
                    "echo dukxe\u001b[D\u001b[D\u001b[3~\n"), "\nduke\n");
            failures += check("serial split escape sequence", () -> {
                type(serial, "echo due\u001b");
                Thread.sleep(50);
                type(serial, "[");
                Thread.sleep(50);
                type(serial, "Dk\n");
            }, "\nduke\n");
            failures += check("serial up arrow", () -> type(serial, "echo up again\n\u001b[A\n"),
                    "up again\nduke> echo up again\nup again");
            failures += check("serial down arrow restores draft", () -> type(serial,
                    "echo dra\u001b[A\u001b[Bft\n"), "\ndraft\n");
            failures += check("unknown command", () -> type(serial, "frobnicate\n"), "unknown command: frobnicate (try help)");
            failures += check("ps/2 keyboard", () -> keys(postmortem, "u p t i m e ret"), "up ");
            failures += check("ps/2 shift", () -> keys(postmortem, "e c h o spc shift-d u k e shift-1 ret"), "Duke!");
            failures += check("ps/2 command history", () -> keys(postmortem,
                    "e c h o spc h i s t o r y spc 1 ret up ret"),
                    "history 1\nduke> echo history 1\nhistory 1");
            failures += check("ps/2 history restores draft", () -> keys(postmortem,
                    "e c h o spc d r a f t up down ret"), "\ndraft\n");
            failures += check("mem", () -> type(serial, "mem\n"), "frames: ");
            failures += check("threads", () -> type(serial, "threads\n"), "main: running");
            failures += check("pci host bridge", () -> type(serial, "pci\n"), "00:00.0 8086:29c0 class 06.00.00");
            failures += check("pci host bridge name", () -> type(serial, "pci\n"), "(Intel, host bridge)");
            failures += check("pci ahci", () -> type(serial, "pci\n"), "00:1f.2 8086:2922 class 01.06.01");
            failures += check("pci ahci name", () -> type(serial, "pci\n"), "(Intel, SATA AHCI controller)");
            failures += check("pci virtio blk name", () -> type(serial, "pci\n"), "(Red Hat/virtio, SCSI controller)");
            failures += check("pci virtio net name", () -> type(serial, "pci\n"), "(Red Hat/virtio, Ethernet controller)");
            failures += check("ls", () -> type(serial, "ls\n"), "A Long File Name.md  16");
            failures += check("cat", () -> type(serial, "cat hello.txt\n"), "hello from FAT32");
            failures += check("cat nested", () -> type(serial, "cat docs/deeper/notes.txt\n"), "nested");
            failures += check("touch needs a path", () -> type(serial, "touch\n"),
                    "usage: touch <path>");
            failures += check("touch creates an empty file", () -> type(serial, "touch touched.txt\nls\n"),
                    "touched.txt  0");
            failures += check("touch leaves an existing file unchanged", () -> type(serial,
                    "touch hello.txt\ncat hello.txt\n"), "hello from FAT32");
            failures += check("touch refuses a directory", () -> type(serial, "touch docs\n"),
                    "touch: docs is a directory");
            failures += check("help lists touch", () -> type(serial, "help\n"), "touch <path>");
            failures += check("hexdump first line", () -> type(serial, "hexdump /big.bin\n"), "00000000: 03 0a 11 18 1f 26 2d 34 3b 42 49 50 57 5e 65 6c  .....&-4;BIPW^el");
            failures += check("hexdump last line", () -> type(serial, "hexdump /big.bin\n"), "00001380: 83 8a 91 98 9f a6 ad b4 " + " ".repeat(25) + "........");
            failures += check("help lists hexdump", () -> type(serial, "help\n"), "hexdump <path>");
            failures += check("regions lists usable memory", () -> type(serial, "regions\n"), " bytes) usable");
            failures += check("help lists regions", () -> type(serial, "help\n"), "regions");
            failures += check("run", () -> type(serial, "run /bin/hello\n"), "hello from ring 3, I am /bin/hello");
            failures += check("run a crash", () -> type(serial, "run bin/crash\n"), "bin/crash: #GP");
            failures += check("run a text file", () -> type(serial, "run hello.txt\n"), "run: hello.txt: not an ELF file");
            failures += check("run with arguments", () -> type(serial, "run /bin/cat /docs/deeper/notes.txt\n"), "nested");
            failures += check("a program reads a file", () -> type(serial, "run /bin/cat hello.txt\n"), "hello from FAT32");
            failures += check("a program reads the keyboard", () -> {
                type(serial, "run /bin/echoline\n");
                Thread.sleep(500);
                type(serial, "typed at duke\n");
            }, "you said: typed at duke");
            failures += check("a pipeline", () -> type(serial, "run /bin/cat hello.txt | /bin/echoline\n"),
                    "you said: hello from FAT32");
            failures += check("a quoted pipe is an argument", () -> type(serial, "run /bin/cat \"|\"\n"),
                    "/bin/cat: exit status 1");
            failures += booted("an address from DHCP",
                    "net: virtio-net 52:54:00:12:34:56, 10.0.3.15/24 via 10.0.3.2 from DHCP server 10.0.3.2, dns 10.0.3.3");
            failures += check("ping the gateway", () -> type(serial, "ping 10.0.3.2\n"), "3 sent, 3 received");
            failures += check("ping sends the requested count", () -> type(serial, "ping -c 1 10.0.3.2\n"),
                    "1 sent, 1 received");
            failures += check("ping rejects a nonnumeric count", () -> type(serial, "ping -c x 10.0.3.2\n"),
                    "usage: ping [-c <count>] <host>");
            failures += check("ping rejects a zero count", () -> type(serial, "ping -c 0 10.0.3.2\n"),
                    "usage: ping [-c <count>] <host>");
            failures += check("ping an address nobody has", () -> type(serial, "ping 10.0.3.99\n"),
                    "ping: 10.0.3.99: no ARP reply from 10.0.3.99");
            failures += check("ping needs an address", () -> type(serial, "ping 10.0.2\n"),
                    "usage: ping [-c <count>] <host>");
            failures += check("ping loopback", () -> type(serial, "ping 127.0.0.1\n"), "3 sent, 3 received");
            failures += check("ping localhost", () -> type(serial, "ping -c 1 localhost\n"), "1 sent, 1 received");
            failures += check("nslookup localhost", () -> type(serial, "nslookup localhost\n"), "127.0.0.1");
            failures += check("nslookup needs a host", () -> type(serial, "nslookup\n"), "usage: nslookup <host>");
            failures += check("nslookup rejects an invalid host", () -> type(serial, "nslookup 10.0.2\n"), "usage: nslookup <host>");
            failures += check("help lists nslookup", () -> type(serial, "help\n"), "nslookup <host>");
            failures += check("cat /etc/resolv.conf", () -> type(serial, "cat /etc/resolv.conf\n"),
                    "nameserver 10.0.3.3");
            failures += check("a program reads /etc/resolv.conf", () -> type(serial, "run /bin/cat /etc/resolv.conf\n"),
                    "nameserver 10.0.3.3");
            failures += check("ls /dev", () -> type(serial, "ls /dev\n"), "urandom");
            failures += check("ls /proc", () -> type(serial, "ls /proc\n"), "meminfo");
            failures += check("cat /proc/meminfo", () -> type(serial, "cat /proc/meminfo\n"), "MemTotal:");
            failures += check("cat /proc/uptime", () -> type(serial, "cat /proc/uptime\n"), ".");
            failures += check("ls /proc lists cpuinfo", () -> type(serial, "ls /proc\n"), "cpuinfo");
            failures += check("ls /proc lists version", () -> type(serial, "ls /proc\n"), "version");
            failures += check("cat /proc/cpuinfo", () -> type(serial, "cat /proc/cpuinfo\n"), "vendor_id");
            failures += check("cat /proc/version", () -> type(serial, "cat /proc/version\n"), "Duke version 0.8");
            failures += check("a program reads /proc/meminfo", () -> type(serial, "run /bin/cat /proc/meminfo\n"),
                    "MemFree:");
            failures += check("touch /tmp/hello", () -> type(serial, "touch /tmp/hello\nls /tmp\n"), "hello  0");
            failures += check("touch /tmp refuses directory", () -> type(serial, "touch /tmp\n"), "is a directory");
            failures += check("cat /tmp/hello", () -> type(serial, "cat /tmp/hello\n"), "duke> ");
            failures += check("help lists the ping count option", () -> type(serial, "help\n"),
                    "ping [-c <count>] <address>");
            failures += check("tcp to a server on the host",
                    () -> type(serial, "nc 10.0.3.2 " + server.getLocalPort() + " hello over tcp\n"), reply("hello over tcp"));
            failures += check("tcp to a port nobody listens on", () -> type(serial, "nc 10.0.3.2 " + closedPort + " hello\n"),
                    "nc: 10.0.3.2:" + closedPort + ": connection refused");
            failures += check("nc needs a port", () -> type(serial, "nc 10.0.3.2\n"), "usage: nc <host> <port> [text]");
            failures += check("httpd", () -> type(serial, "httpd\n"), "httpd: serving on port 80");
            failures += check("httpd once a port", () -> type(serial, "httpd 80\n"), "httpd: port 80 is taken");
            failures += fetch("http get", httpPort, "GET /hello.txt HTTP/1.1", "HTTP/1.1 200 OK",
                    "Content-Type: text/plain; charset=utf-8", "Content-Length: 17", "\r\n\r\nhello from FAT32\n");
            failures += fetch("http head", httpPort, "HEAD /hello.txt HTTP/1.1", "HTTP/1.1 200 OK", "Content-Length: 17", "\r\n\r\n");
            failures += fetch("http escaped name", httpPort, "GET /a%20long%20file%20name.md HTTP/1.0", "HTTP/1.1 200 OK",
                    "long names work\n");
            failures += fetch("http a big file", httpPort, "GET /big.bin HTTP/1.1", "HTTP/1.1 200 OK", "Content-Length: 5000\r\n");
            failures += fetch("http directory without a slash", httpPort, "GET /docs?x HTTP/1.1", "HTTP/1.1 301 Moved Permanently",
                    "Location: /docs/\r\n");
            failures += fetch("http directory", httpPort, "GET /docs/ HTTP/1.1", "HTTP/1.1 200 OK", "<a href=\"deeper/\">deeper/</a>");
            failures += fetch("http missing file", httpPort, "GET /nope.txt HTTP/1.1", "HTTP/1.1 404 Not Found");
            failures += fetch("http no way out of the root", httpPort, "GET /../hello.txt HTTP/1.1", "HTTP/1.1 404 Not Found");
            failures += fetch("http post", httpPort, "POST /hello.txt HTTP/1.1", "HTTP/1.1 405 Method Not Allowed", "Allow: GET, HEAD");
            failures += fetch("http garbage", httpPort, "hello", "HTTP/1.1 400 Bad Request");
            failures += check("a pipeline needs a program on each side", () -> type(serial, "run /bin/hello |\n"),
                    "usage: run <path> [args] [| <path> [args]]...");
            failures += check("ctrl-c ends every program in a pipeline", () -> {
                type(serial, "run /bin/spin | /bin/echoline\n");
                Thread.sleep(500);
                type(serial, "\u0003");
            }, "^C\nduke> ");
            long framesBefore = freeFrames(serial);
            failures += check("ctrl-c stops a spinning program", () -> {
                type(serial, "run /bin/spin\n");
                Thread.sleep(500);
                type(serial, "\u0003");
            }, "^C\nduke> ");
            long framesAfter = freeFrames(serial);
            checks++;
            if (framesAfter == framesBefore) {
                System.out.println("ok   ctrl-c frees the program's memory");
            } else {
                System.out.println("FAIL ctrl-c frees the program's memory: " + framesBefore + " free frames before, " + framesAfter + " after");
                failures++;
            }
            failures += check("ctrl-c stops a program waiting for input", () -> {
                type(serial, "run /bin/echoline\n");
                Thread.sleep(500);
                type(serial, "\u0003");
            }, "^C\nduke> ");
            failures += checkAbsent("ctrl-c discards a partial command",
                    () -> type(serial, "echo abc\u0003"), "^C", "\nabc\n");
            failures += check("command after ctrl-c executes", () -> type(serial, "echo def\n"), "\ndef\n");
            failures += check("the prompt is back after ctrl-c", () -> type(serial, "echo prompt is back\n"), "\nprompt is back");
            failures += check("ps/2 insert", () -> keys(postmortem, "e c h o spc d u e left k ret"), "duke");
            failures += check("javascript command", () -> type(serial, "hello\n"),
                    "hello from JavaScript running in the Duke kernel");
            failures += check("date starts with year 20", () -> type(serial, "date\n"), "\n20");
            failures += check("javascript arguments", () -> type(serial, "fib 20\n"), "fib(20) = 6765");
            failures += check("javascript objects", () -> type(serial, "meminfo\n"), "freeFrames:");
            failures += check("javascript under gc", () -> type(serial, "churn\n"),
                    "churn: kept 2000, total 20000100000, ids 19900000"
                            .replace("19900000", String.valueOf(sumIds())) + ", collections ran");
            failures += check("javascript exceptions", () -> type(serial, "catches\n"),
                    "catches: RangeError: thrown | TypeError | Maximum call stack size exceeded | try | finally");
            failures += check("javascript collections", () -> type(serial, "collections\n"),
                    "collections: 9 distinct, the=3, object key, the/quick/brown");
            failures += check("javascript generators", () -> type(serial, "sequence\n"),
                    "sequence: 0,1,1,2,3,5,8,13,21,34 cleaned=true");
            failures += check("help lists registered commands", () -> type(serial, "help\n"),
                    "also: hello, date, fib, meminfo, churn, catches, collections, sequence");
            failures += check("help lists reboot", () -> type(serial, "help\n"), "clear, panic, reboot");
            failures += framebuffer(serial, postmortem);
            failures += checkExit("reboot", () -> type(serial, "reboot\n"), qemu);
        } finally {
            stopQemu(qemu);
            Files.writeString(OUT.resolve("serial.log"), output.toString());
        }
        System.out.println("shell-test: " + (checks - failures) + "/" + checks + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * Clears the screen, echoes XYZ (which lands on text row 1, under the prompt) and checks the
     * screendump pixel for pixel against the kernel's own font. The dump stays in build/shell-test.
     */
    static int framebuffer(OutputStream serial, Postmortem monitor) throws Exception {
        checks++;
        int from = output.length();
        type(serial, "clear\necho XYZ\n");
        if (!await("XYZ", from) || !await("duke> ", output.length() - 8)) {
            System.out.println("FAIL framebuffer: echo never came back");
            return 1;
        }
        Path ppm = OUT.resolve("screen.ppm");
        byte[] image = screendump(monitor, ppm);
        // P6 header: magic, width, height, max value, each followed by whitespace.
        String[] header = new String(image, 0, 32, StandardCharsets.US_ASCII).split("\\s+");
        int width = Integer.parseInt(header[1]);
        int headerLength = String.join("\n", header[0], header[1] + " " + header[2], header[3]).length() + 1;
        String glyphs = font();
        int mismatches = 0;
        for (int i = 0; i < 3; i++) {
            int c = "XYZ".charAt(i);
            for (int y = 0; y < FONT_HEIGHT; y++) {
                int bits = glyphs.charAt(c * 16 + y);
                for (int x = 0; x < FONT_WIDTH; x++) {
                    int px = i * FONT_WIDTH + x;
                    int py = FONT_HEIGHT + y;
                    int red = image[headerLength + 3 * (py * width + px)] & 0xFF;
                    boolean lit = red > 0x80;
                    if (lit != ((bits & (0x80 >> x)) != 0)) {
                        mismatches++;
                    }
                }
            }
        }
        int fontMismatches = mismatches;
        mismatches = 0;

        int tabFrom = output.length();
        type(serial, "clear\ncat tabs.txt\n");
        if (!await("A\tB", tabFrom) || !await("duke> ", Math.max(tabFrom, output.length() - 8))) {
            System.out.println("FAIL framebuffer: tabbed file did not return to the prompt");
            return 1;
        }
        keys(monitor, "x backspace");
        image = screendump(monitor, ppm);
        header = new String(image, 0, 32, StandardCharsets.US_ASCII).split("\\s+");
        width = Integer.parseInt(header[1]);
        headerLength = String.join("\n", header[0], header[1] + " " + header[2], header[3]).length() + 1;
        for (int character : new int[] {'A', 'B'}) {
            int column = character == 'A' ? 0 : 8;
            int bitsOffset = character * FONT_HEIGHT;
            for (int y = 0; y < FONT_HEIGHT; y++) {
                int bits = glyphs.charAt(bitsOffset + y);
                for (int x = 0; x < FONT_WIDTH; x++) {
                    int px = column * FONT_WIDTH + x;
                    int py = FONT_HEIGHT + y;
                    int red = image[headerLength + 3 * (py * width + px)] & 0xFF;
                    if ((red > 0x80) != ((bits & (0x80 >> x)) != 0)) {
                        mismatches++;
                    }
                }
            }
        }
        for (int y = FONT_HEIGHT; y < 2 * FONT_HEIGHT; y++) {
            for (int x = FONT_WIDTH; x < 8 * FONT_WIDTH; x++) {
                int pixel = headerLength + 3 * (y * width + x);
                if ((image[pixel] & 0xFF) != 0 || (image[pixel + 1] & 0xFF) != 0 || (image[pixel + 2] & 0xFF) != 0) {
                    mismatches++;
                }
            }
        }
        int cursorY = 3 * FONT_HEIGHT - 1;
        for (int x = 6 * FONT_WIDTH; x < 7 * FONT_WIDTH; x++) {
            int red = image[headerLength + 3 * (cursorY * width + x)] & 0xFF;
            if (red <= 0x80) {
                mismatches++;
            }
        }
        if (fontMismatches == 0 && mismatches == 0) {
            System.out.println("ok   framebuffer");
            return 0;
        }
        System.out.println("FAIL framebuffer: " + fontMismatches + " font pixels and " + mismatches
                + " tab/cursor pixels differ (see " + ppm + ")");
        return 1;
    }

    static byte[] screendump(Postmortem monitor, Path ppm) throws Exception {
        command(monitor, "screendump " + ppm);
        for (int i = 0; i < 100 && (!Files.exists(ppm) || Files.size(ppm) == 0); i++) {
            Thread.sleep(50);
        }
        Thread.sleep(200);
        return Files.readAllBytes(ppm);
    }

    /** The glyph table from the kernel's own Font class, compiled for the host. */
    static String font() throws Exception {
        Path classes = OUT.resolve("font");
        Harness.javac(List.of("-d", classes.toString()), List.of(Harness.KERNEL_SOURCES.resolve("duke/kernel/Font.java")));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[] {classes.toUri().toURL()})) {
            var field = loader.loadClass("duke.kernel.Font").getDeclaredField("GLYPHS");
            field.setAccessible(true);
            return (String) field.get(null);
        }
    }

    static void command(Postmortem monitor, String line) throws Exception {
        try (SocketChannel channel = monitor.openMonitor()) {
            channel.write(ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.US_ASCII)));
            Thread.sleep(300);
        }
    }

    /** What serve answers {@code line} with: enough to take several segments. */
    static String reply(String line) {
        StringBuilder sb = new StringBuilder("echo: " + line + "\n");
        for (int i = 1; i <= 500; i++) {
            sb.append("line ").append(i).append('\n');
        }
        return sb.toString();
    }

    /** Answers each connection's first line with {@link #reply}, then closes it. */
    static void serve(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(10_000);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                socket.getOutputStream().write(reply(in.readLine()).getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException e) {
                System.out.println("shell-test: the nc server: " + e);
            }
        }
    }

    /**
     * Sends {@code requestLine} to the guest's port 80 through QEMU's forward and checks the response,
     * read until the server closes, contains each of {@code expected} and a body as long as it says.
     */
    static int fetch(String name, int port, String requestLine, String... expected) {
        checks++;
        String response;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write((requestLine + "\r\nHost: duke\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        }
        for (String e : expected) {
            if (!response.contains(e)) {
                System.out.println("FAIL " + name + ": no \"" + e + "\" in:\n" + response.indent(4));
                return 1;
            }
        }
        Matcher declared = Pattern.compile("\r\nContent-Length: (\\d+)\r\n").matcher(response);
        int body = response.length() - response.indexOf("\r\n\r\n") - 4;
        int length = requestLine.startsWith("HEAD ") ? 0 : declared.find() ? Integer.parseInt(declared.group(1)) : -1;
        if (body != length) {
            System.out.println("FAIL " + name + ": " + body + " bytes of body, expected " + length + ", in:\n" + response.indent(4));
            return 1;
        }
        System.out.println("ok   " + name);
        return 0;
    }

    interface Action {
        void run() throws Exception;
    }

    /** Runs {@code action}, then waits for {@code expected} to appear after where output stood before. */
    static int check(String name, Action action, String expected) throws Exception {
        checks++;
        int from = output.length();
        action.run();
        if (await(expected, from)) {
            System.out.println("ok   " + name);
            return 0;
        }
        System.out.println("FAIL " + name + ": no \"" + expected + "\" in:\n" + clean(output.substring(from)).indent(4));
        return 1;
    }

    static int checkExit(String name, Action action, Process process) throws Exception {
        checks++;
        int from = output.length();
        action.run();
        if (process.waitFor(10, TimeUnit.SECONDS)) {
            System.out.println("ok   " + name + " (QEMU exited)");
            return 0;
        }
        System.out.println("FAIL " + name + ": QEMU did not exit:\n" + clean(output.substring(from)).indent(4));
        return 1;
    }

    /** Runs an action and verifies expected output appears without a forbidden output fragment. */
    /** Something the kernel printed while it booted, before the prompt. */
    static int booted(String name, String expected) {
        checks++;
        if (clean(output.toString()).contains(expected)) {
            System.out.println("ok   " + name);
            return 0;
        }
        System.out.println("FAIL " + name + ": the boot never printed \"" + expected + "\"");
        return 1;
    }

    static int checkAbsent(String name, Action action, String expected, String forbidden) throws Exception {
        checks++;
        int from = output.length();
        action.run();
        if (!await(expected, from)) {
            System.out.println("FAIL " + name + ": no \"" + expected + "\" in:\n" + clean(output.substring(from)).indent(4));
            return 1;
        }
        String actual = clean(output.substring(from));
        if (actual.contains(forbidden)) {
            System.out.println("FAIL " + name + ": unexpected \"" + forbidden + "\" in:\n" + actual.indent(4));
            return 1;
        }
        System.out.println("ok   " + name);
        return 0;
    }

    static boolean await(String text, int from) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            if (clean(output.substring(Math.min(from, output.length()))).contains(text)) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /** The free frame count from the shell's mem command. */
    static long freeFrames(OutputStream serial) throws Exception {
        int from = output.length();
        type(serial, "mem\n");
        if (!await(" free (", from)) {
            throw new IllegalStateException("mem printed nothing");
        }
        Matcher m = Pattern.compile("frames: (\\d+) free").matcher(clean(output.substring(from)));
        if (!m.find()) {
            throw new IllegalStateException("no frame count in: " + clean(output.substring(from)));
        }
        return Long.parseLong(m.group(1));
    }

    static void type(OutputStream serial, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        if (Harness.WINDOWS) {
            for (byte value : bytes) {
                serial.write(value);
                serial.flush();
                Thread.sleep(1);
            }
        } else {
            serial.write(bytes);
            serial.flush();
        }
    }

    /** Sends each space-separated QEMU key name through the human monitor's sendkey. */
    static void keys(Postmortem monitor, String names) throws Exception {
        try (SocketChannel channel = monitor.openMonitor()) {
            for (String key : names.split(" ")) {
                channel.write(ByteBuffer.wrap(("sendkey " + key + "\n").getBytes(StandardCharsets.US_ASCII)));
                // Give each key's press and release time to reach the guest before the next.
                Thread.sleep(80);
            }
        }
    }

    static void stopQemu(Process qemu) throws InterruptedException {
        qemu.descendants().forEach(ProcessHandle::destroyForcibly);
        qemu.destroy();
        if (!qemu.waitFor(10, TimeUnit.SECONDS)) {
            qemu.destroyForcibly();
            qemu.waitFor(10, TimeUnit.SECONDS);
        }
    }

    static void pump(InputStream in) {
        byte[] buffer = new byte[4096];
        try {
            for (int n; (n = in.read(buffer)) > 0; ) {
                output.append(new String(buffer, 0, n, StandardCharsets.ISO_8859_1));
            }
        } catch (java.io.IOException e) {
            // QEMU exited.
        }
    }

    static String clean(String s) {
        return s.replaceAll("\\x1b\\[[0-9;=?]*[A-Za-z]", "").replace("\r", "");
    }
}
