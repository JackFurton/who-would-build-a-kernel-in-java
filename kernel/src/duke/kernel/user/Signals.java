package duke.kernel.user;

import duke.kernel.mm.AddressSpace;
import duke.kernel.x86.Frame;
import duke.kernel.x86.Gdt;
import duke.rt.Magic;
import duke.rt.Tib;

/**
 * Per-process POSIX signal dispositions and pending queues, plus user-stack signal frame delivery
 * and {@code rt_sigreturn} matching the Linux x86-64 / musl ABI.
 */
public final class Signals {

    public static final int SIGHUP = 1;
    public static final int SIGINT = 2;
    public static final int SIGQUIT = 3;
    public static final int SIGILL = 4;
    public static final int SIGTRAP = 5;
    public static final int SIGABRT = 6;
    public static final int SIGBUS = 7;
    public static final int SIGFPE = 8;
    public static final int SIGKILL = 9;
    public static final int SIGUSR1 = 10;
    public static final int SIGSEGV = 11;
    public static final int SIGUSR2 = 12;
    public static final int SIGPIPE = 13;
    public static final int SIGALRM = 14;
    public static final int SIGTERM = 15;
    public static final int SIGCHLD = 17;
    public static final int SIGCONT = 18;
    public static final int SIGSTOP = 19;
    public static final int SIGURG = 23;
    public static final int SIGWINCH = 28;
    public static final int MAX_SIG = 64;

    public static final long SIG_DFL = 0;
    public static final long SIG_IGN = 1;

    public static final long SA_SIGINFO = 4;
    public static final long SA_RESTORER = 0x0400_0000L;
    public static final long SA_RESTART = 0x1000_0000L;
    public static final long SA_NODEFER = 0x4000_0000L;
    public static final long SA_RESETHAND = 0x8000_0000L;

    public static final int SIG_BLOCK = 0;
    public static final int SIG_UNBLOCK = 1;
    public static final int SIG_SETMASK = 2;

    public static final int SI_USER = 0;
    public static final int SI_TKILL = -6;
    public static final int SI_KERNEL = 0x80;

    static final int SIGSET_BYTES = 8;
    private static final int KERNEL_SIGACTION_BYTES = 32;

    private static final long UNCATCHABLE_MASK = bit(SIGKILL) | bit(SIGSTOP);
    private static final long DEFAULT_IGNORE_MASK =
            bit(SIGCHLD) | bit(SIGCONT) | bit(SIGURG) | bit(SIGWINCH);

    // User-stack signal frame layout (all sizes/offsets match Linux x86-64 ucontext_t & siginfo_t):
    //   [frameRsp + 0]    : sa_restorer (8 bytes, popped by handler's ret -> rsp == ucontextAddr)
    //   [ucontextAddr + 0]: ucontext_t (424 bytes; gregs at +40, fpstate ptr at +224, uc_sigmask at +296)
    //   [+432]            : siginfo_t (128 bytes, 16-byte aligned)
    //   [+560]            : FXSAVE fpstate (512 bytes, 16-byte aligned)
    private static final int RED_ZONE_BYTES = 128;
    private static final int UCONTEXT_BYTES = 424;
    private static final int UC_STACK_FLAGS_OFFSET = 24;
    private static final int UC_GREGS_OFFSET = 40;
    private static final int UC_FPSTATE_OFFSET = 224;
    private static final int UC_SIGMASK_OFFSET = 296;
    private static final int SIGINFO_OFFSET = 432;
    private static final int FPSTATE_OFFSET = 560;
    private static final int FRAME_BODY_BYTES = FPSTATE_OFFSET + Frame.FPU_STATE_BYTES; // 1072
    private static final int TOTAL_FRAME_BYTES = 8 + FRAME_BODY_BYTES; // 1080
    private static final long SS_DISABLE = 2;
    // User-modifiable RFLAGS bits (CF, PF, AF, ZF, SF, DF, OF); IF (0x200) and bit 1 stay forced on.
    private static final long USER_RFLAGS_MASK = 0x0000_0CD5L;
    private static final long FIXED_RFLAGS = 0x202L;
    private static final int SAFE_MXCSR_MASK = 0xFFBF;

