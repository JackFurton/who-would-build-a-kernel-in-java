package duke.kernel.user;

import duke.kernel.acpi.Madt;
import duke.kernel.mm.PhysicalMemory;
import duke.kernel.net.Dns;
import duke.kernel.time.HpetClock;
import duke.kernel.time.Timer;
import duke.rt.Magic;

/**
 * Virtual filesystem overlay for {@code /dev}, {@code /proc}, and {@code /etc/resolv.conf}, used
 * when no real file exists at a path on the FAT disk. Also owns the kernel's xorshift64* random
 * pool shared by {@code /dev/urandom}, {@code /dev/random}, and {@code getrandom(2)}.
 */
public final class VirtualFiles {

    private static final int DT_CHR = 2;
    private static final int DT_DIR = 4;
    private static final int DT_REG = 8;
    private static final int DIRENT_HEADER = 19;
    private static final int CHUNK = 4096;

    // Synthetic inodes well above FAT's 32-bit cluster-based inodes.
    private static final long INO_DEV = 0x7FFF_0001L;
    private static final long INO_DEV_NULL = 0x7FFF_0002L;
    private static final long INO_DEV_ZERO = 0x7FFF_0003L;
    private static final long INO_DEV_URANDOM = 0x7FFF_0004L;
    private static final long INO_DEV_RANDOM = 0x7FFF_0005L;
    private static final long INO_DEV_TTY = 0x7FFF_0006L;
    private static final long INO_PROC = 0x7FFF_0010L;
    private static final long INO_PROC_UPTIME = 0x7FFF_0011L;
    private static final long INO_PROC_MEMINFO = 0x7FFF_0012L;
    private static final long INO_PROC_CPUINFO = 0x7FFF_0013L;
    private static final long INO_PROC_VERSION = 0x7FFF_0014L;
    private static final long INO_ETC_RESOLV = 0x7FFF_0020L;

    private static final Object RNG_LOCK = new Object();
    private static long rngState;

    private record DirEntry(String name, long inode, int type) {}

    private static final DirEntry[] DEV_ENTRIES = {
            new DirEntry(".", INO_DEV, DT_DIR),
            new DirEntry("..", 1, DT_DIR),
            new DirEntry("null", INO_DEV_NULL, DT_CHR),
            new DirEntry("zero", INO_DEV_ZERO, DT_CHR),
            new DirEntry("random", INO_DEV_RANDOM, DT_CHR),
            new DirEntry("urandom", INO_DEV_URANDOM, DT_CHR),
            new DirEntry("tty", INO_DEV_TTY, DT_CHR)
    };

    private static final DirEntry[] PROC_ENTRIES = {
            new DirEntry(".", INO_PROC, DT_DIR),
            new DirEntry("..", 1, DT_DIR),
            new DirEntry("uptime", INO_PROC_UPTIME, DT_REG),
            new DirEntry("meminfo", INO_PROC_MEMINFO, DT_REG),
            new DirEntry("cpuinfo", INO_PROC_CPUINFO, DT_REG),
            new DirEntry("version", INO_PROC_VERSION, DT_REG)
    };

    private static final String[] DEV_NAMES = {"null", "zero", "random", "urandom", "tty"};
    private static final String[] PROC_NAMES = {"uptime", "meminfo", "cpuinfo", "version"};

    private VirtualFiles() {
    }

    /** True if {@code path} (without trailing slash) names a virtual directory. */
    public static boolean isDirectory(String path) {
        return "/dev".equals(path) || "/proc".equals(path);
    }

    /** Directory entry names for shell {@code ls}, or null if {@code path} isn't a virtual dir. */
    public static String[] list(String path) {
        String clean = stripSlash(path);
        if ("/dev".equals(clean)) {
            return DEV_NAMES;
        }
        if ("/proc".equals(clean)) {
            return PROC_NAMES;
        }
        return null;
    }

    /** Reads a virtual regular file (or {@code /dev/null}) for shell {@code cat}, or null if absent. */
    public static byte[] read(String path) {
        if ("/dev/null".equals(path)) {
            return new byte[0];
        }
        return snapshot(path);
    }

