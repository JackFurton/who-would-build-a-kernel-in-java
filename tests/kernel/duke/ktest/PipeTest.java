package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.user.Process;
import duke.kernel.user.Signals;
import duke.kernel.user.SystemCalls;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

final class PipeTest {

    // In the data page: three pairs of descriptors, then results, a message and read buffers.
    private static final int FDS = 0;
    private static final int RESULTS = 64;
    private static final int MESSAGE = 256;
    private static final int BUFFER = 512;
    private static final int BIG = 1024;
    private static final int BIG_BYTES = 2048;

    private static long peekLong(byte[] page, int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = v << 8 | page[offset + i] & 0xFF;
        }
        return v;
    }

    private static String text(byte[] page, int offset, int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append((char) (page[offset + i] & 0xFF));
        }
        return sb.toString();
    }

    private static long result(byte[] page, int n) {
        return peekLong(page, RESULTS + 8 * n);
    }

    /** syscall(number, the int at fdAddress, a1, a2), then mov [result], rax. */
    private static Code fdCall(Code c, int number, long fdAddress, long a1, long a2, long result) {
        return c.movEax(number).b(0x8B, 0x3C, 0x25).imm32(fdAddress).movRsi(a1).b(0x48, 0xBA).imm64(a2).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(result);
    }

    private static void message(Program p, String s) {
        for (int i = 0; i < s.length(); i++) {
            Magic.pokeByte(p.kernelView(MESSAGE + i), (byte) s.charAt(i));
        }
    }

    static void testReadWriteEofAndEpipe() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        long r = d + RESULTS;
        message(p, "hello");
        // Ignore SIGPIPE so the broken-pipe write below returns -EPIPE instead of terminating the test.
        Magic.pokeLong(p.kernelView(320), Signals.SIG_IGN);
        Code c = new Code()
                .call6(SystemCalls.RT_SIGACTION, Signals.SIGPIPE, d + 320, 0, 8, 0, 0, d + 352)
                .call(SystemCalls.PIPE, d + FDS, 0, 0, r);
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + MESSAGE, 5, r + 8);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER, 64, r + 16);
        fdCall(c, SystemCalls.CLOSE, d + FDS + 4, 0, 0, r + 24);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER + 64, 64, r + 32);
        // A second pipe, its read end closed.
        c.call(SystemCalls.PIPE2, d + FDS + 8, SystemCalls.O_CLOEXEC, 0, r + 40);
        fdCall(c, SystemCalls.CLOSE, d + FDS + 8, 0, 0, r + 48);
        fdCall(c, SystemCalls.WRITE, d + FDS + 12, d + MESSAGE, 5, r + 56);
        fdCall(c, SystemCalls.FSTAT, d + FDS, d + BIG, 0, r + 64);
        c.call(SystemCalls.PIPE2, d + FDS + 16, 0x1000, 0, r + 72);
        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0, result(page, 0), "pipe");
        assertEquals(3, page[FDS], "the read end on the lowest free descriptor");
        assertEquals(4, page[FDS + 4], "then the write end");
        assertEquals(5, result(page, 1), "written");
        assertEquals(5, result(page, 2), "read back");
        assertEquals("hello", text(page, BUFFER, 5), "what was written");
        assertEquals(0, result(page, 3), "write end closed");
        assertEquals(0, result(page, 4), "EOF once no write end is left");
        assertEquals(0, result(page, 5), "pipe2 with O_CLOEXEC");
        assertEquals(0, result(page, 6), "read end closed");
        assertEquals(-SystemCalls.EPIPE, result(page, 7), "EPIPE once no read end is left");
        assertEquals(0, result(page, 8), "fstat");
        assertEquals(0010600, page[BIG + 24] & 0xFF | (page[BIG + 25] & 0xFF) << 8, "a FIFO");
        assertEquals(-SystemCalls.EINVAL, result(page, 9), "unknown pipe2 flag");
        assertEquals(0, status[0], "exit status");
    }

    static void testNonBlockingReadAndFlags() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        long r = d + RESULTS;
        message(p, "x");
        // Ignore SIGPIPE so the broken-pipe write below returns -EPIPE instead of terminating the test.
        Magic.pokeLong(p.kernelView(320), Signals.SIG_IGN);
        Code c = new Code()
                .call6(SystemCalls.RT_SIGACTION, Signals.SIGPIPE, d + 320, 0, 8, 0, 0, d + 352)
                .call(SystemCalls.PIPE2, d + FDS, SystemCalls.O_NONBLOCK, 0, r);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER, 64, r + 8);
        // A second pipe with both O_NONBLOCK and O_CLOEXEC.
        c.call(SystemCalls.PIPE2, d + FDS + 8, SystemCalls.O_NONBLOCK | SystemCalls.O_CLOEXEC, 0, r + 16);
        fdCall(c, SystemCalls.FCNTL, d + FDS + 8, SystemCalls.F_GETFD, 0, r + 24);
        fdCall(c, SystemCalls.FCNTL, d + FDS + 12, SystemCalls.F_GETFD, 0, r + 32);
        fdCall(c, SystemCalls.READ, d + FDS + 8, d + BUFFER, 64, r + 40);
        fdCall(c, SystemCalls.CLOSE, d + FDS + 12, 0, 0, r + 48);
        fdCall(c, SystemCalls.READ, d + FDS + 8, d + BUFFER, 64, r + 56);
        // Closing the read end still gives EPIPE on a non-blocking write.
        fdCall(c, SystemCalls.CLOSE, d + FDS, 0, 0, r + 64);
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + MESSAGE, 1, r + 72);
        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0, result(page, 0), "pipe2 with O_NONBLOCK");
        assertEquals(-SystemCalls.EAGAIN, result(page, 1), "empty read with writer open");
        assertEquals(0, result(page, 2), "pipe2 with O_NONBLOCK | O_CLOEXEC");
        assertEquals(SystemCalls.FD_CLOEXEC, result(page, 3), "read end FD_CLOEXEC");
        assertEquals(SystemCalls.FD_CLOEXEC, result(page, 4), "write end FD_CLOEXEC");
        assertEquals(-SystemCalls.EAGAIN, result(page, 5), "empty read on second pipe");
        assertEquals(0, result(page, 6), "second write end closed");
        assertEquals(0, result(page, 7), "EOF when write end closed");
        assertEquals(0, result(page, 8), "read end closed");
        assertEquals(-SystemCalls.EPIPE, result(page, 9), "EPIPE on non-blocking write");
        assertEquals(0, status[0], "exit status");
    }

    static void testNonBlockingWrite() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        long r = d + RESULTS;
        message(p, "x");
        Code c = new Code().call(SystemCalls.PIPE2, d + FDS, SystemCalls.O_NONBLOCK, 0, r);
        // Fill the pipe (65536 bytes = 32 * 2048).
        c.b(0x41, 0xBC).imm32(32);                                          // mov r12d, 32
        int fill = c.position();
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + BIG, BIG_BYTES, r + 8);
        c.b(0x41, 0xFF, 0xCC).jcc(0x5, fill);                               // dec r12d; jnz fill
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + MESSAGE, 1, r + 16);
        // Make room for 1000 bytes: a 2048-byte (<= PIPE_BUF) write must fail with EAGAIN.
        fdCall(c, SystemCalls.READ, d + FDS, d + BIG, 1000, r + 24);
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + BIG, BIG_BYTES, r + 32);
        // An 8192-byte (> PIPE_BUF) write puts in the 1000 bytes that fit.
        c.mmap(8192, SystemCalls.PROT_READ | SystemCalls.PROT_WRITE,
                SystemCalls.MAP_PRIVATE | SystemCalls.MAP_ANONYMOUS, -1);
        c.b(0x49, 0x89, 0xC5).b(0x48, 0x89, 0x04, 0x25).imm32(r + 40);      // mov r13, rax; mov [r + 40], rax
        c.movEax(SystemCalls.WRITE).b(0x8B, 0x3C, 0x25).imm32(d + FDS + 4)
                .b(0x4C, 0x89, 0xEE).movEdx(8192).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(r + 48);
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + MESSAGE, 1, r + 56);
        // Make room for 5000 bytes (> PIPE_BUF): an 8192-byte write returns 5000 across two chunks.
        c.movEax(SystemCalls.READ).b(0x8B, 0x3C, 0x25).imm32(d + FDS)
                .b(0x4C, 0x89, 0xEE).movEdx(5000).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(r + 64);
        c.movEax(SystemCalls.WRITE).b(0x8B, 0x3C, 0x25).imm32(d + FDS + 4)
                .b(0x4C, 0x89, 0xEE).movEdx(8192).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(r + 72);
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + MESSAGE, 1, r + 80);
        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0, result(page, 0), "pipe2 with O_NONBLOCK");
        assertEquals(BIG_BYTES, result(page, 1), "last chunk filling pipe");
        assertEquals(-SystemCalls.EAGAIN, result(page, 2), "write into full pipe");
        assertEquals(1000, result(page, 3), "drained 1000 bytes");
        assertEquals(-SystemCalls.EAGAIN, result(page, 4), "small write that doesn't fit");
        assertTrue(result(page, 5) > 0, "mmap");
        assertEquals(1000, result(page, 6), "big write puts in 1000 bytes");
        assertEquals(-SystemCalls.EAGAIN, result(page, 7), "pipe full again");
        assertEquals(5000, result(page, 8), "drained 5000 bytes");
        assertEquals(5000, result(page, 9), "big write spans chunks and puts in 5000 bytes");
        assertEquals(-SystemCalls.EAGAIN, result(page, 10), "pipe full after crossing chunk");
        assertEquals(0, status[0], "exit status");
    }

    // The write end stays open while any descriptor still refers to it.
    static void testDupKeepsTheEndOpen() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        long r = d + RESULTS;
        message(p, "dup'd");
        Code c = new Code().call(SystemCalls.PIPE, d + FDS, 0, 0, r);
        fdCall(c, SystemCalls.DUP, d + FDS + 4, 0, 0, r + 8);
        fdCall(c, SystemCalls.CLOSE, d + FDS + 4, 0, 0, r + 16);
        fdCall(c, SystemCalls.WRITE, r + 8, d + MESSAGE, 5, r + 24);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER, 64, r + 32);
        fdCall(c, SystemCalls.CLOSE, r + 8, 0, 0, r + 40);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER, 64, r + 48);
        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(5, result(page, 1), "dup");
        assertEquals(5, result(page, 3), "written through the copy after the original closed");
        assertEquals(5, result(page, 4), "and read");
        assertEquals("dup'd", text(page, BUFFER, 5), "what was written");
        assertEquals(0, result(page, 5), "the copy closed");
        assertEquals(0, result(page, 6), "EOF now");
    }

    /**
     * A forked child writes 80 chunks of 2 KiB, more than the pipe holds, and exits without closing
     * anything. The parent reads until EOF, which only comes once the child's exit closed its copy.
     */
    static void testForkedWriterThroughAFullPipe() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        long r = d + RESULTS;
        Code c = new Code().b(0xE9).imm32(0);
        int child = c.position();
        c.b(0x41, 0xBC).imm32(80);                                          // mov r12d, 80
        int write = c.position();
        fdCall(c, SystemCalls.WRITE, d + FDS + 4, d + BIG, BIG_BYTES, r + 32);
        c.b(0x41, 0xFF, 0xCC).jcc(0x5, write);                              // dec r12d; jnz write
        c.exit(0);
        int start = c.position();
        c.at(1).imm32(start - 5).at(start);
        c.call(SystemCalls.PIPE, d + FDS, 0, 0, r);
        c.call(SystemCalls.FORK, 0, 0, 0, r + 8);
        c.b(0x48, 0x85, 0xC0).jcc(0x4, child);                              // test rax, rax; je child
        fdCall(c, SystemCalls.CLOSE, d + FDS + 4, 0, 0, r + 16);
        c.b(0x4D, 0x31, 0xED);                                              // xor r13, r13
        int read = c.position();
        fdCall(c, SystemCalls.READ, d + FDS, d + BIG, BIG_BYTES, r + 24);
        c.b(0x48, 0x85, 0xC0, 0x0F, 0x8E).imm32(0);                         // test rax, rax; jle done
        int jle = c.position();
        c.b(0x49, 0x01, 0xC5, 0xE9).imm32(read - (c.position() + 4));       // add r13, rax; jmp read
        int done = c.position();
        c.at(jle - 4).imm32(done - jle).at(done);
        c.b(0x4C, 0x89, 0x2C, 0x25).imm32(r + 40);                          // mov [r + 40], r13
        c.call(SystemCalls.WAIT4, -1, 0, 0, r + 48);
        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertTrue(result(page, 1) > 0, "forked: " + result(page, 1));
        assertEquals(0, result(page, 2), "the parent's write end closed");
        assertEquals(0, result(page, 3), "the last read is EOF");
        assertEquals(80L * BIG_BYTES, result(page, 5), "every byte through");
        assertEquals(result(page, 1), result(page, 6), "the child reaped");
    }

    // The process's own write end is open, so only the kill ends the read.
    static void testKillWakesABlockedRead() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        Code c = new Code().call(SystemCalls.PIPE, d + FDS, 0, 0, d + RESULTS);
        fdCall(c, SystemCalls.READ, d + FDS, d + BUFFER, 64, d + RESULTS + 8).exit(1);
        p.load(c);
        Process process = p.start(null);
        Thread.sleep(50);
        assertTrue(!process.ended(), "still reading");
        process.kill();
        assertEquals(0, process.waitFor(), "killed");
        assertEquals(Process.SIGINT, process.waitStatus(), "by Ctrl-C");
    }
}