    private final long[] handler = new long[MAX_SIG + 1];
    private final long[] flags = new long[MAX_SIG + 1];
    private final long[] restorer = new long[MAX_SIG + 1];
    private final long[] mask = new long[MAX_SIG + 1];

    private volatile long pending;
    private final int[] pendingPid = new int[MAX_SIG + 1];
    private final int[] pendingCode = new int[MAX_SIG + 1];

    Signals() {
    }

    static long bit(int sig) {
        return 1L << (sig - 1);
    }

    static boolean isDefaultIgnored(int sig) {
        return (DEFAULT_IGNORE_MASK & bit(sig)) != 0;
    }

    /** Copies dispositions for fork; pending signals are NOT inherited per POSIX. */
    synchronized Signals copyForFork() {
        Signals copy = new Signals();
        System.arraycopy(handler, 0, copy.handler, 0, handler.length);
        System.arraycopy(flags, 0, copy.flags, 0, flags.length);
        System.arraycopy(restorer, 0, copy.restorer, 0, restorer.length);
        System.arraycopy(mask, 0, copy.mask, 0, mask.length);
        return copy;
    }

    /** Resets caught handlers to SIG_DFL on execve while preserving SIG_IGN per POSIX. */
    synchronized void resetForExec() {
        for (int sig = 1; sig <= MAX_SIG; sig++) {
            if (handler[sig] != SIG_DFL && handler[sig] != SIG_IGN) {
                handler[sig] = SIG_DFL;
                flags[sig] = 0;
                restorer[sig] = 0;
                mask[sig] = 0;
            }
        }
    }

    /** Posts a process-directed signal (kill, SIGCHLD). */
    void postProcess(int sig, int senderPid, int code) {
        if (sig < 1 || sig > MAX_SIG) {
            return;
        }
        synchronized (this) {
            if (sig != SIGKILL && sig != SIGSTOP && handler[sig] == SIG_IGN) {
                return;
            }
            long b = bit(sig);
            if ((pending & b) == 0) {
                pendingPid[sig] = senderPid;
                pendingCode[sig] = code;
                pending |= b;
            }
        }
        Process.wakeWaiters();
    }

    /** Posts a thread-directed signal (tkill, tgkill, SIGPIPE). */
    static void postThread(Process.Runner target, int sig, int senderPid, int code) {
        if (target == null || sig < 1 || sig > MAX_SIG) {
            return;
        }
        Signals s = target.process.signals;
        synchronized (s) {
            if (sig != SIGKILL && sig != SIGSTOP && s.handler[sig] == SIG_IGN) {
                return;
            }
            long b = bit(sig);
            if ((target.threadPending & b) == 0) {
                target.threadPendingPid[sig] = senderPid;
                target.threadPendingCode[sig] = code;
                target.threadPending |= b;
            }
        }
        Process.wakeWaiters();
    }

    /** Sends a signal to the currently running user thread (for example SIGPIPE on a broken pipe). */
    static void sendSelf(int sig, int code) {
        Process.Runner r = Process.currentRunner();
        if (r != null) {
            postThread(r, sig, r.process.pid, code);
        }
    }

    /**
     * Fast check for whether the calling user thread has any unblocked, non-ignored signal pending.
     * Used by blocking syscalls (wait4, poll, nanosleep, futex, pipes) to return EINTR.
     */
    static boolean hasDeliverable(Process.Runner r) {
        if (r == null) {
            return false;
        }
        Signals s = r.process.signals;
        long avail = (s.pending | r.threadPending) & ~r.sigMask;
        if (avail == 0) {
            return false;
        }
        synchronized (s) {
            avail = (s.pending | r.threadPending) & ~r.sigMask;
            while (avail != 0) {
                int sig = Long.numberOfTrailingZeros(avail) + 1;
                avail &= avail - 1;
                if (sig == SIGKILL) {
                    return true;
                }
                long h = s.handler[sig];
                if (h != SIG_IGN && !(h == SIG_DFL && isDefaultIgnored(sig))) {
                    return true;
                }
            }
            return false;
        }
    }

    // ── Syscalls ──────────────────────────────────────────────────────────────

