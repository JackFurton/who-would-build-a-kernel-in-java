package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.user.SystemCalls;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

/** Ring-3 syscall tests for virtual /dev and /proc files and getrandom(2). */
final class VirtualFilesTest {

    private static final int STRINGS = 256;
    private static final int BUF1 = 512;
    private static final int BUF2 = 640;
    private static final int STAT = 768;
    private static final int DENTS = 1024;

    private static long putString(Program p, int[] cursor, String s) {
        int off = cursor[0];
        for (int i = 0; i < s.length(); i++) {
            Magic.pokeByte(p.kernelView(off + i), (byte) s.charAt(i));
        }
        Magic.pokeByte(p.kernelView(off + s.length()), (byte) 0);
        cursor[0] += s.length() + 1;
        return p.data + off;
    }

    private static long peekLong(byte[] page, int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = v << 8 | page[offset + i] & 0xFF;
        }
        return v;
    }

    private static int peekInt(byte[] page, int offset) {
        return page[offset] & 0xFF | (page[offset + 1] & 0xFF) << 8
                | (page[offset + 2] & 0xFF) << 16 | page[offset + 3] << 24;
    }

    private static String peekAscii(byte[] page, int offset, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) (page[offset + i] & 0xFF));
        }
        return sb.toString();
    }

    static void testDevNullZeroUrandomAndGetrandom() throws InterruptedException {
        Program p = new Program();
        Code c = new Code();
        int[] str = {STRINGS};
        int r = 0;

        long devNull = putString(p, str, "/dev/null");
        long devZero = putString(p, str, "/dev/zero");
        long devUrandom = putString(p, str, "/dev/urandom");
        long devDir = putString(p, str, "/dev");
        long relNull = putString(p, str, "null");

        // Pre-fill BUF1 with non-zero bytes so /dev/zero proves it actually zeroes them.
        for (int i = 0; i < 32; i++) {
            Magic.pokeByte(p.kernelView(BUF1 + i), (byte) 0xAA);
        }

        int openNull = r++;
        c.call(SystemCalls.OPEN, devNull, SystemCalls.O_WRONLY | SystemCalls.O_CREAT | SystemCalls.O_TRUNC, 0, p.data + 8L * openNull);
        int writeNull = r++;
        c.call(SystemCalls.WRITE, 3, devNull, 9, p.data + 8L * writeNull);
        int readNull = r++;
        c.call(SystemCalls.READ, 3, p.data + BUF1, 16, p.data + 8L * readNull);
        int exclNull = r++;
        c.call(SystemCalls.OPEN, devNull, SystemCalls.O_WRONLY | SystemCalls.O_CREAT | SystemCalls.O_EXCL, 0, p.data + 8L * exclNull);
        int statNull = r++;
        c.call(SystemCalls.STAT, devNull, p.data + STAT, 0, p.data + 8L * statNull);

        int openZero = r++;
        c.call(SystemCalls.OPEN, devZero, SystemCalls.O_RDONLY, 0, p.data + 8L * openZero);
        int readZero = r++;
        c.call(SystemCalls.READ, 4, p.data + BUF1, 32, p.data + 8L * readZero);

        int openRand = r++;
        c.call(SystemCalls.OPEN, devUrandom, SystemCalls.O_RDONLY, 0, p.data + 8L * openRand);
        int readRand = r++;
        c.call(SystemCalls.READ, 5, p.data + BUF2, 32, p.data + 8L * readRand);

        int getRand1 = r++;
        c.call(SystemCalls.GETRANDOM, p.data + BUF2 + 32, 32, 0, p.data + 8L * getRand1);
        int getRandBad = r++;
        c.call(SystemCalls.GETRANDOM, p.data + BUF2 + 32, 8, 0xFF, p.data + 8L * getRandBad);

        // Open /dev directory, list entries, and openat(dirfd, "null", O_RDWR).
        int openDev = r++;
        c.call(SystemCalls.OPEN, devDir, SystemCalls.O_RDONLY | SystemCalls.O_DIRECTORY, 0, p.data + 8L * openDev);
        int dentsDev = r++;
        c.call(SystemCalls.GETDENTS64, 6, p.data + DENTS, 512, p.data + 8L * dentsDev);
        int openAtNull = r++;
        c.call(SystemCalls.OPENAT, 6, relNull, SystemCalls.O_RDWR, p.data + 8L * openAtNull);
        int accessNull = r++;
        c.call(SystemCalls.ACCESS, devNull, 2, 0, p.data + 8L * accessNull);

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");
        assertEquals(3L, peekLong(page, 8 * openNull), "open /dev/null with O_CREAT|O_TRUNC");
        assertEquals(9L, peekLong(page, 8 * writeNull), "write /dev/null");
        assertEquals(0L, peekLong(page, 8 * readNull), "read /dev/null -> EOF");
        assertEquals(-SystemCalls.EEXIST, peekLong(page, 8 * exclNull), "O_CREAT|O_EXCL on /dev/null -> EEXIST");
        assertEquals(0L, peekLong(page, 8 * statNull), "stat /dev/null");
        assertEquals(0020000, peekInt(page, STAT + 24) & 0170000, "S_IFCHR");
        assertEquals(4L, peekLong(page, 8 * openZero), "open /dev/zero");
        assertEquals(32L, peekLong(page, 8 * readZero), "read /dev/zero");
        for (int i = 0; i < 32; i++) {
            assertEquals(0, page[BUF1 + i] & 0xFF, "/dev/zero byte " + i);
        }
        assertEquals(5L, peekLong(page, 8 * openRand), "open /dev/urandom");
        assertEquals(32L, peekLong(page, 8 * readRand), "read /dev/urandom");
        assertEquals(32L, peekLong(page, 8 * getRand1), "getrandom(32)");
        assertEquals(-SystemCalls.EINVAL, peekLong(page, 8 * getRandBad), "getrandom bad flags -> EINVAL");
        boolean anyNonZero = false;
        boolean anyDiff = false;
        for (int i = 0; i < 32; i++) {
            if (page[BUF2 + i] != 0 || page[BUF2 + 32 + i] != 0) {
                anyNonZero = true;
            }
            if (page[BUF2 + i] != page[BUF2 + 32 + i]) {
                anyDiff = true;
            }
        }
        assertTrue(anyNonZero, "random bytes not all zero");
        assertTrue(anyDiff, "urandom and getrandom outputs differ");
        assertEquals(6L, peekLong(page, 8 * openDev), "open /dev");
        assertTrue(peekLong(page, 8 * dentsDev) > 0, "getdents64 /dev");
        assertEquals(7L, peekLong(page, 8 * openAtNull), "openat(/dev, null)");
        assertEquals(0L, peekLong(page, 8 * accessNull), "access(/dev/null, W_OK)");
    }

    static void testProcUptimeAndMeminfo() throws InterruptedException {
        Program p = new Program();
        Code c = new Code();
        int[] str = {STRINGS};
        int r = 0;

        long procDir = putString(p, str, "/proc");
        long procUptime = putString(p, str, "/proc/uptime");
        long procMeminfo = putString(p, str, "/proc/meminfo");

        int openUp = r++;
        c.call(SystemCalls.OPEN, procUptime, SystemCalls.O_RDONLY, 0, p.data + 8L * openUp);
        int readUp = r++;
        c.call(SystemCalls.READ, 3, p.data + BUF1, 128, p.data + 8L * readUp);
        int writeUp = r++;
        c.call(SystemCalls.OPEN, procUptime, SystemCalls.O_WRONLY, 0, p.data + 8L * writeUp);

        int openMem = r++;
        c.call(SystemCalls.OPEN, procMeminfo, SystemCalls.O_RDONLY, 0, p.data + 8L * openMem);
        int readMem = r++;
        c.call(SystemCalls.READ, 4, p.data + BUF2, 256, p.data + 8L * readMem);
        int accessMemW = r++;
        c.call(SystemCalls.ACCESS, procMeminfo, 2, 0, p.data + 8L * accessMemW);

        int chdirProc = r++;
        c.call(SystemCalls.CHDIR, procDir, 0, 0, p.data + 8L * chdirProc);
        int openProc = r++;
        c.call(SystemCalls.OPEN, procDir, SystemCalls.O_RDONLY, 0, p.data + 8L * openProc);
        int dentsProc = r++;
        c.call(SystemCalls.GETDENTS64, 5, p.data + DENTS, 512, p.data + 8L * dentsProc);

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");
        assertEquals(3L, peekLong(page, 8 * openUp), "open /proc/uptime");
        int upLen = (int) peekLong(page, 8 * readUp);
        assertTrue(upLen > 4, "uptime non-empty");
        String uptime = peekAscii(page, BUF1, upLen);
        assertTrue(uptime.contains(".") && uptime.contains(" "), "uptime format: " + uptime);
        assertEquals(-SystemCalls.EROFS, peekLong(page, 8 * writeUp), "open /proc/uptime O_WRONLY -> EROFS");

        assertEquals(4L, peekLong(page, 8 * openMem), "open /proc/meminfo");
        int memLen = (int) peekLong(page, 8 * readMem);
        assertTrue(memLen > 20, "meminfo non-empty");
        String meminfo = peekAscii(page, BUF2, memLen);
        assertTrue(meminfo.contains("MemTotal:") && meminfo.contains("MemFree:"), "meminfo keys: " + meminfo);
        assertEquals(-SystemCalls.EROFS, peekLong(page, 8 * accessMemW), "access /proc/meminfo W_OK -> EROFS");
        assertEquals(0L, peekLong(page, 8 * chdirProc), "chdir /proc");
        assertEquals(5L, peekLong(page, 8 * openProc), "open /proc");
        assertTrue(peekLong(page, 8 * dentsProc) > 0, "getdents64 /proc");
    }

    static void testProcCpuinfoAndVersion() throws InterruptedException {
        Program p = new Program();
        Code c = new Code();
        int[] str = {STRINGS};
        int r = 0;

        long procDir = putString(p, str, "/proc");
        long procCpuinfo = putString(p, str, "/proc/cpuinfo");
        long procVersion = putString(p, str, "/proc/version");

        int openCpu = r++;
        c.call(SystemCalls.OPEN, procCpuinfo, SystemCalls.O_RDONLY, 0, p.data + 8L * openCpu);
        int readCpu = r++;
        c.call(SystemCalls.READ, 3, p.data + BUF1, 128, p.data + 8L * readCpu);
        int writeCpu = r++;
        c.call(SystemCalls.OPEN, procCpuinfo, SystemCalls.O_WRONLY, 0, p.data + 8L * writeCpu);

        int openVer = r++;
        c.call(SystemCalls.OPEN, procVersion, SystemCalls.O_RDONLY, 0, p.data + 8L * openVer);
        int readVer = r++;
        c.call(SystemCalls.READ, 4, p.data + BUF2, 128, p.data + 8L * readVer);

        int openProc = r++;
        c.call(SystemCalls.OPEN, procDir, SystemCalls.O_RDONLY, 0, p.data + 8L * openProc);
        int dentsProc = r++;
        c.call(SystemCalls.GETDENTS64, 5, p.data + DENTS, 512, p.data + 8L * dentsProc);

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");

        assertEquals(3L, peekLong(page, 8 * openCpu), "open /proc/cpuinfo");
        int cpuLen = (int) peekLong(page, 8 * readCpu);
        assertTrue(cpuLen > 0, "cpuinfo non-empty");
        String cpuinfo = peekAscii(page, BUF1, cpuLen);
        assertTrue(cpuinfo.startsWith("processor\t: 0\n"), "cpuinfo starts with processor 0: " + cpuinfo);
        assertTrue(cpuinfo.contains("apicid"), "cpuinfo has apicid: " + cpuinfo);
        assertEquals(-SystemCalls.EROFS, peekLong(page, 8 * writeCpu), "open /proc/cpuinfo O_WRONLY -> EROFS");

        assertEquals(4L, peekLong(page, 8 * openVer), "open /proc/version");
        int verLen = (int) peekLong(page, 8 * readVer);
        String version = peekAscii(page, BUF2, verLen);
        assertEquals("Duke version 0.8 (dukec)\n", version, "/proc/version");

        assertEquals(5L, peekLong(page, 8 * openProc), "open /proc");
        int dentsLen = (int) peekLong(page, 8 * dentsProc);
        assertTrue(dentsLen > 0, "getdents64 /proc");
        String names = peekAscii(page, DENTS, dentsLen);
        assertTrue(names.contains("cpuinfo") && names.contains("version"), "/proc lists cpuinfo and version");
    }
}
