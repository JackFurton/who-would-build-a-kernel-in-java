package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.fs.Fat;
import duke.kernel.user.SystemCalls;
import duke.kernel.virtio.VirtioBlock;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

final class StatfsTest {

    private static final int STRINGS = 512;
    private static final int BUF1 = 1024;
    private static final int BUF2 = 1280;
    private static final int BUF3 = 1536;
    private static final int BUF4 = 1792;

    private final Program p = new Program();
    private final Code code = new Code();
    private int results;
    private int strings = STRINGS;
    private byte[] page;

    private long string(String s) {
        long at = p.data + strings;
        for (int i = 0; i < s.length(); i++) {
            Magic.pokeByte(p.kernelView(strings + i), (byte) s.charAt(i));
        }
        strings += s.length() + 1;
        return at;
    }

    private int call(int number, long a0, long a1, long a2) {
        code.call(number, a0, a1, a2, p.data + 8L * results);
        return results++;
    }

    private long peek(int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = v << 8 | page[offset + i] & 0xFF;
        }
        return v;
    }

    private long result(int n) {
        return peek(8 * n);
    }

    private void run() throws InterruptedException {
        long[] status = new long[1];
        page = p.startAndCollect(code.park(p.data), null, status);
        assertEquals(0, status[0], "exit");
    }

    private void checkStatfs(int offset, String label) {
        assertEquals(SystemCalls.MSDOS_SUPER_MAGIC, peek(offset), label + " f_type");
        long bsize = peek(offset + 8);
        long blocks = peek(offset + 16);
        long bfree = peek(offset + 24);
        long bavail = peek(offset + 32);
        long files = peek(offset + 40);
        long ffree = peek(offset + 48);
        long fsid = peek(offset + 56);
        long namelen = peek(offset + 64);
        long frsize = peek(offset + 72);
        long flags = peek(offset + 80);

        assertTrue(bsize > 0, label + " f_bsize > 0");
        assertTrue(blocks > 0, label + " f_blocks > 0");
        assertTrue(bfree >= 0 && bfree <= blocks, label + " 0 <= f_bfree <= f_blocks");
        assertEquals(bfree, bavail, label + " f_bavail == f_bfree");
        assertEquals(0, files, label + " f_files");
        assertEquals(0, ffree, label + " f_ffree");
        assertEquals(0, fsid, label + " f_fsid");
        assertEquals(255, namelen, label + " f_namelen");
        assertEquals(bsize, frsize, label + " f_frsize == f_bsize");
        assertEquals(0, flags, label + " f_flags");
    }

    private void checkSame(int expected, int actual, String label) {
        for (int i = 0; i < SystemCalls.STATFS_BYTES; i += 8) {
            assertEquals(peek(expected + i), peek(actual + i), label + " field at +" + i);
        }
    }

    static void testStatfsAndFstatfs() throws InterruptedException {
        StatfsTest t = new StatfsTest();
        long root = t.string("/");
        long hello = t.string("/hello.txt");
        long docs = t.string("/docs");

        int statfsRoot = t.call(SystemCalls.STATFS, root, t.p.data + BUF1, 0);
        int openFile = t.call(SystemCalls.OPEN, hello, 0, 0);
        int fstatfsFile = t.call(SystemCalls.FSTATFS, 3, t.p.data + BUF2, 0);
        int statfsFile = t.call(SystemCalls.STATFS, hello, t.p.data + BUF3, 0);
        int openDir = t.call(SystemCalls.OPEN, docs, 0, 0);
        int fstatfsDir = t.call(SystemCalls.FSTATFS, 4, t.p.data + BUF4, 0);
        t.run();

        assertEquals(0, t.result(statfsRoot), "statfs(/)");
        assertEquals(3, t.result(openFile), "open(/hello.txt)");
        assertEquals(0, t.result(fstatfsFile), "fstatfs(file)");
        assertEquals(0, t.result(statfsFile), "statfs(/hello.txt)");
        assertEquals(4, t.result(openDir), "open(/docs)");
        assertEquals(0, t.result(fstatfsDir), "fstatfs(dir)");

        t.checkStatfs(BUF1, "statfs(/)");
        t.checkStatfs(BUF2, "fstatfs(file)");
        t.checkSame(BUF1, BUF2, "statfs(/) vs fstatfs(file)");
        t.checkSame(BUF1, BUF3, "statfs(/) vs statfs(/hello.txt)");
        t.checkSame(BUF1, BUF4, "statfs(/) vs fstatfs(dir)");
    }

    static void testStatfsErrors() throws InterruptedException {
        StatfsTest t = new StatfsTest();
        long root = t.string("/");
        long hello = t.string("/hello.txt");
        long buf = t.p.data + BUF1;

        int missing = t.call(SystemCalls.STATFS, t.string("/nope"), buf, 0);
        int empty = t.call(SystemCalls.STATFS, t.string(""), buf, 0);
        int throughFile = t.call(SystemCalls.STATFS, t.string("/hello.txt/x"), buf, 0);
        int fileSlash = t.call(SystemCalls.STATFS, t.string("/hello.txt/"), buf, 0);
        int nullPath = t.call(SystemCalls.STATFS, 0, buf, 0);
        int kernelPath = t.call(SystemCalls.STATFS, Magic.addressOf(t), buf, 0);
        int nullBuf = t.call(SystemCalls.STATFS, root, 0, 0);
        int roBuf = t.call(SystemCalls.STATFS, root, t.p.base, 0);
        int badFd = t.call(SystemCalls.FSTATFS, 99, buf, 0);
        int consoleFd = t.call(SystemCalls.FSTATFS, 1, buf, 0);
        int openFile = t.call(SystemCalls.OPEN, hello, 0, 0);
        int fstatfsNullBuf = t.call(SystemCalls.FSTATFS, 3, 0, 0);
        int fstatfsRoBuf = t.call(SystemCalls.FSTATFS, 3, t.p.base, 0);
        t.run();

        assertEquals(-SystemCalls.ENOENT, t.result(missing), "missing path");
        assertEquals(-SystemCalls.ENOENT, t.result(empty), "empty path");
        assertEquals(-SystemCalls.ENOTDIR, t.result(throughFile), "file in middle of path");
        assertEquals(-SystemCalls.ENOTDIR, t.result(fileSlash), "trailing slash on file");
        assertEquals(-SystemCalls.EFAULT, t.result(nullPath), "null path");
        assertEquals(-SystemCalls.EFAULT, t.result(kernelPath), "kernel path");
        assertEquals(-SystemCalls.EFAULT, t.result(nullBuf), "null buffer");
        assertEquals(-SystemCalls.EFAULT, t.result(roBuf), "read-only buffer");
        assertEquals(-SystemCalls.EBADF, t.result(badFd), "bad fd");
        assertEquals(-SystemCalls.EINVAL, t.result(consoleFd), "console fd");
        assertEquals(3, t.result(openFile), "open(/hello.txt)");
        assertEquals(-SystemCalls.EFAULT, t.result(fstatfsNullBuf), "fstatfs null buffer");
        assertEquals(-SystemCalls.EFAULT, t.result(fstatfsRoBuf), "fstatfs read-only buffer");
    }

    static void testFatStatsFat16AndFat32() {
        boolean sawFat16 = false;
        boolean sawFat32 = false;
        for (VirtioBlock disk : VirtioBlock.devices()) {
            Fat fat = Fat.mount(disk);
            if (fat == null) {
                continue;
            }
            Fat.Stats first = fat.stats();
            Fat.Stats second = fat.stats();
            assertTrue(first.clusterSize() > 0, "clusterSize > 0");
            assertTrue(first.blocks() > 0, "blocks > 0");
            assertTrue(first.free() >= 0 && first.free() <= first.blocks(), "0 <= free <= blocks");
            assertEquals(first.clusterSize(), second.clusterSize(), "cached clusterSize");
            assertEquals(first.blocks(), second.blocks(), "cached blocks");
            assertEquals(first.free(), second.free(), "cached free");
            if (fat.fat32()) {
                sawFat32 = true;
            } else {
                sawFat16 = true;
            }
        }
        assertTrue(sawFat16, "saw FAT16 volume");
        assertTrue(sawFat32, "saw FAT32 volume");
    }
}
