package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.user.SystemCalls;
import duke.kernel.user.Tmpfs;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

final class TmpfsTest {

    private static final int STRINGS = 256;
    private static final int BUF1 = 1024;
    private static final int BUF2 = 1280;
    private static final int STAT_BUF = 1536;
    private static final int STATFS_BUF = 1792;
    private static final int DENTS = 2048;

    private final Program p = new Program();
    private final Code code = new Code();
    private int results;
    private int strings = STRINGS;
    private byte[] page;

    private long str(String s) {
        long at = p.data + strings;
        for (int i = 0; i < s.length(); i++) {
            Magic.pokeByte(p.kernelView(strings + i), (byte) s.charAt(i));
        }
        Magic.pokeByte(p.kernelView(strings + s.length()), (byte) 0);
        strings += s.length() + 1;
        return at;
    }

    private int call(int number, long a0, long a1, long a2) {
        code.call(number, a0, a1, a2, p.data + 8L * results);
        return results++;
    }

    private long peekLong(int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (page[offset + i] & 0xFFL);
        }
        return v;
    }

    private long result(int n) {
        return peekLong(8 * n);
    }

    private String ascii(int offset, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) (page[offset + i] & 0xFF));
        }
        return sb.toString();
    }

    private void run() throws InterruptedException {
        long[] status = new long[1];
        page = p.startAndCollect(code.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");
    }

    static void testCreateWriteSeekTruncateAndUnlinkOpen() throws InterruptedException {
        TmpfsTest t = new TmpfsTest();
        long path = t.str("/tmp/ktest-file");
        long hello = t.str("hello world");
        long bang = t.str("!");

        // Open O_CREAT | O_EXCL | O_RDWR -> fd 3; second O_EXCL fails with EEXIST.
        int open1 = t.call(SystemCalls.OPEN, path, SystemCalls.O_CREAT | SystemCalls.O_EXCL | SystemCalls.O_RDWR, 0);
        int openExcl = t.call(SystemCalls.OPEN, path, SystemCalls.O_CREAT | SystemCalls.O_EXCL | SystemCalls.O_RDWR, 0);
        // Write "hello world", then seek to 14 (past EOF) and write "!" -> sparse zero hole at 11..13.
        int w1 = t.call(SystemCalls.WRITE, 3, hello, 11);
        int seekPast = t.call(SystemCalls.LSEEK, 3, 14, 0);
        int w2 = t.call(SystemCalls.WRITE, 3, bang, 1);
        // Second independent open sees live 15-byte content.
        int open2 = t.call(SystemCalls.OPEN, path, SystemCalls.O_RDONLY, 0);
        int r2 = t.call(SystemCalls.READ, 4, t.p.data + BUF1, 32);
        int close2 = t.call(SystemCalls.CLOSE, 4, 0, 0);
        // ftruncate(3, 5) shrinks to "hello"; stat sees size 5.
        int ftrunc = t.call(SystemCalls.FTRUNCATE, 3, 5, 0);
        int st = t.call(SystemCalls.STAT, path, t.p.data + STAT_BUF, 0);
        // Unlink while fd 3 is open: stat now returns ENOENT, but fd 3 still reads "hello".
        int unl = t.call(SystemCalls.UNLINK, path, 0, 0);
        int stGone = t.call(SystemCalls.STAT, path, t.p.data + STAT_BUF + 160, 0);
        int seek0 = t.call(SystemCalls.LSEEK, 3, 0, 0);
        int rUnlinked = t.call(SystemCalls.READ, 3, t.p.data + BUF2, 32);
        int close1 = t.call(SystemCalls.CLOSE, 3, 0, 0);
        t.run();

        assertEquals(3L, t.result(open1), "open create");
        assertEquals(-SystemCalls.EEXIST, t.result(openExcl), "O_EXCL on existing");
        assertEquals(11L, t.result(w1), "write 11");
        assertEquals(14L, t.result(seekPast), "lseek past EOF");
        assertEquals(1L, t.result(w2), "write sparse tail");
        assertEquals(4L, t.result(open2), "second open");
        assertEquals(15L, t.result(r2), "second open reads 15 bytes");
        assertEquals("hello world", t.ascii(BUF1, 11), "prefix");
        assertEquals((byte) 0, t.page[BUF1 + 11], "sparse hole byte 11");
        assertEquals((byte) 0, t.page[BUF1 + 12], "sparse hole byte 12");
        assertEquals((byte) 0, t.page[BUF1 + 13], "sparse hole byte 13");
        assertEquals((byte) '!', t.page[BUF1 + 14], "sparse tail byte");
        assertEquals(0L, t.result(close2), "close fd 4");
        assertEquals(0L, t.result(ftrunc), "ftruncate to 5");
        assertEquals(0L, t.result(st), "stat after ftruncate");
        assertEquals(5L, t.peekLong(STAT_BUF + 48), "st_size == 5");
        assertEquals(0L, t.result(unl), "unlink open file");
        assertEquals(-SystemCalls.ENOENT, t.result(stGone), "stat after unlink -> ENOENT");
        assertEquals(0L, t.result(seek0), "lseek 0");
        assertEquals(5L, t.result(rUnlinked), "read unlinked open fd");
        assertEquals("hello", t.ascii(BUF2, 5), "unlinked open fd data intact");
        assertEquals(0L, t.result(close1), "close fd 3");
    }

    static void testDirectoriesRenameStatfsAndErrors() throws InterruptedException {
        TmpfsTest t = new TmpfsTest();
        long tmp = t.str("/tmp");
        long dir = t.str("/tmp/kdir");
        long sub = t.str("/tmp/kdir/sub");
        long relNote = t.str("note.txt");
        long movedNote = t.str("/tmp/kdir/sub/moved.txt");
        long intoSelf = t.str("/tmp/kdir/sub/loop");
        long fatFile = t.str("/hello.txt");
        long payload = t.str("abc");

        int mkDir = t.call(SystemCalls.MKDIR, dir, 0, 0);
        int mkSub = t.call(SystemCalls.MKDIR, sub, 0, 0);
        int cd = t.call(SystemCalls.CHDIR, dir, 0, 0);
        // Relative create inside /tmp/kdir.
        int openNote = t.call(SystemCalls.OPEN, relNote, SystemCalls.O_CREAT | SystemCalls.O_WRONLY, 0);
        int wNote = t.call(SystemCalls.WRITE, 3, payload, 3);
        int closeNote = t.call(SystemCalls.CLOSE, 3, 0, 0);
        // getdents64 on /tmp/kdir lists sub and note.txt.
        int openDir = t.call(SystemCalls.OPEN, dir, SystemCalls.O_RDONLY | SystemCalls.O_DIRECTORY, 0);
        int dents = t.call(SystemCalls.GETDENTS64, 3, t.p.data + DENTS, 512);
        int fstatfsDir = t.call(SystemCalls.FSTATFS, 3, t.p.data + STATFS_BUF, 0);
        int closeDir = t.call(SystemCalls.CLOSE, 3, 0, 0);
        // Errors: rmdir non-empty, rmdir /tmp, move dir into itself, cross-fs rename.
        int rmNonEmpty = t.call(SystemCalls.RMDIR, dir, 0, 0);
        int rmRoot = t.call(SystemCalls.RMDIR, tmp, 0, 0);
        int moveIntoSelf = t.call(SystemCalls.RENAME, dir, intoSelf, 0);
        int crossFs = t.call(SystemCalls.RENAME, relNote, fatFile, 0);
        // Rename note.txt -> /tmp/kdir/sub/moved.txt, statfs("/tmp"), then clean up.
        int mv = t.call(SystemCalls.RENAME, relNote, movedNote, 0);
        int stMoved = t.call(SystemCalls.STAT, movedNote, t.p.data + STAT_BUF, 0);
        int sfs = t.call(SystemCalls.STATFS, tmp, t.p.data + STATFS_BUF + 128, 0);
        int cdRoot = t.call(SystemCalls.CHDIR, t.str("/"), 0, 0);
        int unlMoved = t.call(SystemCalls.UNLINK, movedNote, 0, 0);
        int rmSub = t.call(SystemCalls.RMDIR, sub, 0, 0);
        int rmDir = t.call(SystemCalls.RMDIR, dir, 0, 0);
        t.run();

        assertEquals(0L, t.result(mkDir), "mkdir /tmp/kdir");
        assertEquals(0L, t.result(mkSub), "mkdir /tmp/kdir/sub");
        assertEquals(0L, t.result(cd), "chdir /tmp/kdir");
        assertEquals(3L, t.result(openNote), "open relative note.txt");
        assertEquals(3L, t.result(wNote), "write note.txt");
        assertEquals(0L, t.result(closeNote), "close note.txt");
        assertEquals(3L, t.result(openDir), "open /tmp/kdir");
        int dentsLen = (int) t.result(dents);
        assertTrue(dentsLen > 0, "getdents64 non-empty");
        String listing = t.ascii(DENTS, dentsLen);
        assertTrue(listing.contains("sub") && listing.contains("note.txt"), "listing has sub and note.txt");
        assertEquals(0L, t.result(fstatfsDir), "fstatfs tmpfs dir");
        assertEquals(Tmpfs.TMPFS_MAGIC, t.peekLong(STATFS_BUF), "fstatfs TMPFS_MAGIC");
        assertEquals(0L, t.result(closeDir), "close dir");
        assertEquals(-SystemCalls.ENOTEMPTY, t.result(rmNonEmpty), "rmdir non-empty -> ENOTEMPTY");
        assertEquals(-SystemCalls.EBUSY, t.result(rmRoot), "rmdir /tmp -> EBUSY");
        assertEquals(-SystemCalls.EINVAL, t.result(moveIntoSelf), "rename dir into self -> EINVAL");
        assertEquals(-SystemCalls.EXDEV, t.result(crossFs), "cross-fs rename -> EXDEV");
        assertEquals(0L, t.result(mv), "rename into subdir");
        assertEquals(0L, t.result(stMoved), "stat moved file");
        assertEquals(3L, t.peekLong(STAT_BUF + 48), "moved file size == 3");
        assertEquals(0L, t.result(sfs), "statfs /tmp");
        assertEquals(Tmpfs.TMPFS_MAGIC, t.peekLong(STATFS_BUF + 128), "statfs TMPFS_MAGIC");
        assertEquals(0L, t.result(cdRoot), "chdir /");
        assertEquals(0L, t.result(unlMoved), "unlink moved.txt");
        assertEquals(0L, t.result(rmSub), "rmdir sub");
        assertEquals(0L, t.result(rmDir), "rmdir kdir");
    }
}