    static long rtSigaction(int sig, long actAddr, long oldActAddr, long sigsetSize) {
        Process self = Process.current();
        if (self == null) {
            return -SystemCalls.ENOSYS;
        }
        if (sigsetSize != SIGSET_BYTES || sig < 1 || sig > MAX_SIG) {
            return -SystemCalls.EINVAL;
        }
        if (actAddr != 0 && (sig == SIGKILL || sig == SIGSTOP)) {
            return -SystemCalls.EINVAL;
        }
        long[] newAct = null;
        if (actAddr != 0) {
            if (!SystemCalls.userReadable(actAddr, KERNEL_SIGACTION_BYTES)) {
                return -SystemCalls.EFAULT;
            }
            newAct = SystemCalls.getLongs(actAddr, 4);
            if (newAct == null) {
                return -SystemCalls.EFAULT;
            }
        }
        if (oldActAddr != 0 && !SystemCalls.userWritable(oldActAddr, KERNEL_SIGACTION_BYTES)) {
            return -SystemCalls.EFAULT;
        }
        long oldHandler;
        long oldFlags;
        long oldRestorer;
        long oldMask;
        Signals s = self.signals;
        synchronized (s) {
            oldHandler = s.handler[sig];
            oldFlags = s.flags[sig];
            oldRestorer = s.restorer[sig];
            oldMask = s.mask[sig];
            if (newAct != null) {
                s.handler[sig] = newAct[0];
                s.flags[sig] = newAct[1];
                s.restorer[sig] = newAct[2];
                s.mask[sig] = newAct[3] & ~UNCATCHABLE_MASK;
                if (newAct[0] == SIG_IGN || (newAct[0] == SIG_DFL && isDefaultIgnored(sig))) {
                    long clear = ~bit(sig);
                    s.pending &= clear;
                    self.clearThreadPending(clear);
                }
            }
        }
        if (oldActAddr != 0 && !SystemCalls.putLongs(oldActAddr, oldHandler, oldFlags, oldRestorer, oldMask)) {
            return -SystemCalls.EFAULT;
        }
        return 0;
    }

    static long rtSigprocmask(int how, long setAddr, long oldSetAddr, long sigsetSize) {
        Process.Runner r = Process.currentRunner();
        if (r == null) {
            return -SystemCalls.ENOSYS;
        }
        if (sigsetSize != SIGSET_BYTES) {
            return -SystemCalls.EINVAL;
        }
        long newMask = 0;
        if (setAddr != 0) {
            if (how != SIG_BLOCK && how != SIG_UNBLOCK && how != SIG_SETMASK) {
                return -SystemCalls.EINVAL;
            }
            if (!SystemCalls.userReadable(setAddr, SIGSET_BYTES)) {
                return -SystemCalls.EFAULT;
            }
            long[] words = SystemCalls.getLongs(setAddr, 1);
            if (words == null) {
                return -SystemCalls.EFAULT;
            }
            newMask = words[0];
        }
        long oldMask = r.sigMask;
        if (oldSetAddr != 0) {
            if (!SystemCalls.userWritable(oldSetAddr, SIGSET_BYTES) || !SystemCalls.putLongs(oldSetAddr, oldMask)) {
                return -SystemCalls.EFAULT;
            }
        }
        if (setAddr != 0) {
            long updated = switch (how) {
                case SIG_BLOCK -> oldMask | newMask;
                case SIG_UNBLOCK -> oldMask & ~newMask;
                default -> newMask;
            };
            r.sigMask = updated & ~UNCATCHABLE_MASK;
        }
        return 0;
    }

    static long rtSigpending(long setAddr, long sigsetSize) {
        Process.Runner r = Process.currentRunner();
        if (r == null) {
            return -SystemCalls.ENOSYS;
        }
        if (sigsetSize != SIGSET_BYTES) {
            return -SystemCalls.EINVAL;
        }
        if (!SystemCalls.userWritable(setAddr, SIGSET_BYTES)) {
            return -SystemCalls.EFAULT;
        }
        long pendingBlocked = (r.process.signals.pending | r.threadPending) & r.sigMask;
        return SystemCalls.putLongs(setAddr, pendingBlocked) ? 0 : -SystemCalls.EFAULT;
    }

    static long kill(int pid, int sig) {
        Process self = Process.current();
        if (self == null) {
            return -SystemCalls.ENOSYS;
        }
        if (sig < 0 || sig > MAX_SIG) {
            return -SystemCalls.EINVAL;
        }
        return Process.sendSignal(self, pid, sig);
    }