    /**
     * Opens a virtual file or directory, returning the {@link OpenFile} or null with a negated
     * errno in {@code error[0]} (where {@code -ENOENT} means no virtual entry exists at {@code path}).
     */
    static OpenFile open(String path, long flags, boolean writing, int[] error) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        String clean = stripSlash(path);
        if (isDirectory(clean)) {
            if ((flags & (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) == (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) {
                error[0] = -SystemCalls.EEXIST;
                return null;
            }
            if (writing || (flags & SystemCalls.O_CREAT) != 0 && !trailingSlash) {
                error[0] = -SystemCalls.EISDIR;
                return null;
            }
            return "/dev".equals(clean)
                    ? new VirtualDirectory("/dev", DEV_ENTRIES, INO_DEV)
                    : new VirtualDirectory("/proc", PROC_ENTRIES, INO_PROC);
        }

        // Character devices in /dev.
        OpenFile device = switch (clean) {
            case "/dev/null" -> new NullDevice(INO_DEV_NULL);
            case "/dev/zero" -> new ZeroDevice(INO_DEV_ZERO);
            case "/dev/urandom" -> new RandomDevice(INO_DEV_URANDOM);
            case "/dev/random" -> new RandomDevice(INO_DEV_RANDOM);
            case "/dev/tty" -> OpenFile.CONSOLE;
            default -> null;
        };
        if (device != null) {
            if (trailingSlash || (flags & SystemCalls.O_DIRECTORY) != 0) {
                error[0] = -SystemCalls.ENOTDIR;
                return null;
            }
            if ((flags & (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) == (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) {
                error[0] = -SystemCalls.EEXIST;
                return null;
            }
            return device;
        }

        // Read-only virtual regular files (/proc/*, /etc/resolv.conf).
        byte[] content = snapshot(clean);
        if (content != null) {
            if (trailingSlash || (flags & SystemCalls.O_DIRECTORY) != 0) {
                error[0] = -SystemCalls.ENOTDIR;
                return null;
            }
            if ((flags & (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) == (SystemCalls.O_CREAT | SystemCalls.O_EXCL)) {
                error[0] = -SystemCalls.EEXIST;
                return null;
            }
            if (writing) {
                error[0] = -SystemCalls.EROFS;
                return null;
            }
            return OpenFile.file(content, inodeOf(clean));
        }

        error[0] = -SystemCalls.ENOENT;
        return null;
    }

    /** Populates {@code stat} for a virtual entry, or returns a negated errno ({@code -ENOENT} if absent). */
    static long stat(String path, long buffer) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        String clean = stripSlash(path);
        if ("/dev".equals(clean)) {
            return SystemCalls.putStat(buffer, OpenFile.MODE_DIRECTORY, 0, INO_DEV);
        }
        if ("/proc".equals(clean)) {
            return SystemCalls.putStat(buffer, OpenFile.MODE_DIRECTORY, 0, INO_PROC);
        }
        long devIno = deviceInode(clean);
        if (devIno != 0) {
            return trailingSlash ? -SystemCalls.ENOTDIR
                    : SystemCalls.putStat(buffer, OpenFile.MODE_CHARACTER, 0, devIno);
        }
        byte[] content = snapshot(clean);
        if (content != null) {
            return trailingSlash ? -SystemCalls.ENOTDIR
                    : SystemCalls.putStat(buffer, OpenFile.MODE_REGULAR, content.length, inodeOf(clean));
        }
        return -SystemCalls.ENOENT;
    }

    /** Checks access permissions for a virtual entry, or returns {@code -ENOENT} if absent. */
    static long access(String path, long mode) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        String clean = stripSlash(path);
        if (isDirectory(clean)) {
            return (mode & 2) != 0 ? -SystemCalls.EROFS : 0;
        }
        if (deviceInode(clean) != 0) {
            if (trailingSlash) {
                return -SystemCalls.ENOTDIR;
            }
            return (mode & 1) != 0 ? -SystemCalls.EACCES : 0;
        }
        if (snapshot(clean) != null) {
            if (trailingSlash) {
                return -SystemCalls.ENOTDIR;
            }
            return (mode & 2) != 0 ? -SystemCalls.EROFS : 0;
        }
        return -SystemCalls.ENOENT;
    }

    /** True if {@code path} (ignoring trailing slash) is a known virtual entry. */
    static boolean exists(String path) {
        String clean = stripSlash(path);
        return isDirectory(clean) || deviceInode(clean) != 0 || snapshot(clean) != null;
    }

    /** Fills {@code out[offset..offset+length)} with pseudorandom bytes from the kernel pool. */
    static void fillRandom(byte[] out, int offset, int length) {
        synchronized (RNG_LOCK) {
            if (rngState == 0) {
                rngState = Magic.readTimestamp() ^ (HpetClock.nanos() * 0x9E3779B97F4A7C15L);
                if (rngState == 0) {
                    rngState = 0x2545F4914F6CDD1DL;
                }
            }
            // Mix fresh timestamp entropy on each call.
            rngState ^= Magic.readTimestamp();
            if (rngState == 0) {
                rngState = 0x9E3779B97F4A7C15L;
            }
            int at = offset;
            int end = offset + length;
            while (at < end) {
                long v = nextRandomLocked();
                for (int i = 0; i < 8 && at < end; i++) {
                    out[at++] = (byte) (v >>> (i * 8));
                }
            }
        }
    }

    static void mixEntropy(byte[] data, int offset, int length) {
        synchronized (RNG_LOCK) {
            long s = rngState ^ Magic.readTimestamp();
            for (int i = offset; i < offset + length; i++) {
                s = (s * 0x9E3779B97F4A7C15L) ^ (data[i] & 0xFFL);
                s ^= s >>> 27;
            }
            rngState = s != 0 ? s : 0x2545F4914F6CDD1DL;
        }
    }

    private static long nextRandomLocked() {
        long x = rngState;
        x ^= x >>> 12;
        x ^= x << 25;
        x ^= x >>> 27;
        rngState = x;
        return x * 0x2545F4914F6CDD1DL;
    }

    private static byte[] snapshot(String path) {
        return switch (path) {
            case "/proc/uptime" -> uptimeBytes();
            case "/proc/meminfo" -> meminfoBytes();
            case "/proc/cpuinfo" -> cpuinfoBytes();
            case "/proc/version" -> versionBytes();
            case "/etc/resolv.conf" -> Dns.resolvConf();
            default -> null;
        };
    }

    private static long deviceInode(String path) {
        return switch (path) {
            case "/dev/null" -> INO_DEV_NULL;
            case "/dev/zero" -> INO_DEV_ZERO;
            case "/dev/urandom" -> INO_DEV_URANDOM;
            case "/dev/random" -> INO_DEV_RANDOM;
            case "/dev/tty" -> INO_DEV_TTY;
            default -> 0;
        };
    }

    private static long inodeOf(String path) {
        return switch (path) {
            case "/proc/uptime" -> INO_PROC_UPTIME;
            case "/proc/meminfo" -> INO_PROC_MEMINFO;
            case "/proc/cpuinfo" -> INO_PROC_CPUINFO;
            case "/proc/version" -> INO_PROC_VERSION;
            case "/etc/resolv.conf" -> INO_ETC_RESOLV;
            default -> 0;
        };
    }

    private static byte[] uptimeBytes() {
        long millis = Timer.uptimeMillis();
        long secs = millis / 1000;
        long centis = (millis % 1000) / 10;
        String frac = (centis < 10 ? "0" : "") + centis;
        String up = secs + "." + frac;
        return ascii(up + " " + up + "\n");
    }

    private static byte[] meminfoBytes() {
        long totalKb = PhysicalMemory.totalFrames() * (PhysicalMemory.PAGE_SIZE / 1024);
        long freeKb = PhysicalMemory.freeFrames() * (PhysicalMemory.PAGE_SIZE / 1024);
        if (totalKb < freeKb) {
            totalKb = freeKb;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("MemTotal:       ").append(totalKb).append(" kB\n");
        sb.append("MemFree:        ").append(freeKb).append(" kB\n");
        sb.append("MemAvailable:   ").append(freeKb).append(" kB\n");
        sb.append("Buffers:        0 kB\n");
        sb.append("Cached:         0 kB\n");
        return ascii(sb.toString());
    }

    // One block per enabled CPU, numbered as Linux does, with the APIC id from the MADT.
    private static byte[] cpuinfoBytes() {
        String vendor = cpuVendor();
        StringBuilder sb = new StringBuilder();
        int processor = 0;
        for (Madt.LocalApic cpu : Madt.cpus()) {
            if (!cpu.enabled) {
                continue;
            }
            sb.append("processor\t: ").append(processor++).append('\n');
            sb.append("vendor_id\t: ").append(vendor).append('\n');
            sb.append("apicid\t\t: ").append(cpu.apicId).append('\n');
            sb.append('\n');
        }
        return ascii(sb.toString());
    }

    // CPUID leaf 0: the vendor string is in EBX, EDX, ECX, in that order.
    private static String cpuVendor() {
        int[] regs = new int[4];
        Magic.cpuid(0, 0, Magic.addressOf(regs) + 16);
        StringBuilder sb = new StringBuilder(12);
        for (int reg : new int[] {regs[1], regs[3], regs[2]}) {
            for (int shift = 0; shift < 32; shift += 8) {
                sb.append((char) (reg >>> shift & 0xFF));
            }
        }
        return sb.toString();
    }

    // The same identity uname(2) reports: sysname Duke, release 0.8.
    private static byte[] versionBytes() {
        return ascii("Duke version 0.8 (dukec)\n");
    }

    private static byte[] ascii(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) s.charAt(i);
        }
        return out;
    }

    private static String stripSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    // ── Virtual device & directory OpenFile implementations ───────────────────

    private abstract static class CharDevice extends OpenFile {
        private final long inode;

        CharDevice(long inode) {
            this.inode = inode;
        }

        @Override
        long seek(long offset, int whence) {
            return 0;
        }

        @Override
        int mode() {
            return MODE_CHARACTER;
        }

        @Override
        long inode() {
            return inode;
        }
    }

    private static final class NullDevice extends CharDevice {
        NullDevice(long inode) {
            super(inode);
        }

        @Override
        long read(long buffer, long count) {
            return 0;
        }

        @Override
        long write(long buffer, long count) {
            return count;
        }
    }

    private static final class ZeroDevice extends CharDevice {
        ZeroDevice(long inode) {
            super(inode);
        }

        @Override
        long read(long buffer, long count) {
            byte[] zeros = new byte[(int) Math.min(count, CHUNK)];
            long done = 0;
            while (done < count) {
                int n = (int) Math.min(zeros.length, count - done);
                if (!SystemCalls.putBytes(buffer + done, zeros, 0, n)) {
                    return done > 0 ? done : -SystemCalls.EFAULT;
                }
                done += n;
            }
            return done;
        }

        @Override
        long write(long buffer, long count) {
            return count;
        }
    }

    private static final class RandomDevice extends CharDevice {
        RandomDevice(long inode) {
            super(inode);
        }

        @Override
        long read(long buffer, long count) {
            byte[] chunk = new byte[(int) Math.min(count, CHUNK)];
            long done = 0;
            while (done < count) {
                int n = (int) Math.min(chunk.length, count - done);
                fillRandom(chunk, 0, n);
                if (!SystemCalls.putBytes(buffer + done, chunk, 0, n)) {
                    return done > 0 ? done : -SystemCalls.EFAULT;
                }
                done += n;
            }
            return done;
        }

        @Override
        long write(long buffer, long count) {
            int sample = (int) Math.min(count, 256);
            if (sample > 0) {
                byte[] bytes = SystemCalls.getBytes(buffer, sample);
                if (bytes == null) {
                    return -SystemCalls.EFAULT;
                }
                mixEntropy(bytes, 0, sample);
            }
            return count;
        }
    }

    private static final class VirtualDirectory extends OpenFile {
        private final String path;
        private final DirEntry[] entries;
        private final long inode;
        private long position;

        VirtualDirectory(String path, DirEntry[] entries, long inode) {
            this.path = path;
            this.entries = entries;
            this.inode = inode;
        }

        @Override
        String directoryPath() {
            return path;
        }

        @Override
        long read(long buffer, long count) {
            return -SystemCalls.EISDIR;
        }

        @Override
        long write(long buffer, long count) {
            return -SystemCalls.EBADF;
        }

        @Override
        synchronized long seek(long offset, int whence) {
            if (whence != SEEK_SET || offset < 0) {
                return -SystemCalls.EINVAL;
            }
            position = offset;
            return offset;
        }

        @Override
        int mode() {
            return MODE_DIRECTORY;
        }

        @Override
        long inode() {
            return inode;
        }

        @Override
        synchronized long getdents(long buffer, long count) {
            byte[] out = new byte[(int) Math.min(count, 1 << 16)];
            int n = 0;
            for (; position < entries.length; position++) {
                DirEntry e = entries[(int) position];
                byte[] name = ascii(e.name);
                int length = (DIRENT_HEADER + name.length + 1 + 7) & ~7;
                if (n + length > out.length) {
                    if (n == 0) {
                        return -SystemCalls.EINVAL;
                    }
                    break;
                }
                for (int i = 0; i < 8; i++) {
                    out[n + i] = (byte) (e.inode >>> (8 * i));
                    out[n + 8 + i] = (byte) ((position + 1) >>> (8 * i));
                }
                out[n + 16] = (byte) length;
                out[n + 17] = (byte) (length >> 8);
                out[n + 18] = (byte) e.type;
                System.arraycopy(name, 0, out, n + DIRENT_HEADER, name.length);
                n += length;
            }
            return SystemCalls.putBytes(buffer, out, 0, n) ? n : -SystemCalls.EFAULT;
        }
    }
}
