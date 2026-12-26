package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.user.Signals;
import duke.kernel.user.SystemCalls;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

final class SignalTest {

    // Offsets in the data page (all well below the stack / signal frame region).
    private static final int RESULTS = 0;
    private static final int ACT = 128;
    private static final int OLD_ACT = 160;
    private static final int MASK_IN = 192;
    private static final int MASK_OUT = 200;
    private static final int MASK_CUR = 208;
    private static final int PENDING = 216;
    private static final int PID = 224;
    private static final int H_COUNT = 232;
    private static final int H_SIG = 240;
    private static final int H_SI_SIGNO = 248;
    private static final int H_SI_PID = 256;
    private static final int SAVED_RBX = 264;
    private static final int SAVED_RCX = 272;
    private static final int WAIT_STATUS = 280;
    private static final int FDS = 288;
    private static final int REQ_TS = 304;
    private static final int REM_TS = 320;
    private static final int MSG = 336;

    private static long peekLong(byte[] page, int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (page[offset + i] & 0xFFL);
        }
        return v;
    }

    private static int peekInt(byte[] page, int offset) {
        return (int) peekLong(page, offset);
    }

    /** Patches a forward 32-bit relative jump or conditional jump emitted with a 0 placeholder. */
    private static void patchRel32(Code c, int dispOffset, int target) {
        int rel = target - (dispOffset + 4);
        for (int i = 0; i < 4; i++) {
            c.bytes[dispOffset + i] = (byte) (rel >>> (8 * i));
        }
    }

    /**
     * Emits a jmp over [restorer, handler], puts a 7-byte rt_sigreturn trampoline and a handler
     * that records sig, si_signo, si_pid, increments H_COUNT, clobbers rbx/rcx/r11, and returns.
     * Returns {restorerAddr, handlerAddr}.
     */
    private static long[] emitSignalTrampolines(Code c, long base, long d) {
        // jmp rel32 main (patched below).
        c.b(0xE9);
        int jmpDisp = c.position();
        c.imm32(0);

        long restorerAddr = base + c.position();
        c.movEax(SystemCalls.RT_SIGRETURN).syscall();

        long handlerAddr = base + c.position();
        // [d + H_SIG] = rdi
        c.b(0x48, 0x89, 0x3C, 0x25).imm32(d + H_SIG);
        // eax = *(int*)(rsi + 0); [d + H_SI_SIGNO] = eax
        c.b(0x8B, 0x06, 0x89, 0x04, 0x25).imm32(d + H_SI_SIGNO);
        // eax = *(int*)(rsi + 16); [d + H_SI_PID] = eax
        c.b(0x8B, 0x46, 0x10, 0x89, 0x04, 0x25).imm32(d + H_SI_PID);
        // inc qword ptr [d + H_COUNT]
        c.b(0x48, 0xFF, 0x04, 0x25).imm32(d + H_COUNT);
        // Clobber rbx, rcx, r11 to verify rt_sigreturn restores them.
        c.b(0x48, 0xC7, 0xC3).imm32(0x3333);
        c.b(0x48, 0xC7, 0xC1).imm32(0x1111);
        c.b(0x49, 0xC7, 0xC3).imm32(0x2222);
        c.b(0xC3); // ret -> restorerAddr

        patchRel32(c, jmpDisp, c.position());
        return new long[] {restorerAddr, handlerAddr};
    }

    static void testSigactionMaskPendingAndSigreturn() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        Code c = new Code();
        long[] addrs = emitSignalTrampolines(c, p.base, d);
        long restorerAddr = addrs[0];
        long handlerAddr = addrs[1];

        // struct kernel_sigaction { handler, flags, restorer, mask }.
        Magic.pokeLong(p.kernelView(ACT), handlerAddr);
        Magic.pokeLong(p.kernelView(ACT + 8), Signals.SA_RESTORER | Signals.SA_SIGINFO);
        Magic.pokeLong(p.kernelView(ACT + 16), restorerAddr);
        Magic.pokeLong(p.kernelView(ACT + 24), 0);
        // Mask containing both SIGUSR1 and SIGKILL (SIGKILL must silently stay unblocked).
        long usr1Bit = 1L << (Signals.SIGUSR1 - 1);
        long killBit = 1L << (Signals.SIGKILL - 1);
        Magic.pokeLong(p.kernelView(MASK_IN), usr1Bit | killBit);

        // 0: rt_sigaction(SIGKILL, &act, 0, 8) -> -EINVAL
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGKILL, d + ACT, 0, 8, 0, 0, d + RESULTS);
        // 1: rt_sigaction(SIGUSR1, &act, 0, 4) -> -EINVAL (wrong sigsetsize)
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGUSR1, d + ACT, 0, 4, 0, 0, d + RESULTS + 8);
        // 2: rt_sigaction(SIGUSR1, &act, &oldAct, 8) -> 0
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGUSR1, d + ACT, d + OLD_ACT, 8, 0, 0, d + RESULTS + 16);
        // 3: rt_sigprocmask(SIG_BLOCK, &maskIn, &maskOut, 8) -> 0
        c.call6(SystemCalls.RT_SIGPROCMASK, Signals.SIG_BLOCK, d + MASK_IN, d + MASK_OUT, 8, 0, 0, d + RESULTS + 24);
        // 4: rt_sigprocmask(SIG_BLOCK, 0, &maskCur, 8) -> 0
        c.call6(SystemCalls.RT_SIGPROCMASK, Signals.SIG_BLOCK, 0, d + MASK_CUR, 8, 0, 0, d + RESULTS + 32);
        // getpid() -> [d + PID]
        c.call(SystemCalls.GETPID, 0, 0, 0, d + PID);
        // 5: kill(pid, SIGUSR1) -> 0 (queued because blocked)
        c.movEax(SystemCalls.KILL).b(0x48, 0x8B, 0x3C, 0x25).imm32(d + PID)
                .movRsi(Signals.SIGUSR1).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS + 40);
        // 6: rt_sigpending(&pending, 8) -> 0
        c.call(SystemCalls.RT_SIGPENDING, d + PENDING, 8, 0, d + RESULTS + 48);
        // 7: snapshot H_COUNT before unblocking (must still be 0)
        c.b(0x48, 0x8B, 0x04, 0x25).imm32(d + H_COUNT)
                .b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS + 56);
        // Put sentinel in rbx, unblock SIGUSR1 (delivers handler immediately on syscall return), then save rbx.
        c.b(0x48, 0xC7, 0xC3).imm32(0x12345678);
        c.call6(SystemCalls.RT_SIGPROCMASK, Signals.SIG_UNBLOCK, d + MASK_IN, 0, 8, 0, 0, d + RESULTS + 64);
        c.b(0x48, 0x89, 0x1C, 0x25).imm32(d + SAVED_RBX);
        // 9: kill(999999, 0) -> -ESRCH
        c.call(SystemCalls.KILL, 999_999, 0, 0, d + RESULTS + 72);

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0L, status[0], "exit status");
        assertEquals(-SystemCalls.EINVAL, peekLong(page, RESULTS), "cannot catch SIGKILL");
        assertEquals(-SystemCalls.EINVAL, peekLong(page, RESULTS + 8), "bad sigsetsize");
        assertEquals(0L, peekLong(page, RESULTS + 16), "rt_sigaction SIGUSR1");
        assertEquals(Signals.SIG_DFL, peekLong(page, OLD_ACT), "previous disposition was SIG_DFL");
        assertEquals(0L, peekLong(page, RESULTS + 24), "rt_sigprocmask block");
        assertEquals(0L, peekLong(page, MASK_OUT), "old mask empty");
        assertEquals(usr1Bit, peekLong(page, MASK_CUR), "SIGKILL cannot be blocked");
        assertEquals(0L, peekLong(page, RESULTS + 40), "kill self SIGUSR1");
        assertEquals(0L, peekLong(page, RESULTS + 48), "rt_sigpending");
        assertEquals(usr1Bit, peekLong(page, PENDING), "SIGUSR1 is pending while blocked");
        assertEquals(0L, peekLong(page, RESULTS + 56), "handler did not run while blocked");
        assertEquals(0L, peekLong(page, RESULTS + 64), "rt_sigprocmask unblock");
        assertEquals(1L, peekLong(page, H_COUNT), "handler ran once upon unblock");
        assertEquals((long) Signals.SIGUSR1, peekLong(page, H_SIG), "handler rdi == SIGUSR1");
        assertEquals(Signals.SIGUSR1, peekInt(page, H_SI_SIGNO), "si_signo == SIGUSR1");
        assertEquals(peekInt(page, PID), peekInt(page, H_SI_PID), "si_pid == sender pid");
        assertEquals(0x12345678L, peekLong(page, SAVED_RBX), "rt_sigreturn restored rbx");
        assertEquals(-SystemCalls.ESRCH, peekLong(page, RESULTS + 72), "kill nonexistent pid -> ESRCH");
    }

    /**
     * Tests signal delivery on a timer interrupt (while the parent spins in ring 3 with no
     * syscalls) and verifies rt_sigreturn restores live rcx and rbx via iretq, then kills the
     * spinning child with SIGKILL and verifies wait4 returns SIGKILL.
     */
    static void testInterruptDeliveryRestoresRcxAndSigkillWaitStatus() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        Code c = new Code();
        long[] addrs = emitSignalTrampolines(c, p.base, d);
        Magic.pokeLong(p.kernelView(ACT), addrs[1]);
        Magic.pokeLong(p.kernelView(ACT + 8), Signals.SA_RESTORER | Signals.SA_SIGINFO);
        Magic.pokeLong(p.kernelView(ACT + 16), addrs[0]);
        Magic.pokeLong(p.kernelView(ACT + 24), 0);

        // Install SIGUSR1 handler before fork.
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGUSR1, d + ACT, 0, 8, 0, 0, d + RESULTS);
        // fork() -> rax (0 in child, childPid in parent).
        c.movEax(SystemCalls.FORK).syscall();
        c.b(0x48, 0x85, 0xC0, 0x0F, 0x85); // test rax, rax; jne parent
        int jneParent = c.position();
        c.imm32(0);

        // Child: getppid(), kill(ppid, SIGUSR1), then spin forever waiting for SIGKILL.
        c.movEax(SystemCalls.GETPPID).syscall();
        c.b(0x48, 0x89, 0xC7).movEax(SystemCalls.KILL).movRsi(Signals.SIGUSR1).syscall();
        int childSpin = c.position();
        c.b(0xF3, 0x90).b(0xE9).imm32(childSpin - (c.position() + 4)); // pause; jmp childSpin

        // Parent: save childPid, load sentinels into rbx and rcx, spin in pure user mode until H_COUNT != 0.
        patchRel32(c, jneParent, c.position());
        c.b(0x48, 0x89, 0x04, 0x25).imm32(d + PID);
        c.b(0x48, 0xC7, 0xC3).imm32(0x11223344); // mov rbx, 0x11223344
        c.b(0x48, 0xC7, 0xC1).imm32(0x55667788); // mov rcx, 0x55667788
        int parentSpin = c.position();
        c.b(0xF3, 0x90).b(0x48, 0x83, 0x3C, 0x25).imm32(d + H_COUNT).b(0).jcc(0x4, parentSpin);
        // Save rbx and rcx after interrupt-driven handler returned via iretq.
        c.b(0x48, 0x89, 0x1C, 0x25).imm32(d + SAVED_RBX);
        c.b(0x48, 0x89, 0x0C, 0x25).imm32(d + SAVED_RCX);
        // kill(childPid, SIGKILL)
        c.movEax(SystemCalls.KILL).b(0x48, 0x8B, 0x3C, 0x25).imm32(d + PID)
                .movRsi(Signals.SIGKILL).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS + 8);
        // wait4(childPid, &WAIT_STATUS, 0, 0)
        c.movEax(SystemCalls.WAIT4).b(0x48, 0x8B, 0x3C, 0x25).imm32(d + PID)
                .movRsi(d + WAIT_STATUS).movEdx(0).b(0x45, 0x31, 0xD2).syscall()
                .b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS + 16);

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0L, status[0], "parent exit status");
        assertEquals(1L, peekLong(page, H_COUNT), "parent caught SIGUSR1 while spinning");
        assertEquals(0x11223344L, peekLong(page, SAVED_RBX), "rbx preserved across interrupt signal");
        assertEquals(0x55667788L, peekLong(page, SAVED_RCX), "rcx preserved across interrupt signal");
        assertEquals(0L, peekLong(page, RESULTS + 8), "kill child SIGKILL");
        assertEquals(peekLong(page, PID), peekLong(page, RESULTS + 16), "wait4 reaped child");
        assertEquals(Signals.SIGKILL, peekInt(page, WAIT_STATUS), "wait status == SIGKILL");
    }

    /**
     * Tests default SIGPIPE termination, SA_RESETHAND with tgkill, and nanosleep returning EINTR
     * with remaining time when interrupted by a caught signal.
     */
    static void testSigpipeResethandAndNanosleepEintr() throws InterruptedException {
        Program p = new Program();
        long d = p.data;
        Code c = new Code();
        long[] addrs = emitSignalTrampolines(c, p.base, d);

        // Action for SIGUSR1 (normal) and SIGUSR2 (SA_RESETHAND).
        Magic.pokeLong(p.kernelView(ACT), addrs[1]);
        Magic.pokeLong(p.kernelView(ACT + 8), Signals.SA_RESTORER);
        Magic.pokeLong(p.kernelView(ACT + 16), addrs[0]);
        Magic.pokeLong(p.kernelView(ACT + 24), 0);

        Magic.pokeLong(p.kernelView(OLD_ACT), addrs[1]);
        Magic.pokeLong(p.kernelView(OLD_ACT + 8), Signals.SA_RESTORER | Signals.SA_RESETHAND);
        Magic.pokeLong(p.kernelView(OLD_ACT + 16), addrs[0]);
        Magic.pokeLong(p.kernelView(OLD_ACT + 24), 0);

        // nanosleep request: 2 seconds (parent) and 30 ms (child).
        Magic.pokeLong(p.kernelView(REQ_TS), 2L);
        Magic.pokeLong(p.kernelView(REQ_TS + 8), 0L);
        Magic.pokeLong(p.kernelView(MSG), 0L);
        Magic.pokeLong(p.kernelView(MSG + 8), 30_000_000L);

        // Child 1: write to pipe with closed read end -> dies with SIGPIPE.
        c.movEax(SystemCalls.FORK).syscall();
        c.b(0x48, 0x85, 0xC0, 0x0F, 0x85);
        int jneParent1 = c.position();
        c.imm32(0);
        c.call(SystemCalls.PIPE, d + FDS, 0, 0, d + RESULTS + 80);
        c.movEax(SystemCalls.CLOSE).b(0x8B, 0x3C, 0x25).imm32(d + FDS).syscall();
        c.movEax(SystemCalls.WRITE).b(0x8B, 0x3C, 0x25).imm32(d + FDS + 4)
                .movRsi(d + MSG).movEdx(1).syscall();
        c.exit(99);

        patchRel32(c, jneParent1, c.position());
        c.b(0x48, 0x89, 0xC7).movEax(SystemCalls.WAIT4).movRsi(d + WAIT_STATUS)
                .movEdx(0).b(0x45, 0x31, 0xD2).syscall();
        c.b(0x8B, 0x04, 0x25).imm32(d + WAIT_STATUS).b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS);

        // Child 2: SA_RESETHAND on SIGUSR2, tgkill self twice -> first caught, second terminates with SIGUSR2.
        c.movEax(SystemCalls.FORK).syscall();
        c.b(0x48, 0x85, 0xC0, 0x0F, 0x85);
        int jneParent2 = c.position();
        c.imm32(0);
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGUSR2, d + OLD_ACT, 0, 8, 0, 0, d + RESULTS + 88);
        c.movEax(SystemCalls.GETPID).syscall();
        c.b(0x48, 0x89, 0xC3); // rbx = pid == tid
        c.movEax(SystemCalls.TGKILL).b(0x48, 0x89, 0xDF).b(0x48, 0x89, 0xDE).movEdx(Signals.SIGUSR2).syscall();
        c.movEax(SystemCalls.TGKILL).b(0x48, 0x89, 0xDF).b(0x48, 0x89, 0xDE).movEdx(Signals.SIGUSR2).syscall();
        c.exit(98);

        patchRel32(c, jneParent2, c.position());
        c.b(0x48, 0x89, 0xC7).movEax(SystemCalls.WAIT4).movRsi(d + WAIT_STATUS)
                .movEdx(0).b(0x45, 0x31, 0xD2).syscall();
        c.b(0x8B, 0x04, 0x25).imm32(d + WAIT_STATUS).b(0x48, 0x89, 0x04, 0x25).imm32(d + RESULTS + 8);

        // Parent installs SIGUSR1 (no SA_RESTART), forks child 3 to wake nanosleep after 30 ms.
        c.call6(SystemCalls.RT_SIGACTION, Signals.SIGUSR1, d + ACT, 0, 8, 0, 0, d + RESULTS + 16);
        c.movEax(SystemCalls.FORK).syscall();
        c.b(0x48, 0x85, 0xC0, 0x0F, 0x85);
        int jneParent3 = c.position();
        c.imm32(0);
        c.call(SystemCalls.NANOSLEEP, d + MSG, 0, 0, d + RESULTS + 96);
        c.movEax(SystemCalls.GETPPID).syscall();
        c.b(0x48, 0x89, 0xC7).movEax(SystemCalls.KILL).movRsi(Signals.SIGUSR1).syscall();
        c.exit(0);

        patchRel32(c, jneParent3, c.position());
        c.b(0x48, 0x89, 0x04, 0x25).imm32(d + PID);
        c.call(SystemCalls.NANOSLEEP, d + REQ_TS, d + REM_TS, 0, d + RESULTS + 24);
        c.movEax(SystemCalls.WAIT4).b(0x48, 0x8B, 0x3C, 0x25).imm32(d + PID)
                .movRsi(d + WAIT_STATUS).movEdx(0).b(0x45, 0x31, 0xD2).syscall();

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(d), null, status);

        assertEquals(0L, status[0], "parent exit status");
        assertEquals((long) Signals.SIGPIPE, peekLong(page, RESULTS), "broken pipe killed child with SIGPIPE");
        assertEquals((long) Signals.SIGUSR2, peekLong(page, RESULTS + 8), "SA_RESETHAND killed child on second SIGUSR2");
        assertEquals(-SystemCalls.EINTR, peekLong(page, RESULTS + 24), "nanosleep interrupted with EINTR");
        assertEquals(1L, peekLong(page, H_COUNT), "parent caught SIGUSR1 from child");
        long remSec = peekLong(page, REM_TS);
        long remNsec = peekLong(page, REM_TS + 8);
        assertTrue(remSec > 0 || remNsec > 0, "nanosleep wrote positive remaining time");
    }
}