    static long tkill(int tid, int sig) {
        Process self = Process.current();
        if (self == null) {
            return -SystemCalls.ENOSYS;
        }
        if (tid <= 0 || sig < 0 || sig > MAX_SIG) {
            return -SystemCalls.EINVAL;
        }
        return Process.sendThreadSignal(self, 0, tid, sig);
    }

    static long tgkill(int tgid, int tid, int sig) {
        Process self = Process.current();
        if (self == null) {
            return -SystemCalls.ENOSYS;
        }
        if (tgid <= 0 || tid <= 0 || sig < 0 || sig > MAX_SIG) {
            return -SystemCalls.EINVAL;
        }
        return Process.sendThreadSignal(self, tgid, tid, sig);
    }

    // ── Delivery and rt_sigreturn ─────────────────────────────────────────────

    /**
     * Checks for deliverable pending signals before returning to ring 3 from a system call or
     * interrupt. Fatal signals mark the process exiting; caught signals push a Linux x86-64
     * signal frame onto the user stack and rewrite {@code frame} to enter the handler.
     */
    static void deliverPending(long frame, boolean fromSyscall, long syscallNumber) {
        Process.Runner r = Process.currentRunner();
        if (r == null || Process.killedHere()) {
            return;
        }
        Signals s = r.process.signals;
        if (((s.pending | r.threadPending) & ~r.sigMask) == 0) {
            return;
        }
        while (true) {
            int sig;
            int senderPid;
            int siCode;
            long h;
            long fl;
            long rest;
            long oldMask;
            synchronized (s) {
                long avail = (s.pending | r.threadPending) & ~r.sigMask;
                if (avail == 0) {
                    return;
                }
                if ((avail & bit(SIGKILL)) != 0) {
                    sig = SIGKILL;
                } else {
                    sig = Long.numberOfTrailingZeros(avail) + 1;
                }
                long b = bit(sig);
                if ((r.threadPending & b) != 0) {
                    r.threadPending &= ~b;
                    senderPid = r.threadPendingPid[sig];
                    siCode = r.threadPendingCode[sig];
                } else {
                    s.pending &= ~b;
                    senderPid = s.pendingPid[sig];
                    siCode = s.pendingCode[sig];
                }
                h = s.handler[sig];
                fl = s.flags[sig];
                rest = s.restorer[sig];
                if (sig == SIGKILL || (h == SIG_DFL && !isDefaultIgnored(sig))) {
                    r.process.terminateBySignal(sig);
                    return;
                }
                if (h == SIG_IGN || (h == SIG_DFL && isDefaultIgnored(sig))) {
                    continue;
                }
                if ((fl & SA_RESETHAND) != 0) {
                    s.handler[sig] = SIG_DFL;
                    s.flags[sig] = 0;
                    s.restorer[sig] = 0;
                    s.mask[sig] = 0;
                }
                oldMask = r.sigMask;
                long addMask = s.mask[sig] | ((fl & SA_NODEFER) == 0 ? b : 0L);
                r.sigMask = (oldMask | addMask) & ~UNCATCHABLE_MASK;
            }

            if (!setupUserFrame(frame, sig, senderPid, siCode, h, fl, rest, oldMask, fromSyscall, syscallNumber)) {
                r.process.terminateBySignal(SIGSEGV);
            }
            return;
        }
    }

