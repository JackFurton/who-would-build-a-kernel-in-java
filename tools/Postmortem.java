import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a test boot was when it hung or died: each CPU's RIP as the Java method it's in, from
 * kernel.map. A boot that's still running is sampled a few times through the QEMU monitor, so a
 * slow kernel (the methods change) can be told from a stuck one (they don't), and a stuck CPU's
 * callers are read off its frame pointers, since the method alone is often a lock. One that already
 * exited can't be asked; under -no-reboot QEMU logs a triple fault without the registers, and
 * -d int would have them but logs every timer interrupt too, so it says only what QEMU said.
 *
 * <p>{@code java tools/Postmortem.java MONITOR_SOCKET|tcp:HOST:PORT KERNEL_MAP QEMU_LOG}, or from a harness:
 * {@link #in}, {@link #qemuArguments}, {@link #openMonitor}, and {@link #report} before stopping QEMU.
 */
final class Postmortem {

    static final int SAMPLES = 3;
    static final Pattern CPU = Pattern.compile("CPU#(\\d+)");
    static final Pattern RIP = Pattern.compile("RIP=([0-9a-f]{16})");
    static final Pattern RBP = Pattern.compile("RBP=([0-9a-f]{16})");
    static final Pattern WORDS = Pattern.compile(":\\s+0x([0-9a-f]{16})\\s+0x([0-9a-f]{16})");
    static final int CALLERS = 12;

    final Path monitor;
    final InetSocketAddress tcpMonitor;
    final Path map;
    final Path qemuLog;

    Postmortem(Path monitor, Path map, Path qemuLog) {
        this(monitor, null, map, qemuLog);
    }

    private Postmortem(Path monitor, InetSocketAddress tcpMonitor, Path map, Path qemuLog) {
        this.monitor = monitor;
        this.tcpMonitor = tcpMonitor;
        this.map = map;
        this.qemuLog = qemuLog;
    }

    /**
     * Parses a monitor spec from the command line: either {@code tcp:host:port} or a Unix domain
     * socket path.
     */
    static Postmortem of(String monitorSpec, Path map, Path qemuLog) {
        InetSocketAddress tcp = parseTcpMonitor(monitorSpec);
        return tcp != null
                ? new Postmortem(null, tcp, map, qemuLog)
                : new Postmortem(Path.of(monitorSpec), null, map, qemuLog);
    }

    /**
     * On Unix, the monitor socket goes in a fresh temporary directory (socket paths max out at
     * 108 bytes). On Windows, QEMU binds an ephemeral loopback TCP port instead.
     */
    static Postmortem in(Path dir, Path map) throws IOException {
        if (Harness.WINDOWS) {
            return new Postmortem(null, new InetSocketAddress("127.0.0.1", freePort()), map, dir.resolve("qemu.log"));
        }
        return new Postmortem(Files.createTempDirectory("duke").resolve("monitor.sock"), null, map, dir.resolve("qemu.log"));
    }

    private static int freePort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }

    private static InetSocketAddress parseTcpMonitor(String spec) {
        if (!spec.startsWith("tcp:")) {
            return null;
        }
        String endpoint = spec.substring(4);
        int sep = endpoint.lastIndexOf(':');
        if (sep <= 0 || sep == endpoint.length() - 1) {
            throw new IllegalArgumentException("invalid TCP monitor spec (expected tcp:host:port): " + spec);
        }
        String host = endpoint.substring(0, sep);
        int port = Integer.parseInt(endpoint.substring(sep + 1));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("invalid TCP monitor port: " + spec);
        }
        return new InetSocketAddress(host, port);
    }

    /** Opens a connection to the QEMU monitor over TCP loopback or a Unix domain socket. */
    SocketChannel openMonitor() throws IOException {
        if (tcpMonitor != null) {
            return SocketChannel.open(tcpMonitor);
        }
        SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.connect(UnixDomainSocketAddress.of(monitor));
            return channel;
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    List<String> qemuArguments() {
        String spec = tcpMonitor != null
                ? "tcp:" + tcpMonitor.getHostString() + ":" + tcpMonitor.getPort()
                : "unix:" + monitor;
        return List.of("-monitor", spec + ",server=on,wait=off",
                // QEMU's own account of guest errors and CPU resets, for boots that die rather than hang.
                "-d", "guest_errors,cpu_reset,unimp", "-D", qemuLog.toString());
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--free-port")) {
            System.out.print(freePort());
            return;
        }
        System.out.print(of(args[0], Path.of(args[1]), Path.of(args[2])).report());
    }

    String report() {
        StringBuilder out = new StringBuilder();
        try {
            Symbols symbols = Symbols.load(map);
            if ((tcpMonitor != null || Files.exists(monitor)) && sample() != null) {
                out.append("postmortem: where each CPU was, ").append(SAMPLES).append(" samples a second apart:\n");
                Map<Integer, List<String>> places = new TreeMap<>();
                for (int i = 0; i < SAMPLES; i++) {
                    if (i > 0) {
                        Thread.sleep(1000);
                    }
                    String registers = sample();
                    if (registers == null) {
                        break;
                    }
                    rips(registers).forEach((cpu, rip) ->
                            places.computeIfAbsent(cpu, c -> new ArrayList<>()).add(symbols.describe(rip)));
                }
                places.forEach((cpu, where) -> out.append("  CPU ").append(cpu).append(": ")
                        .append(String.join(" | ", where)).append('\n'));
                String last = sample();
                if (last != null) {
                    Map<Integer, Long> rbps = registers(last, RBP);
                    for (Map.Entry<Integer, Long> e : registers(last, RIP).entrySet()) {
                        long rip = e.getValue();
                        if (Long.compareUnsigned(rip, symbols.textStart()) < 0 || Long.compareUnsigned(rip, symbols.textEnd()) >= 0) {
                            // Outside the kernel, so no symbols to go by: the registers are all there is.
                            out.append("  CPU ").append(e.getKey()).append(" registers:\n")
                                    .append(cpuRegisters(last, e.getKey()).indent(4));
                        }
                        List<Long> callers = callers(e.getKey(), rbps.getOrDefault(e.getKey(), 0L), symbols);
                        if (!callers.isEmpty()) {
                            out.append("  CPU ").append(e.getKey()).append(" called from:\n");
                            for (long at : callers) {
                                out.append("    ").append(symbols.describe(at)).append('\n');
                            }
                        }
                    }
                }
            } else if (Files.exists(qemuLog) && Files.readString(qemuLog).contains("Triple fault")) {
                out.append("postmortem: QEMU exited on a triple fault (rerun with -d int to see the exceptions before it)\n");
            } else {
                out.append("postmortem: QEMU exited\n");
            }
        } catch (Exception e) {
            out.append("postmortem: failed: ").append(e).append('\n');
        }
        if (Files.exists(qemuLog)) {
            out.append("postmortem: QEMU's log is ").append(qemuLog).append('\n');
        }
        return out.toString();
    }

    /** {@code info registers -a}, or null once QEMU has gone. Up to the prompt: under KVM each vCPU answers in its own time. */
    String sample() {
        try (SocketChannel channel = openMonitor()) {
            command(channel, "");
            return command(channel, "info registers -a");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The return addresses up {@code cpu}'s chain of saved frame pointers, read through the monitor,
     * while they're in kernel code: the compiler keeps RBP as a frame pointer, as Backtrace relies on.
     */
    List<Long> callers(int cpu, long rbp, Symbols symbols) {
        List<Long> callers = new ArrayList<>();
        try (SocketChannel channel = openMonitor()) {
            command(channel, "");
            command(channel, "cpu " + cpu);
            for (int i = 0; i < CALLERS && rbp != 0 && (rbp & 7) == 0; i++) {
                Matcher m = WORDS.matcher(command(channel, "x /2gx 0x" + Long.toHexString(rbp)));
                if (!m.find()) {
                    break;
                }
                long ret = Long.parseUnsignedLong(m.group(2), 16);
                if (Long.compareUnsigned(ret, symbols.textStart()) < 0 || Long.compareUnsigned(ret, symbols.textEnd()) >= 0) {
                    break;
                }
                callers.add(ret);
                rbp = Long.parseUnsignedLong(m.group(1), 16);
            }
        } catch (Exception e) {
            // A partial chain is still worth printing.
        }
        return callers;
    }

    // Sends one monitor command and reads up to the next prompt.
    private static String command(SocketChannel channel, String line) throws Exception {
        if (!line.isEmpty()) {
            channel.write(ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.US_ASCII)));
        }
        StringBuilder answer = new StringBuilder();
        ByteBuffer buffer = ByteBuffer.allocate(1 << 12);
        channel.configureBlocking(false);
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (!answer.toString().endsWith("(qemu) ") && System.nanoTime() < deadline) {
            int n = channel.read(buffer);
            if (n < 0) {
                break;
            }
            answer.append(new String(buffer.array(), 0, n, StandardCharsets.US_ASCII));
            buffer.clear();
            if (n == 0) {
                Thread.sleep(10);
            }
        }
        return answer.toString();
    }

    /** One CPU's block of {@code info registers -a}. */
    static String cpuRegisters(String text, int cpu) {
        int start = text.indexOf("CPU#" + cpu);
        if (start < 0) {
            return "";
        }
        int end = text.indexOf("CPU#", start + 4);
        return text.substring(start, end < 0 ? text.length() : end).strip();
    }

    /** Each CPU's RIP in {@code info registers -a}. */
    static Map<Integer, Long> rips(String text) {
        return registers(text, RIP);
    }

    /** Each CPU's value of one register in {@code info registers -a}. */
    static Map<Integer, Long> registers(String text, Pattern register) {
        Map<Integer, Long> values = new TreeMap<>();
        Matcher h = CPU.matcher(text);
        if (!h.find()) {
            return values;
        }
        while (true) {
            int cpu = Integer.parseInt(h.group(1));
            int start = h.end();
            boolean more = h.find();
            Matcher r = register.matcher(text).region(start, more ? h.start() : text.length());
            if (r.find()) {
                values.put(cpu, Long.parseUnsignedLong(r.group(1), 16));
            }
            if (!more) {
                return values;
            }
        }
    }

    /** kernel.map: an address, a size and a name per line (dukec --map, Main.mapLines). */
    record Symbols(long[] starts, long[] ends, String[] names, long textStart, long textEnd) {

        static Symbols load(Path map) throws IOException {
            List<String[]> rows = new ArrayList<>();
            long textStart = 0;
            long textEnd = 0;
            for (String line : Files.readAllLines(map)) {
                String[] f = line.trim().split("\\s+", 3);
                if (f.length < 3) {
                    continue;
                }
                long start = Long.parseUnsignedLong(f[0], 16);
                switch (f[2]) {
                    case "image.text.start" -> textStart = start;
                    case "image.text.end" -> textEnd = start;
                    default -> {
                        if (Long.parseLong(f[1]) > 0) {
                            rows.add(f);
                        }
                    }
                }
            }
            rows.sort((a, b) -> Long.compareUnsigned(Long.parseUnsignedLong(a[0], 16), Long.parseUnsignedLong(b[0], 16)));
            long[] starts = new long[rows.size()];
            long[] ends = new long[rows.size()];
            String[] names = new String[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                starts[i] = Long.parseUnsignedLong(rows.get(i)[0], 16);
                ends[i] = starts[i] + Long.parseLong(rows.get(i)[1]);
                names[i] = rows.get(i)[2];
            }
            return new Symbols(starts, ends, names, textStart, textEnd);
        }

        String describe(long rip) {
            String hex = String.format("%016x", rip);
            int lo = 0;
            int hi = starts.length - 1;
            int found = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (Long.compareUnsigned(starts[mid], rip) <= 0) {
                    found = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (found >= 0 && Long.compareUnsigned(rip, ends[found]) < 0) {
                return names[found] + "+0x" + Long.toHexString(rip - starts[found]);
            }
            boolean inText = Long.compareUnsigned(rip, textStart) >= 0 && Long.compareUnsigned(rip, textEnd) < 0;
            return hex + (inText ? " (kernel code, no symbol)" : " (outside the kernel: user code, Limine or firmware)");
        }
    }
}