    private static boolean setupUserFrame(long frame, int sig, int senderPid, int siCode,
            long handlerAddr, long saFlags, long restorerAddr, long oldMask,
            boolean fromSyscall, long syscallNumber) {
        if (handlerAddr <= 1 || handlerAddr >= AddressSpace.END
                || restorerAddr <= 0 || restorerAddr >= AddressSpace.END) {
            return false;
        }
        long oldRsp = Frame.rsp(frame);
        long top = (oldRsp - RED_ZONE_BYTES) & ~15L;
        long ucontextAddr = top - FRAME_BODY_BYTES;
        long siginfoAddr = ucontextAddr + SIGINFO_OFFSET;
        long fpstateAddr = ucontextAddr + FPSTATE_OFFSET;
        long frameRsp = ucontextAddr - 8;
        if (frameRsp <= 0 || top > oldRsp || !SystemCalls.userWritable(frameRsp, TOTAL_FRAME_BYTES)) {
            return false;
        }

        long savedRip = Frame.rip(frame);
        long savedRax = Frame.register(frame, Frame.RAX);
        if (fromSyscall && savedRax == -SystemCalls.EINTR
                && (saFlags & SA_RESTART) != 0 && isRestartable(syscallNumber)) {
            savedRip -= 2;
            savedRax = syscallNumber;
        }

        byte[] buf = new byte[TOTAL_FRAME_BYTES];
        // Return address popped by handler's ret instruction -> jumps to sa_restorer (rt_sigreturn).
        putLe64(buf, 0, restorerAddr);

        // ucontext_t at buf + 8.
        int uc = 8;
        putLe64(buf, uc + UC_STACK_FLAGS_OFFSET, SS_DISABLE);
        // gregs[0..17] in Linux x86-64 sigcontext order.
        int g = uc + UC_GREGS_OFFSET;
        putLe64(buf, g + 8 * 0, Frame.register(frame, Frame.R8));
        putLe64(buf, g + 8 * 1, Frame.register(frame, Frame.R9));
        putLe64(buf, g + 8 * 2, Frame.register(frame, Frame.R10));
        putLe64(buf, g + 8 * 3, Frame.register(frame, Frame.R11));
        putLe64(buf, g + 8 * 4, Frame.register(frame, Frame.R12));
        putLe64(buf, g + 8 * 5, Frame.register(frame, Frame.R13));
        putLe64(buf, g + 8 * 6, Frame.register(frame, Frame.R14));
        putLe64(buf, g + 8 * 7, Frame.register(frame, Frame.R15));
        putLe64(buf, g + 8 * 8, Frame.register(frame, Frame.RDI));
        putLe64(buf, g + 8 * 9, Frame.register(frame, Frame.RSI));
        putLe64(buf, g + 8 * 10, Frame.register(frame, Frame.RBP));
        putLe64(buf, g + 8 * 11, Frame.register(frame, Frame.RBX));
        putLe64(buf, g + 8 * 12, Frame.register(frame, Frame.RDX));
        putLe64(buf, g + 8 * 13, savedRax);
        putLe64(buf, g + 8 * 14, Frame.register(frame, Frame.RCX));
        putLe64(buf, g + 8 * 15, oldRsp);
        putLe64(buf, g + 8 * 16, savedRip);
        putLe64(buf, g + 8 * 17, Frame.rflags(frame));
        putLe64(buf, g + 8 * 18, Gdt.USER_CODE);
        putLe64(buf, g + 8 * 21, oldMask);
        putLe64(buf, uc + UC_FPSTATE_OFFSET, fpstateAddr);
        putLe64(buf, uc + UC_SIGMASK_OFFSET, oldMask);

        // siginfo_t at buf + 8 + SIGINFO_OFFSET.
        int si = uc + SIGINFO_OFFSET;
        putLe32(buf, si, sig);
        putLe32(buf, si + 8, siCode);
        putLe32(buf, si + 16, senderPid);

        // 512-byte FXSAVE area at buf + 8 + FPSTATE_OFFSET.
        Magic.copyMemory(Magic.addressOf(buf) + Tib.ARRAY_DATA + uc + FPSTATE_OFFSET,
                Frame.fpuState(frame), Frame.FPU_STATE_BYTES);

        if (!SystemCalls.putBytes(frameRsp, buf, 0, buf.length)) {
            return false;
        }

        Frame.setRip(frame, handlerAddr);
        Frame.setRsp(frame, frameRsp);
        Frame.setRflags(frame, (Frame.rflags(frame) & ~0x400L) | FIXED_RFLAGS);
        Frame.setRegister(frame, Frame.RDI, sig);
        Frame.setRegister(frame, Frame.RSI, siginfoAddr);
        Frame.setRegister(frame, Frame.RDX, ucontextAddr);
        Frame.setRegister(frame, Frame.RAX, 0);
        return true;
    }

    /** Restores user registers, FPU state, and signal mask from the signal frame at user RSP. */
    static void sigreturn(long frame) {
        Process.Runner r = Process.currentRunner();
        if (r == null) {
            return;
        }
        long ucontextAddr = Frame.rsp(frame);
        if (!SystemCalls.userReadable(ucontextAddr, UCONTEXT_BYTES)) {
            r.process.terminateBySignal(SIGSEGV);
            return;
        }
        byte[] uc = SystemCalls.getBytes(ucontextAddr, UCONTEXT_BYTES);
        if (uc == null) {
            r.process.terminateBySignal(SIGSEGV);
            return;
        }
        int g = UC_GREGS_OFFSET;
        long savedRip = getLe64(uc, g + 8 * 16);
        long savedRsp = getLe64(uc, g + 8 * 15);
        long savedEfl = getLe64(uc, g + 8 * 17);
        long fpstateAddr = getLe64(uc, UC_FPSTATE_OFFSET);
        long savedMask = getLe64(uc, UC_SIGMASK_OFFSET);
        if (savedRip < 0 || savedRip >= AddressSpace.END) {
            r.process.terminateBySignal(SIGSEGV);
            return;
        }

        Frame.setRegister(frame, Frame.R8, getLe64(uc, g + 8 * 0));
        Frame.setRegister(frame, Frame.R9, getLe64(uc, g + 8 * 1));
        Frame.setRegister(frame, Frame.R10, getLe64(uc, g + 8 * 2));
        Frame.setRegister(frame, Frame.R11, getLe64(uc, g + 8 * 3));
        Frame.setRegister(frame, Frame.R12, getLe64(uc, g + 8 * 4));
        Frame.setRegister(frame, Frame.R13, getLe64(uc, g + 8 * 5));
        Frame.setRegister(frame, Frame.R14, getLe64(uc, g + 8 * 6));
        Frame.setRegister(frame, Frame.R15, getLe64(uc, g + 8 * 7));
        Frame.setRegister(frame, Frame.RDI, getLe64(uc, g + 8 * 8));
        Frame.setRegister(frame, Frame.RSI, getLe64(uc, g + 8 * 9));
        Frame.setRegister(frame, Frame.RBP, getLe64(uc, g + 8 * 10));
        Frame.setRegister(frame, Frame.RBX, getLe64(uc, g + 8 * 11));
        Frame.setRegister(frame, Frame.RDX, getLe64(uc, g + 8 * 12));
        Frame.setRegister(frame, Frame.RAX, getLe64(uc, g + 8 * 13));
        Frame.setRegister(frame, Frame.RCX, getLe64(uc, g + 8 * 14));
        Frame.setRsp(frame, savedRsp);
        Frame.setRip(frame, savedRip);
        Frame.setRflags(frame, (savedEfl & USER_RFLAGS_MASK) | FIXED_RFLAGS);

        if (fpstateAddr != 0 && SystemCalls.userReadable(fpstateAddr, Frame.FPU_STATE_BYTES)) {
            byte[] fpu = SystemCalls.getBytes(fpstateAddr, Frame.FPU_STATE_BYTES);
            if (fpu != null) {
                long fpuDst = Frame.fpuState(frame);
                Magic.copyMemory(fpuDst, Magic.addressOf(fpu) + Tib.ARRAY_DATA, Frame.FPU_STATE_BYTES);
                Magic.pokeInt(fpuDst + 24, Magic.peekInt(fpuDst + 24) & SAFE_MXCSR_MASK);
            }
        }
        r.sigMask = savedMask & ~UNCATCHABLE_MASK;
    }

    private static boolean isRestartable(long syscallNumber) {
        return syscallNumber == SystemCalls.READ
                || syscallNumber == SystemCalls.WRITE
                || syscallNumber == SystemCalls.READV
                || syscallNumber == SystemCalls.WRITEV
                || syscallNumber == SystemCalls.WAIT4
                || syscallNumber == SystemCalls.FUTEX;
    }

    private static void putLe32(byte[] buf, int off, int v) {
        buf[off] = (byte) v;
        buf[off + 1] = (byte) (v >>> 8);
        buf[off + 2] = (byte) (v >>> 16);
        buf[off + 3] = (byte) (v >>> 24);
    }

    private static void putLe64(byte[] buf, int off, long v) {
        for (int i = 0; i < 8; i++) {
            buf[off + i] = (byte) (v >>> (8 * i));
        }
    }

    private static long getLe64(byte[] buf, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buf[off + i] & 0xFFL);
        }
        return v;
    }
}
