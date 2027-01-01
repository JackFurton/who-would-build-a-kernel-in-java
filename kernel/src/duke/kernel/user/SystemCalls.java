package duke.kernel.user;

import duke.kernel.Scheduler;
import duke.kernel.fs.Fat;
import duke.kernel.mm.AddressSpace;
import duke.kernel.mm.KernelAddressSpace;
import duke.kernel.mm.PageTable;
import duke.kernel.mm.PhysicalMemory;
import duke.kernel.net.Network;
import duke.kernel.time.HpetClock;
import duke.kernel.x86.Frame;
import duke.kernel.x86.UserState;
import duke.rt.Magic;
import duke.rt.Tib;
import duke.kernel.time.Timer;
import java.util.ArrayList;
import java.util.List;

/**
 * System calls, numbered and passed the way Linux's are on x86-64: the number in rax, arguments
 * in rdi, rsi, rdx, r10, r8 and r9, and the result, or a negated errno, back in rax.
 */
public final class SystemCalls {

    public static final int READ = 0;
    public static final int WRITE = 1;
    public static final int OPEN = 2;
    public static final int CLOSE = 3;
    public static final int STAT = 4;
    public static final int FCNTL = 72;
    public static final int FSYNC = 74;
    public static final int FDATASYNC = 75;
    public static final int TRUNCATE = 76;
    public static final int FTRUNCATE = 77;
    public static final int FSTAT = 5;
    public static final int LSTAT = 6;
    public static final int POLL = 7;
    public static final int GETDENTS64 = 217;
    public static final int NEWFSTATAT = 262;
    public static final int LSEEK = 8;
    public static final int MMAP = 9;
    public static final int READV = 19;
    public static final int WRITEV = 20;
    public static final int PIPE = 22;
    public static final int MUNMAP = 11;
    public static final int BRK = 12;
    public static final int RT_SIGACTION = 13;
    public static final int RT_SIGPROCMASK = 14;
    public static final int RT_SIGRETURN = 15;
    public static final int DUP = 32;
    public static final int DUP2 = 33;
    public static final int DUP3 = 292;
    public static final int GETPID = 39;
    public static final int SCHED_YIELD = 24;
    public static final int IOCTL = 16;
    public static final int GETUID = 102;
    public static final int GETGID = 104;
    public static final int GETEUID = 107;
    public static final int GETEGID = 108;
    public static final int SET_TID_ADDRESS = 218;
    public static final int CLONE = 56;
    public static final int FORK = 57;
    public static final int EXECVE = 59;
    public static final int WAIT4 = 61;
    public static final int KILL = 62;
    public static final int UNAME = 63;
    public static final int GETCWD = 79;
    public static final int ACCESS = 21;
    public static final int FACCESSAT = 269;
    public static final int FACCESSAT2 = 439;
    public static final int AT_EACCESS = 0x200;
    public static final int CHDIR = 80;
    public static final int RENAME = 82;
    public static final int MKDIR = 83;
    public static final int RMDIR = 84;
    public static final int UNLINK = 87;
    public static final int MKDIRAT = 258;
    public static final int UNLINKAT = 263;
    public static final int RENAMEAT = 264;
    public static final int RENAMEAT2 = 316;
    public static final int AT_REMOVEDIR = 0x200;
    public static final int FCHDIR = 81;
    public static final int GETPPID = 110;
    public static final int RT_SIGPENDING = 127;
    public static final int STATFS = 137;
    public static final int FSTATFS = 138;
    public static final int ARCH_PRCTL = 158;
    public static final int GETTID = 186;
    public static final int TKILL = 200;
    public static final int FUTEX = 202;
    public static final int EXIT = 60;
    public static final int EXIT_GROUP = 231;
    public static final int TGKILL = 234;
    public static final int OPENAT = 257;
    public static final int PIPE2 = 293;
    public static final int GETRANDOM = 318;

    public static final int ESRCH = 3;
    public static final int EINTR = 4;
    public static final int EPERM = 1;
    public static final int ENOENT = 2;
    public static final int EIO = 5;
    public static final int E2BIG = 7;
    public static final int ENOEXEC = 8;
    public static final int EBADF = 9;
    public static final int ECHILD = 10;
    public static final int EAGAIN = 11;
    public static final int ENOMEM = 12;
    public static final int EACCES = 13;
    public static final int EFAULT = 14;
    public static final int ENOTDIR = 20;
    public static final int EBUSY = 16;
    public static final int EEXIST = 17;
    public static final int EXDEV = 18;
    public static final int EISDIR = 21;
    public static final int EFBIG = 27;
    public static final int ENOSPC = 28;
    public static final int EINVAL = 22;
    public static final int ENOTTY = 25;
    public static final int EMFILE = 24;
    public static final int ESPIPE = 29;
    public static final int EROFS = 30;
    public static final int ENAMETOOLONG = 36;
    public static final int EPIPE = 32;
    public static final int ERANGE = 34;
    public static final int ENOSYS = 38;
    public static final int ENOTEMPTY = 39;
    public static final int ETIMEDOUT = 110;

    public static final int PROT_READ = 1;
    public static final int PROT_WRITE = 2;
    public static final int PROT_EXEC = 4;
    public static final int MAP_PRIVATE = 2;
    public static final int MAP_FIXED = 0x10;
    public static final int MAP_ANONYMOUS = 0x20;
    public static final int MAP_NORESERVE = 0x4000;
    public static final int WNOHANG = 1;
    public static final int O_ACCMODE = 3;
    public static final int O_RDONLY = 0;
    public static final int O_WRONLY = 1;
    public static final int O_RDWR = 2;
    public static final int O_CREAT = 0x40;
    public static final int O_EXCL = 0x80;
    public static final int O_TRUNC = 0x200;
    public static final int O_APPEND = 0x400;
    public static final int O_NONBLOCK = 04000;
    public static final int O_DIRECTORY = 0x10000;
    public static final int O_CLOEXEC = 0x80000;
    public static final int F_DUPFD = 0;
    public static final int F_GETFD = 1;
    public static final int F_SETFD = 2;
    public static final int F_GETFL = 3;
    public static final int F_DUPFD_CLOEXEC = 1030;
    public static final int FD_CLOEXEC = 1;
    public static final int AT_FDCWD = -100;
    static final int AT_SYMLINK_NOFOLLOW = 0x100;
    static final int AT_EMPTY_PATH = 0x1000;
    /** sizeof(struct stat) on x86-64. */
    public static final int STAT_BYTES = 144;
    /** sizeof(struct statfs) on x86-64. */
    public static final int STATFS_BYTES = 120;
    /** Linux magic number for FAT/MSDOS filesystems. */
    public static final int MSDOS_SUPER_MAGIC = 0x4d44;
    private static final int PATH_MAX = 4096;
    /** More argv or envp entries than this get E2BIG; they'd never fit the stack's top page anyway. */
    private static final int MAX_ARGS = 1024;
    private static final int IOV_MAX = 1024;
    public static final int ARCH_SET_GS = 0x1001;
    public static final int ARCH_SET_FS = 0x1002;
    public static final int ARCH_GET_FS = 0x1003;
    public static final int ARCH_GET_GS = 0x1004;
    public static final int CLONE_VM = 0x100;
    public static final int CLONE_FS = 0x200;
    public static final int CLONE_FILES = 0x400;
    public static final int CLONE_SIGHAND = 0x800;
    public static final int CLONE_THREAD = 0x10000;
    public static final int CLONE_SYSVSEM = 0x40000;
    public static final int CLONE_SETTLS = 0x80000;
    public static final int CLONE_PARENT_SETTID = 0x100000;
    public static final int CLONE_CHILD_CLEARTID = 0x200000;
    public static final int CLONE_DETACHED = 0x400000;
    public static final int CLONE_CHILD_SETTID = 0x1000000;
    /** What a thread shares with the one that made it; the only kind of clone there is so far. */
    public static final int CLONE_THREAD_FLAGS = CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND | CLONE_THREAD;
    public static final int FUTEX_WAIT = 0;
    public static final int FUTEX_WAKE = 1;
    public static final int FUTEX_PRIVATE_FLAG = 128;
    /** sizeof(struct rusage), which wait4 zeroes: nothing's accounted yet. */
    private static final int RUSAGE_BYTES = 144;

    public static final int NANOSLEEP = 35;
    public static final int CLOCK_GETTIME = 228;
    public static final int CLOCK_MONOTONIC = 1;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long NANOS_PER_MILLISECOND = 1_000_000L;

    private SystemCalls() {
    }

    /** Called by the compiler's syscall entry stub on the thread's kernel stack, interrupts off. */
    static void dispatch(long frame) {
        Magic.enableInterrupts();
        long number = Frame.register(frame, Frame.RAX);
        long a0 = Frame.register(frame, Frame.RDI);
        long result;
        long a1 = Frame.register(frame, Frame.RSI);
        long a2 = Frame.register(frame, Frame.RDX);
        if (number == READ) {
            result = read(a0, a1, a2);
        } else if (number == WRITE) {
            result = write(a0, a1, a2);
        } else if (number == READV || number == WRITEV) {
            result = vector(a0, a1, a2, number == READV);
        } else if (number == OPEN) {
            result = open(AT_FDCWD, a0, a1);
        } else if (number == OPENAT) {
            result = open((int) a0, a1, a2);
        } else if (number == CLOSE) {
            result = files().close(a0) ? 0 : -EBADF;
        } else if (number == FCNTL) {
            result = fcntl(a0, a1, a2);
        } else if (number == FSYNC || number == FDATASYNC) {
            OpenFile file = files().get(a0);
            result = file == null ? -EBADF : file.sync();
        } else if (number == TRUNCATE) {
            result = truncatePath(a0, a1);
        } else if (number == FTRUNCATE) {
            OpenFile file = files().get(a0);
            result = file == null ? -EBADF : file.truncate(a1);
        } else if (number == DUP) {
            result = files().dup(a0);
        } else if (number == DUP2) {
            result = files().dup2(a0, a1);
        } else if (number == DUP3) {
            result = files().dup3(a0, a1, a2);
        } else if (number == PIPE || number == PIPE2) {
            result = pipe(a0, number == PIPE2 ? a1 : 0);
        } else if (number == FSTAT) {
            result = fstat(a0, a1);
        } else if (number == STATFS) {
            result = statfs(a0, a1);
        } else if (number == FSTATFS) {
            result = fstatfs(a0, a1);
        } else if (number == STAT || number == LSTAT) {
            result = stat(AT_FDCWD, a0, a1, 0);
        } else if (number == NEWFSTATAT) {
            result = stat((int) a0, a1, a2, Frame.register(frame, Frame.R10));
        } else if (number == GETDENTS64) {
            OpenFile file = files().get(a0);
            result = file == null ? -EBADF : !userWritable(a1, a2) ? -EFAULT : file.getdents(a1, a2);
        } else if (number == LSEEK) {
            OpenFile file = files().get(a0);
            result = file == null ? -EBADF : file.seek(a1, (int) a2);
        } else if (number == MMAP) {
            result = mmap(Frame.register(frame, Frame.RSI), Frame.register(frame, Frame.RDX),
                    Frame.register(frame, Frame.R10), Frame.register(frame, Frame.R8), Frame.register(frame, Frame.R9));
        } else if (number == MUNMAP) {
            result = munmap(a0, a1);
        } else if (number == BRK) {
            result = Scheduler.addressSpace().setBreakEnd(a0);
        } else if (number == IOCTL) {
            OpenFile file = files().get(a0);
            result = file == null ? -EBADF : file.ioctl(a1, a2);
        } else if (number == SET_TID_ADDRESS) {
            int tid = Process.currentTid();
            result = tid != 0 ? tid : Scheduler.currentId();
        } else if (number == SCHED_YIELD) {
            Thread.yield();
            result = 0;
        } else if (number == GETUID || number == GETEUID || number == GETGID || number == GETEGID) {
            result = 0;
        } else if (number == GETPID || number == GETPPID) {
            Process self = Process.current();
            result = self == null ? -ESRCH : number == GETPID ? self.pid : self.parentPid();
        } else if (number == ARCH_PRCTL) {
            result = archPrctl(a0, Frame.register(frame, Frame.RSI));
        } else if (number == WAIT4) {
            result = wait4((int) a0, Frame.register(frame, Frame.RSI), Frame.register(frame, Frame.RDX),
                    Frame.register(frame, Frame.R10));
        } else if (number == UNAME) {
            result = uname(a0);
        } else if (number == GETCWD) {
            result = getcwd(a0, a1);
        } else if (number == ACCESS) {
            result = access(AT_FDCWD, a0, a1, 0);
        } else if (number == FACCESSAT || number == FACCESSAT2) {
            result = access((int) a0, a1, a2, number == FACCESSAT2 ? Frame.register(frame, Frame.R10) : 0);
        } else if (number == UNLINK || number == RMDIR) {
            result = changeTree(AT_FDCWD, a0, AT_FDCWD, 0, number == RMDIR ? AT_REMOVEDIR : 0, false);
        } else if (number == UNLINKAT) {
            result = (a2 & ~(long) AT_REMOVEDIR) != 0 ? -EINVAL : changeTree((int) a0, a1, AT_FDCWD, 0, (int) a2, false);
        } else if (number == MKDIR || number == MKDIRAT) {
            result = number == MKDIR ? changeTree(AT_FDCWD, a0, AT_FDCWD, 0, 0, true)
                    : changeTree((int) a0, a1, AT_FDCWD, 0, 0, true);
        } else if (number == RENAME) {
            result = changeTree(AT_FDCWD, a0, AT_FDCWD, a1, 0, false);
        } else if (number == RENAMEAT || number == RENAMEAT2) {
            long flags = number == RENAMEAT2 ? Frame.register(frame, Frame.R8) : 0;
            result = flags != 0 ? -EINVAL : changeTree((int) a0, a1, (int) a2, Frame.register(frame, Frame.R10), 0, false);
        } else if (number == CHDIR) {
            result = chdir(a0);
        } else if (number == FCHDIR) {
            result = fchdir(a0);
        } else if (number == FORK) {
            result = fork(frame);
        } else if (number == CLONE) {
            result = clone(frame, a0, a1, a2, Frame.register(frame, Frame.R10), Frame.register(frame, Frame.R8));
        } else if (number == FUTEX) {
            result = futex(a0, a1, a2, Frame.register(frame, Frame.R10));
        } else if (number == GETTID) {
            int tid = Process.currentTid();
            result = tid == 0 ? -ENOSYS : tid;
        } else if (number == EXECVE) {
            result = execve(a0, a1, a2);
            if (result == 0) {
                // The new image is in place; leave the old one's system call the way exit does.
                Magic.disableInterrupts();
                Magic.leaveUser(frame + Frame.BYTES, UserMode.EXECED);
                return;
            }
        } else if (number == EXIT || number == EXIT_GROUP) {
            Process self = Process.current();
            if (number == EXIT_GROUP && self != null) {
                self.exitGroup((int) a0);
            }
            long clearTid = Process.currentClearTid();
            // How a thread joining this one hears it's gone, as pthread_join does on Linux.
            if (number == EXIT && clearTid != 0 && userWritable(clearTid, 4)) {
                putInt(clearTid, 0);
                Futex.wake(Scheduler.addressSpace(), clearTid, 1);
            }
            Magic.disableInterrupts();
            Magic.leaveUser(frame + Frame.BYTES, (int) a0);
            return;
        } else if (number == RT_SIGACTION) {
            result = Signals.rtSigaction((int) a0, a1, a2, Frame.register(frame, Frame.R10));
        } else if (number == RT_SIGPROCMASK) {
            result = Signals.rtSigprocmask((int) a0, a1, a2, Frame.register(frame, Frame.R10));
        } else if (number == RT_SIGRETURN) {
            Signals.sigreturn(frame);
            result = 0;
        } else if (number == RT_SIGPENDING) {
            result = Signals.rtSigpending(a0, a1);
        } else if (number == KILL) {
            result = Signals.kill((int) a0, (int) a1);
        } else if (number == TKILL) {
            result = Signals.tkill((int) a0, (int) a1);
        } else if (number == TGKILL) {
            result = Signals.tgkill((int) a0, (int) a1, (int) a2);
        } else if (number == POLL) {
            result = poll(a0, a1, (int) a2);
        } else if (number >= SocketCalls.SOCKET && number <= SocketCalls.SETSOCKOPT || number == SocketCalls.ACCEPT4) {
            result = socketCall(number, a0, a1, a2, Frame.register(frame, Frame.R10),
                    Frame.register(frame, Frame.R8), Frame.register(frame, Frame.R9));
        } else if (number == CLOCK_GETTIME) {
            result = clockGettime(a0, a1);
        } else if (number == NANOSLEEP) {
            result = nanosleep(a0, a1);
        } else if (number == GETRANDOM) {
            result = getrandom(a0, a1, a2);
        } else {
            result = -ENOSYS;
        }
        if (number != RT_SIGRETURN) {
            Frame.setRegister(frame, Frame.RAX, result);
        }
        Signals.deliverPending(frame, number != RT_SIGRETURN, number);
        Magic.disableInterrupts();
        if (Process.killedHere()) {
            Magic.leaveUser(frame + Frame.BYTES, UserMode.KILLED);
        }
        Magic.setKernelStack(frame + Frame.BYTES);
    }

    /**
     * The bases are in the CPU's MSRs while this thread runs, and the scheduler saves them from
     * there when it switches away, so reading and writing the MSRs is reading and writing the thread's.
     */
    private static long archPrctl(long code, long address) {
        if (code == ARCH_SET_FS || code == ARCH_SET_GS) {
            if (address < 0 || address >= AddressSpace.END) {
                return -EPERM;
            }
            Magic.writeMsr(code == ARCH_SET_FS ? UserState.IA32_FS_BASE : UserState.IA32_KERNEL_GS_BASE, address);
            return 0;
        }
        if (code == ARCH_GET_FS || code == ARCH_GET_GS) {
            if (!userWritable(address, 8)) {
                return -EFAULT;
            }
            long base = Magic.readMsr(code == ARCH_GET_FS ? UserState.IA32_FS_BASE : UserState.IA32_KERNEL_GS_BASE);
            return putLongs(address, base) ? 0 : -EFAULT;
        }
        return -EINVAL;
    }

    /** Children only, by pid or -1 for any: there are no process groups to wait on. */
    private static long wait4(int pid, long status, long options, long usage) {
        Process self = Process.current();
        if (self == null) {
            return -ECHILD;
        }
        if ((options & ~(long) WNOHANG) != 0 || pid == 0 || pid < -1) {
            return -EINVAL;
        }
        if (status != 0 && !userWritable(status, 4) || usage != 0 && !userWritable(usage, RUSAGE_BYTES)) {
            return -EFAULT;
        }
        Process.Reaped reaped;
        try {
            reaped = Process.reap(self, pid, (options & WNOHANG) == 0);
        } catch (InterruptedException e) {
            return -EINTR;
        }
        if (reaped == Process.NO_CHILD) {
            return -ECHILD;
        }
        if (reaped == Process.INTERRUPTED) {
            return -EINTR;
        }
        if (reaped.pid > 0 && (status != 0 && !putInt(status, reaped.status)
                || usage != 0 && !putLongs(usage, new long[RUSAGE_BYTES / 8]))) {
            return -EFAULT;
        }
        return reaped.pid;
    }

    private static long socketCall(long number, long a0, long a1, long a2, long a3, long a4, long a5) {
        return switch ((int) number) {
            case SocketCalls.SOCKET -> SocketCalls.socket(a0, a1, a2);
            case SocketCalls.CONNECT, SocketCalls.BIND -> SocketCalls.connectOrBind(a0, a1, a2, number == SocketCalls.CONNECT);
            case SocketCalls.ACCEPT -> SocketCalls.accept(a0, a1, a2, 0);
            case SocketCalls.ACCEPT4 -> SocketCalls.accept(a0, a1, a2, a3);
            case SocketCalls.SENDTO -> SocketCalls.sendto(a0, a1, a2, a3, a4, a5);
            case SocketCalls.RECVFROM -> SocketCalls.recvfrom(a0, a1, a2, a3, a4, a5);
            case SocketCalls.SHUTDOWN -> SocketCalls.shutdown(a0, a1);
            case SocketCalls.LISTEN -> SocketCalls.listen(a0);
            case SocketCalls.GETSOCKNAME, SocketCalls.GETPEERNAME -> SocketCalls.name(a0, a1, a2, number == SocketCalls.GETPEERNAME);
            case SocketCalls.SETSOCKOPT -> SocketCalls.setsockopt(a0, a1, a2, a3, a4);
            default -> -ENOSYS;
        };
    }

    /** poll(2): checks readiness on up to 1024 descriptors, sleeping briefly between checks. */
    private static long poll(long fdsAddress, long nfds, int timeoutMillis) {
        if (nfds < 0 || nfds > 1024) {
            return -EINVAL;
        }
        int count = (int) nfds;
        long bytes = count * 8L;
        if (count > 0 && (!userReadable(fdsAddress, bytes) || !userWritable(fdsAddress, bytes))) {
            return -EFAULT;
        }
        int[] fds = new int[count];
        int[] events = new int[count];
        if (count > 0) {
            byte[] raw = getBytes(fdsAddress, (int) bytes);
            if (raw == null) {
                return -EFAULT;
            }
            for (int i = 0; i < count; i++) {
                int at = i * 8;
                fds[i] = raw[at] & 0xFF | (raw[at + 1] & 0xFF) << 8
                        | (raw[at + 2] & 0xFF) << 16 | raw[at + 3] << 24;
                events[i] = raw[at + 4] & 0xFF | (raw[at + 5] & 0xFF) << 8;
            }
        }
        long deadline = timeoutMillis > 0 ? HpetClock.nanos() + timeoutMillis * 1_000_000L : 0;
        int[] revents = new int[count];
        FileTable table = files();
        while (true) {
            Network.poll();
            int ready = 0;
            for (int i = 0; i < count; i++) {
                int rev;
                if (fds[i] < 0) {
                    rev = 0;
                } else {
                    OpenFile file = table.get(fds[i]);
                    rev = file == null ? OpenFile.POLLNVAL : file.pollEvents(events[i]);
                }
                revents[i] = rev;
                if (rev != 0) {
                    ready++;
                }
            }
            if (ready > 0 || timeoutMillis == 0 || (timeoutMillis > 0 && HpetClock.nanos() >= deadline)) {
                for (int i = 0; i < count; i++) {
                    byte[] r = new byte[] {(byte) revents[i], (byte) (revents[i] >>> 8)};
                    if (!putBytes(fdsAddress + i * 8L + 6, r, 0, 2)) {
                        return -EFAULT;
                    }
                }
                return ready;
            }
            if (Process.interruptedHere()) {
                return -EINTR;
            }
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                return -EINTR;
            }
        }
    }

    static FileTable files() {
        Process self = Process.current();
        return self != null ? self.files : FileTable.NO_PROCESS;
    }

    /**
     * The child carries on from this system call, returning 0, with a copy of everything: memory,
     * registers, FS, GS and FPU state, and the same open files.
     */
    private static long fork(long frame) {
        Process self = Process.current();
        if (self == null) {
            return -ENOSYS;
        }
        long[] registers = new long[Frame.REGISTERS.length];
        for (int i = 0; i < registers.length; i++) {
            registers[i] = Frame.register(frame, i);
        }
        registers[Frame.RAX] = 0;
        AddressSpace space;
        try {
            space = Scheduler.addressSpace().copy();
        } catch (OutOfMemoryError e) {
            return -ENOMEM;
        }
        long rip = Frame.rip(frame);
        long rsp = Frame.rsp(frame);
        return Process.fork(self, space, rip, rsp, registers, UserState.copyOf(frame)).pid;
    }

    /**
     * A new thread in the caller's process, carrying on from this system call on {@code stack} and
     * returning 0, with the caller's registers and FS, GS and FPU state. Only threads so far: fork
     * is still the way to a new process.
     */
    private static long clone(long frame, long flags, long stack, long parentTid, long childTid, long tls) {
        Process self = Process.current();
        if (self == null) {
            return -ENOSYS;
        }
        long allowed = CLONE_THREAD_FLAGS | CLONE_SYSVSEM | CLONE_SETTLS | CLONE_PARENT_SETTID
                | CLONE_CHILD_CLEARTID | CLONE_DETACHED | CLONE_CHILD_SETTID;
        if ((flags & CLONE_THREAD_FLAGS) != CLONE_THREAD_FLAGS || (flags & ~allowed) != 0 || stack == 0) {
            return -EINVAL;
        }
        if ((flags & CLONE_PARENT_SETTID) != 0 && !userWritable(parentTid, 4)
                || (flags & (CLONE_CHILD_SETTID | CLONE_CHILD_CLEARTID)) != 0 && !userWritable(childTid, 4)) {
            return -EFAULT;
        }
        if ((flags & CLONE_SETTLS) != 0 && (tls < 0 || tls >= AddressSpace.END)) {
            return -EPERM;
        }
        long[] registers = new long[Frame.REGISTERS.length];
        for (int i = 0; i < registers.length; i++) {
            registers[i] = Frame.register(frame, i);
        }
        registers[Frame.RAX] = 0;
        UserState state = UserState.copyOf(frame);
        if ((flags & CLONE_SETTLS) != 0) {
            state.setFsBase(tls);
        }
        long clearTid = (flags & CLONE_CHILD_CLEARTID) != 0 ? childTid : 0;
        Process.Runner thread = self.newThread(Frame.rip(frame), stack, registers, state, clearTid);
        if (thread == null) {
            return -EAGAIN;
        }
        // Before it starts, so the new thread finds its tid already there.
        if ((flags & CLONE_PARENT_SETTID) != 0) {
            putInt(parentTid, thread.tid);
        }
        if ((flags & CLONE_CHILD_SETTID) != 0) {
            putInt(childTid, thread.tid);
        }
        thread.start();
        return thread.tid;
    }

    /** WAIT, with a relative timeout or none, and WAKE. Private or not, a futex is a word of this process. */
    private static long futex(long address, long op, long value, long timeout) {
        int command = (int) op & ~FUTEX_PRIVATE_FLAG;
        if ((address & 3) != 0 || !userReadable(address, 4)) {
            return -EFAULT;
        }
        if (command == FUTEX_WAKE) {
            return Futex.wake(Scheduler.addressSpace(), address, (int) Math.min(value, Integer.MAX_VALUE));
        }
        if (command != FUTEX_WAIT) {
            return -ENOSYS;
        }
        long timeoutNanos = -1;
        if (timeout != 0) {
            long[] timespec = userReadable(timeout, 16) ? getLongs(timeout, 2) : null;
            if (timespec == null) {
                return -EFAULT;
            }
            long seconds = timespec[0];
            long nanos = timespec[1];
            if (seconds < 0 || nanos < 0 || nanos >= 1_000_000_000L) {
                return -EINVAL;
            }
            timeoutNanos = seconds >= Long.MAX_VALUE / 1_000_000_000L ? Long.MAX_VALUE : seconds * 1_000_000_000L + nanos;
        }
        return Futex.wait(Scheduler.addressSpace(), address, (int) value, timeoutNanos);
    }

    /**
     * Loads the new image into a fresh address space first, so a failure returns an error to the
     * old one. Returns 0 once the new one is ready for the caller to switch to.
     */
    private static long execve(long pathAddress, long argvAddress, long envpAddress) {
        Process self = Process.current();
        if (self == null) {
            return -ENOSYS;
        }
        // Linux ends the other threads first. Until that's needed, the caller has to.
        if (!self.singleThreaded()) {
            return -EAGAIN;
        }
        String path = userString(pathAddress);
        String[] argv = userStrings(argvAddress);
        String[] envp = userStrings(envpAddress);
        if (path == null || argv == null || envp == null) {
            return -EFAULT;
        }
        if (argv.length > MAX_ARGS || envp.length > MAX_ARGS) {
            return -E2BIG;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(AT_FDCWD, path);
        byte[] file;
        if (Tmpfs.handles(path)) {
            try {
                file = Tmpfs.readFile(path);
            } catch (IllegalArgumentException e) {
                return -EACCES;
            }
            if (file == null) {
                return -ENOENT;
            }
        } else {
            Fat fs = Fat.mounted();
            if (fs == null) {
                return -ENOENT;
            }
            try {
                if (fs.lookup(path).directory) {
                    return -EACCES;
                }
                file = fs.read(path);
            } catch (IllegalArgumentException e) {
                return -ENOENT;
            } catch (IllegalStateException e) {
                return -EIO;
            }
        }
        try {
            self.replaceImage(Elf.load(file, argv, envp));
        } catch (IllegalArgumentException e) {
            return e.getMessage().equals("arguments too long") ? -E2BIG : -ENOEXEC;
        } catch (OutOfMemoryError e) {
            return -ENOMEM;
        }
        return 0;
    }

    /**
     * The strings a NULL-terminated array of pointers points at, none for a null array, or null
     * if any of it isn't readable. Stops counting past MAX_ARGS.
     */
    private static String[] userStrings(long array) {
        if (array == 0) {
            return new String[0];
        }
        int count = 0;
        while (count <= MAX_ARGS) {
            long[] pointer = userReadable(array + 8L * count, 8) ? getLongs(array + 8L * count, 1) : null;
            if (pointer == null) {
                return null;
            }
            if (pointer[0] == 0) {
                break;
            }
            count++;
        }
        long[] pointers = getLongs(array, count);
        if (pointers == null) {
            return null;
        }
        String[] strings = new String[count];
        for (int i = 0; i < count; i++) {
            strings[i] = userString(pointers[i]);
            if (strings[i] == null) {
                return null;
            }
        }
        return strings;
    }

    private static long read(long fd, long buffer, long count) {
        OpenFile file = files().get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!userWritable(buffer, count)) {
            return -EFAULT;
        }
        return file.read(buffer, count);
    }

    private static long write(long fd, long buffer, long count) {
        OpenFile file = files().get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!userReadable(buffer, count)) {
            return -EFAULT;
        }
        return file.write(buffer, count);
    }

    /**
     * readv and writev: each {@code struct iovec { void *base; size_t len; }} in turn, all checked
     * before any is used, stopping after one that comes up short. Empty ones are skipped: musl's
     * stdio passes one, and a read of 0 from the console or a pipe would wait for nothing.
     */
    private static long vector(long fd, long iov, long count, boolean reads) {
        OpenFile file = files().get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (count < 0 || count > IOV_MAX) {
            return -EINVAL;
        }
        long[] vectors = userReadable(iov, 16 * count) ? getLongs(iov, 2 * (int) count) : null;
        if (vectors == null) {
            return -EFAULT;
        }
        long total = 0;
        for (int i = 0; i < count; i++) {
            long base = vectors[2 * i];
            long length = vectors[2 * i + 1];
            if (length < 0 || length > Long.MAX_VALUE - total) {
                return -EINVAL;
            }
            total += length;
            if (!(reads ? userWritable(base, length) : userReadable(base, length))) {
                return -EFAULT;
            }
        }
        long done = 0;
        for (int i = 0; i < count; i++) {
            long length = vectors[2 * i + 1];
            if (length == 0) {
                continue;
            }
            long n = reads ? file.read(vectors[2 * i], length) : file.write(vectors[2 * i], length);
            if (n < 0) {
                return done > 0 ? done : n;
            }
            done += n;
            if (n < length) {
                break;
            }
        }
        return done;
    }

    /**
     * A file that's written is read whole first and written back whole when the last descriptor
     * closes. Creating or truncating one happens on the disk straight away, so it shows up in
     * listings and to other opens at once, the way it would on Linux.
     */
    private static long open(int directory, long pathAddress, long flags) {
        int access = (int) (flags & O_ACCMODE);
        if (access == O_ACCMODE) {
            return -EINVAL;
        }
        boolean writing = access != O_RDONLY;
        String path = userString(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty()) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(directory, path);
        if (path == null) {
            return notDirectory(directory);
        }
        if (Tmpfs.handles(path)) {
            return openTmpfs(path, flags, access, writing);
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return openVirtual(path, flags, access, writing);
        }
        OpenFile file;
        try {
            Fat.Entry entry = existing(fs, path);
            if (entry == null && !fs.lookup(parent(path)).directory) {
                return -ENOTDIR;
            }
            if (entry != null && (flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) {
                return -EEXIST;
            }
            if (entry != null && entry.directory) {
                if (writing || (flags & O_CREAT) != 0 && !path.endsWith("/")) {
                    return -EISDIR;
                }
                file = OpenFile.directory(withoutSlash(path), fs.listing(path), fs.inode(entry));
            } else if ((flags & O_DIRECTORY) != 0) {
                return entry == null && (flags & O_CREAT) == 0
                        ? openVirtual(path, flags, access, writing)
                        : -ENOTDIR;
            } else if (entry == null && (flags & O_CREAT) == 0) {
                return openVirtual(path, flags, access, writing);
            } else if (entry != null && path.endsWith("/")) {
                return -ENOTDIR;
            } else {
                if (entry == null && VirtualFiles.exists(path)) {
                    return openVirtual(path, flags, access, writing);
                }
                byte[] contents;
                if (entry == null || writing && (flags & O_TRUNC) != 0) {
                    if (path.endsWith("/")) {
                        return -EISDIR;
                    }
                    long made = create(fs, path);
                    if (made < 0) {
                        return made;
                    }
                    contents = new byte[0];
                    entry = fs.lookup(path);
                } else {
                    contents = fs.read(path);
                }
                file = writing
                        ? OpenFile.file(contents, fs.inode(entry), path, access == O_RDWR, (flags & O_APPEND) != 0)
                        : OpenFile.file(contents, fs.inode(entry));
            }
        } catch (IllegalArgumentException e) {
            return openVirtual(path, flags, access, writing);
        } catch (IllegalStateException e) {
            return -EIO;
        }
        return files().add(file, (flags & O_CLOEXEC) != 0, access);
    }

    private static long openTmpfs(String path, long flags, int access, boolean writing) {
        int[] error = new int[1];
        OpenFile file = Tmpfs.open(path, flags, access, writing, error);
        if (file == null) {
            return error[0];
        }
        int fd = files().add(file, (flags & O_CLOEXEC) != 0, access);
        file.release();
        return fd;
    }

    private static long openVirtual(String path, long flags, int access, boolean writing) {
        int[] error = new int[1];
        OpenFile file = VirtualFiles.open(path, flags, writing, error);
        if (file == null) {
            return error[0];
        }
        return files().add(file, (flags & O_CLOEXEC) != 0, access);
    }

    private static final int GRND_NONBLOCK = 0x0001;
    private static final int GRND_RANDOM = 0x0002;
    private static final int GRND_INSECURE = 0x0004;

    /** getrandom(2): fills user memory from the kernel's xorshift64* pool. */
    private static long getrandom(long buffer, long count, long flags) {
        if ((flags & ~(long) (GRND_NONBLOCK | GRND_RANDOM | GRND_INSECURE)) != 0) {
            return -EINVAL;
        }
        if (count < 0) {
            return -EINVAL;
        }
        if (count == 0) {
            return 0;
        }
        if (!userWritable(buffer, count)) {
            return -EFAULT;
        }
        byte[] chunk = new byte[(int) Math.min(count, 4096)];
        long done = 0;
        while (done < count) {
            int n = (int) Math.min(chunk.length, count - done);
            VirtualFiles.fillRandom(chunk, 0, n);
            if (!putBytes(buffer + done, chunk, 0, n)) {
                return done > 0 ? done : -EFAULT;
            }
            done += n;
        }
        return done;
    }

    /** The entry at {@code path}, or null if there's nothing there. A path through a file throws. */
    private static Fat.Entry existing(Fat fs, String path) {
        try {
            return fs.lookup(path);
        } catch (IllegalArgumentException e) {
            // Only a missing last part means the file could be made; a missing directory throws again.
            fs.lookup(parent(path));
            return null;
        }
    }

    /** The directory {@code path} is in, for an absolute path. */
    private static String parent(String path) {
        int slash = withoutSlash(path).lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    /**
     * unlink, rmdir, mkdir and rename, and their *at forms: {@code to} is rename's new path, or 0
     * for the others. A file deleted while it's open is written back if it was changed, unlike on
     * Linux, which keeps it as a file with no name until it's closed.
     */
    private static long changeTree(int fromDirectory, long fromAddress, int toDirectory, long toAddress, int flags,
            boolean make) {
        String from = userString(fromAddress);
        String to = toAddress == 0 ? null : userString(toAddress);
        if (from == null || toAddress != 0 && to == null) {
            return -EFAULT;
        }
        if (from.isEmpty() || to != null && to.isEmpty()) {
            return -ENOENT;
        }
        if (from.length() >= PATH_MAX || to != null && to.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        String fromPath = resolve(fromDirectory, from);
        if (fromPath == null) {
            return notDirectory(fromDirectory);
        }
        String toPath = to == null ? null : resolve(toDirectory, to);
        if (to != null && toPath == null) {
            return notDirectory(toDirectory);
        }
        boolean fromTmp = Tmpfs.handles(fromPath);
        boolean toTmp = toPath != null && Tmpfs.handles(toPath);
        if (fromTmp || toTmp) {
            if (toPath != null && fromTmp != toTmp) {
                return -EXDEV;
            }
            if (make) {
                return Tmpfs.mkdir(fromPath);
            }
            if (toPath != null) {
                return Tmpfs.rename(fromPath, toPath);
            }
            return Tmpfs.remove(fromPath, (flags & AT_REMOVEDIR) != 0);
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return -ENOENT;
        }
        if (fs.disk().readOnly()) {
            return -EROFS;
        }
        // mkdir -p starts at the root and carries on past EEXIST.
        if (withoutSlash(fromPath).equals("/") || toPath != null && withoutSlash(toPath).equals("/")) {
            return make ? -EEXIST : -EBUSY;
        }
        try {
            if (make) {
                fs.mkdir(fromPath);
            } else if (toPath != null) {
                fs.rename(fromPath, toPath);
            } else {
                fs.remove(fromPath, (flags & AT_REMOVEDIR) != 0);
            }
        } catch (Fat.Refused e) {
            return switch (e.why) {
                case Fat.Refused.MISSING -> -ENOENT;
                case Fat.Refused.EXISTS -> -EEXIST;
                case Fat.Refused.NOT_EMPTY -> -ENOTEMPTY;
                case Fat.Refused.IS_DIRECTORY -> -EISDIR;
                case Fat.Refused.NOT_DIRECTORY -> -ENOTDIR;
                default -> -EINVAL;
            };
        } catch (Fat.NoSpace e) {
            return -ENOSPC;
        } catch (IllegalArgumentException e) {
            return -ENOENT;
        } catch (IllegalStateException e) {
            return -EIO;
        }
        return 0;
    }

    /** Writes an empty file at {@code path}: 0, or the error Linux would give. */
    private static long create(Fat fs, String path) {
        if (fs.disk().readOnly()) {
            return -EROFS;
        }
        try {
            fs.write(path, new byte[0]);
        } catch (Fat.NoSpace e) {
            return -ENOSPC;
        } catch (IllegalArgumentException e) {
            return -EINVAL;
        }
        return 0;
    }

    /** O_CLOEXEC and O_NONBLOCK. */
    private static long pipe(long fds, long flags) {
        if ((flags & ~(long) (O_CLOEXEC | O_NONBLOCK)) != 0) {
            return -EINVAL;
        }
        if (!userWritable(fds, 8)) {
            return -EFAULT;
        }
        boolean cloexec = (flags & O_CLOEXEC) != 0;
        boolean nonBlocking = (flags & O_NONBLOCK) != 0;
        Pipe pipe = new Pipe(nonBlocking);
        FileTable table = files();
        int read = table.add(pipe.reader, cloexec, O_RDONLY);
        int write = read < 0 ? read : table.add(pipe.writer, cloexec, O_WRONLY);
        // The descriptors hold the ends now, or nothing does and the pipe goes.
        pipe.reader.release();
        pipe.writer.release();
        if (write < 0) {
            if (read >= 0) {
                table.close(read);
            }
            return write;
        }
        if (!putInt(fds, read) || !putInt(fds + 4, write)) {
            table.close(read);
            table.close(write);
            return -EFAULT;
        }
        return 0;
    }

    private static long fcntl(long fd, long command, long argument) {
        FileTable table = files();
        if (table.get(fd) == null) {
            return -EBADF;
        }
        if (command == F_GETFL) {
            return table.accessMode(fd);
        }
        if (command == F_GETFD) {
            return table.descriptorFlags(fd);
        }
        if (command == F_SETFD) {
            return table.setDescriptorFlags(fd, argument);
        }
        if (command == F_DUPFD) {
            return table.dupFrom(fd, argument, false);
        }
        if (command == F_DUPFD_CLOEXEC) {
            return table.dupFrom(fd, argument, true);
        }
        return -EINVAL;
    }

    private static long fstat(long fd, long buffer) {
        OpenFile file = files().get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!userWritable(buffer, STAT_BYTES)) {
            return -EFAULT;
        }
        return putStat(buffer, file.mode(), file.size(), file.inode());
    }

    private static long truncatePath(long pathAddress, long length) {
        String path = userString(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty()) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(AT_FDCWD, path);
        if (Tmpfs.handles(path)) {
            return Tmpfs.truncate(path, length);
        }
        return -ENOSYS;
    }

    private static long fstatfs(long fd, long buffer) {
        OpenFile file = files().get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!userWritable(buffer, STATFS_BYTES)) {
            return -EFAULT;
        }
        if (Tmpfs.owns(file)) {
            return Tmpfs.putStatfs(buffer);
        }
        if (!(file instanceof DiskFile)) {
            return -EINVAL;
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return -ENOENT;
        }
        return putStatfs(buffer, fs);
    }

    private static long statfs(long pathAddress, long buffer) {
        String path = userString(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty()) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(AT_FDCWD, path);
        if (!userWritable(buffer, STATFS_BYTES)) {
            return -EFAULT;
        }
        if (Tmpfs.handles(path)) {
            return Tmpfs.statfs(path, buffer);
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return -ENOENT;
        }
        Fat.Entry entry;
        try {
            entry = fs.lookup(path);
        } catch (IllegalArgumentException e) {
            return missing(fs, path);
        } catch (IllegalStateException e) {
            return -EIO;
        }
        if (path.endsWith("/") && !entry.directory) {
            return -ENOTDIR;
        }
        return putStatfs(buffer, fs);
    }

    /** Writes a 120-byte x86-64 struct statfs to user memory already checked writable. */
    private static long putStatfs(long buffer, Fat fs) {
        Fat.Stats stats;
        try {
            stats = fs.stats();
        } catch (IllegalStateException e) {
            return -EIO;
        }
        long[] statfs = new long[STATFS_BYTES / 8];
        statfs[0] = MSDOS_SUPER_MAGIC;              // f_type
        statfs[1] = stats.clusterSize();            // f_bsize
        statfs[2] = stats.blocks();                 // f_blocks
        statfs[3] = stats.free();                   // f_bfree
        statfs[4] = stats.free();                   // f_bavail
        statfs[8] = 255;                            // f_namelen
        statfs[9] = stats.clusterSize();            // f_frsize
        return putLongs(buffer, statfs) ? 0 : -EFAULT;
    }

    /** stat, lstat and newfstatat. There are no symlinks, so not following one changes nothing. */
    private static long stat(int directory, long pathAddress, long buffer, long flags) {
        if ((flags & ~(long) (AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) != 0) {
            return -EINVAL;
        }
        String path = userString(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty() && (flags & AT_EMPTY_PATH) != 0 && directory != AT_FDCWD) {
            return fstat(directory, buffer);
        }
        if (path.isEmpty() && (flags & AT_EMPTY_PATH) == 0) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(directory, path);
        if (path == null) {
            return notDirectory(directory);
        }
        if (!userWritable(buffer, STAT_BYTES)) {
            return -EFAULT;
        }
        if (Tmpfs.handles(path)) {
            return Tmpfs.stat(path, buffer);
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return statVirtual(path, buffer);
        }
        Fat.Entry entry;
        try {
            entry = fs.lookup(path);
        } catch (IllegalArgumentException e) {
            return statVirtual(path, buffer);
        } catch (IllegalStateException e) {
            return -EIO;
        }
        if (path.endsWith("/") && !entry.directory) {
            return -ENOTDIR;
        }
        return putStat(buffer, entry.directory ? OpenFile.MODE_DIRECTORY : OpenFile.MODE_REGULAR,
                entry.directory ? 0 : entry.size, fs.inode(entry));
    }

    private static long statVirtual(String path, long buffer) {
        return VirtualFiles.stat(path, buffer);
    }

    /**
     * Whether the path is there and the mode bits stat shows allow {@code mode}. Every process runs
     * as root, which Linux lets read and write anything, and execute what has an x bit. Writing
     * needs a disk that takes writes.
     */
    private static long access(int directory, long pathAddress, long mode, long flags) {
        if ((mode & ~7L) != 0 || (flags & ~(long) (AT_EACCESS | AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) != 0) {
            return -EINVAL;
        }
        String path = userString(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty()) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(directory, path);
        if (path == null) {
            return notDirectory(directory);
        }
        if (Tmpfs.handles(path)) {
            return Tmpfs.access(path, mode);
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            return accessVirtual(path, mode);
        }
        Fat.Entry entry;
        try {
            entry = fs.lookup(path);
        } catch (IllegalArgumentException e) {
            long virtual = accessVirtual(path, mode);
            return virtual != -ENOENT ? virtual : missing(fs, path);
        } catch (IllegalStateException e) {
            return -EIO;
        }
        if (path.endsWith("/") && !entry.directory) {
            return -ENOTDIR;
        }
        if ((mode & 2) != 0 && fs.disk().readOnly()) {
            return -EROFS;
        }
        int bits = entry.directory ? OpenFile.MODE_DIRECTORY : OpenFile.MODE_REGULAR;
        if ((mode & 1) != 0 && (bits & 0111) == 0) {
            return -EACCES;
        }
        return 0;
    }

    private static long accessVirtual(String path, long mode) {
        return VirtualFiles.access(path, mode);
    }

    /** Why {@code path} didn't resolve: ENOTDIR if a file stands where a directory should, else ENOENT. */
    private static long missing(Fat fs, String path) {
        for (int slash = path.indexOf('/', 1); slash > 0; slash = path.indexOf('/', slash + 1)) {
            try {
                if (!fs.lookup(path.substring(0, slash)).directory) {
                    return -ENOTDIR;
                }
            } catch (IllegalArgumentException e) {
                return -ENOENT;
            }
        }
        return -ENOENT;
    }

    /** A struct stat, to user memory already checked writable. Times are all 0: FAT's aren't read yet. */
    static long putStat(long buffer, int mode, long size, long inode) {
        long[] stat = new long[STAT_BYTES / 8];
        stat[1] = inode;                            // st_ino
        stat[2] = 1;                                // st_nlink
        stat[3] = mode;                             // st_mode, then st_uid 0
        stat[6] = size;                             // st_size
        stat[7] = 512;                              // st_blksize
        stat[8] = (size + 511) / 512;               // st_blocks
        return putLongs(buffer, stat) ? 0 : -EFAULT;
    }

    /** The NUL-terminated string at {@code address}, at most PATH_MAX bytes, or null if it isn't all readable. */
    private static String userString(long address) {
        StringBuilder sb = new StringBuilder();
        byte[] chunk = new byte[(int) PhysicalMemory.PAGE_SIZE];
        for (long at = address; sb.length() < PATH_MAX; ) {
            // A page at a time: the string can end before a page that isn't there.
            int n = (int) Math.min(PhysicalMemory.PAGE_SIZE - (at & (PhysicalMemory.PAGE_SIZE - 1)), PATH_MAX - sb.length());
            if (!userReadable(at, n) || Magic.copyUserMemory(Magic.addressOf(chunk) + Tib.ARRAY_DATA, at, n) != 0) {
                return null;
            }
            for (int i = 0; i < n; i++) {
                if (chunk[i] == 0) {
                    return sb.toString();
                }
                sb.append((char) (chunk[i] & 0xFF));
            }
            at += n;
        }
        return sb.toString();
    }

    /** Writes to user memory already checked writable; false if a page of it has gone since. */
    static boolean putInt(long address, int value) {
        int[] box = {value};
        return copyOut(address, Magic.addressOf(box) + Tib.ARRAY_DATA, 4);
    }

    static boolean putLongs(long address, long... values) {
        return copyOut(address, Magic.addressOf(values) + Tib.ARRAY_DATA, 8L * values.length);
    }

    static boolean putBytes(long address, byte[] bytes, long offset, long count) {
        return copyOut(address, Magic.addressOf(bytes) + Tib.ARRAY_DATA + offset, count);
    }

    /**
     * The copy stops at a copy-on-write page, since breaking one may flush TLBs and the fault
     * comes with interrupts off. So it's broken here and the copy carries on.
     */
    private static boolean copyOut(long address, long source, long bytes) {
        long stuck = -1;
        for (long done = 0; ; ) {
            long left = Magic.copyUserMemory(address + done, source + done, bytes - done);
            if (left == 0) {
                return true;
            }
            done = bytes - left;
            if (address + done == stuck || !Scheduler.addressSpace().copyOnWrite(address + done)) {
                return false;
            }
            stuck = address + done;
        }
    }

    /** Reads from user memory already checked readable; null if a page of it has gone since. */
    static byte[] getBytes(long address, int count) {
        byte[] bytes = new byte[count];
        return Magic.copyUserMemory(Magic.addressOf(bytes) + Tib.ARRAY_DATA, address, count) == 0 ? bytes : null;
    }

    /** Reads from user memory already checked readable; null if a page of it has gone since. */
    static long[] getLongs(long address, int count) {
        long[] values = new long[count];
        return Magic.copyUserMemory(Magic.addressOf(values) + Tib.ARRAY_DATA, address, 8L * count) == 0 ? values : null;
    }

    /**
     * Private anonymous memory only, placed wherever there's room (the address is a hint Linux
     * may ignore too), and zeroed a page at a time as it's touched. Every mapping is reserved
     * lazily, so MAP_NORESERVE changes nothing.
     */
    private static long mmap(long length, long prot, long flags, long fd, long offset) {
        long supported = MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE;
        if ((flags & ~supported) != 0 || (flags & (MAP_PRIVATE | MAP_ANONYMOUS)) != (MAP_PRIVATE | MAP_ANONYMOUS)
                || fd != -1 || offset != 0 || length <= 0) {
            return -EINVAL;
        }
        if ((prot & ~(long) (PROT_READ | PROT_WRITE | PROT_EXEC)) != 0 || prot == 0) {
            return -EINVAL;
        }
        long pageFlags = (prot & PROT_WRITE) != 0 ? PageTable.WRITABLE : 0;
        if ((prot & PROT_EXEC) == 0 && KernelAddressSpace.noExecuteSupported()) {
            pageFlags |= PageTable.NO_EXECUTE;
        }
        long address = Scheduler.addressSpace().map(length, pageFlags);
        return address < 0 ? -ENOMEM : address;
    }

    /** As Linux: the length rounds up to pages, and none of it has to be mapped. */
    private static long munmap(long address, long length) {
        long bytes = (length + PhysicalMemory.PAGE_SIZE - 1) & -PhysicalMemory.PAGE_SIZE;
        if ((address & (PhysicalMemory.PAGE_SIZE - 1)) != 0 || length <= 0 || bytes <= 0 || address < 0
                || bytes > AddressSpace.END - address) {
            return -EINVAL;
        }
        Scheduler.addressSpace().unmap(address, bytes);
        return 0;
    }

    static boolean userReadable(long address, long length) {
        return userAccessible(address, length, PageTable.USER);
    }

    static boolean userWritable(long address, long length) {
        return userAccessible(address, length, PageTable.USER | PageTable.WRITABLE);
    }

    /**
     * Whether every page of [address, address + length) is mapped in this thread's process with
     * {@code flags}. A copy-on-write page counts as writable: copyOut breaks the copy.
     */
    private static boolean userAccessible(long address, long length, long flags) {
        if (address < 0 || length < 0 || length > AddressSpace.END - address) {
            return false;
        }
        AddressSpace space = Scheduler.addressSpace();
        PageTable table = space.table();
        long end = address + length;
        for (long page = address & -PhysicalMemory.PAGE_SIZE; page < end; page += PhysicalMemory.PAGE_SIZE) {
            // Reserved and never touched counts: on Linux the copy's own fault would page it in.
            if ((table.flags(page) & PageTable.USER) == 0) {
                space.pageIn(page);
            }
            long has = table.flags(page);
            if ((has & PageTable.COPY_ON_WRITE) != 0) {
                has |= PageTable.WRITABLE;
            }
            if ((has & flags) != flags) {
                return false;
            }
        }
        return true;
    }
    private static long getcwd(long buffer, long size) {
        Process self = Process.current();
        String cwd = self == null ? "/" : self.workingDirectory;
        // A char per byte, as userString read the path in.
        byte[] bytes = new byte[cwd.length() + 1];
        for (int i = 0; i < cwd.length(); i++) {
            bytes[i] = (byte) cwd.charAt(i);
        }
        if (size < bytes.length) {
            return -ERANGE;
        }
        if (!userWritable(buffer, bytes.length)) {
            return -EFAULT;
        }
        return putBytes(buffer, bytes, 0, bytes.length) ? bytes.length : -EFAULT;
    }

    private static long chdir(long pathAddress) {
        Process self = Process.current();
        String path = userString(pathAddress);
        if (self == null) {
            return -ENOSYS;
        }
        if (path == null) {
            return -EFAULT;
        }
        if (path.isEmpty()) {
            return -ENOENT;
        }
        if (path.length() >= PATH_MAX) {
            return -ENAMETOOLONG;
        }
        path = resolve(AT_FDCWD, path);
        if (Tmpfs.handles(path)) {
            long err = Tmpfs.checkChdir(path);
            if (err != 0) {
                return err;
            }
            self.workingDirectory = withoutSlash(path);
            return 0;
        }
        Fat fs = Fat.mounted();
        if (fs == null) {
            if (VirtualFiles.isDirectory(withoutSlash(path))) {
                self.workingDirectory = withoutSlash(path);
                return 0;
            }
            return -ENOENT;
        }
        try {
            if (!fs.lookup(path).directory) {
                return -ENOTDIR;
            }
        } catch (IllegalArgumentException e) {
            if (VirtualFiles.isDirectory(withoutSlash(path))) {
                self.workingDirectory = withoutSlash(path);
                return 0;
            }
            return -ENOENT;
        } catch (IllegalStateException e) {
            return -EIO;
        }
        self.workingDirectory = withoutSlash(path);
        return 0;
    }

    private static long fchdir(long fd) {
        Process self = Process.current();
        if (self == null) {
            return -ENOSYS;
        }
        OpenFile file = files().get(fd);
        String dir = file == null ? null : file.directoryPath();
        if (dir == null) {
            return file == null ? -EBADF : -ENOTDIR;
        }
        self.workingDirectory = dir;
        return 0;
    }

    /**
     * {@code path} from the root, with "." and ".." worked out: relative to the working directory, or
     * to the directory open on {@code directory} unless that's AT_FDCWD. Null if it's neither.
     */
    private static String resolve(int directory, String path) {
        String base;
        if (path.startsWith("/")) {
            base = "";
        } else if (directory == AT_FDCWD) {
            Process self = Process.current();
            base = self == null ? "/" : self.workingDirectory;
        } else {
            OpenFile f = files().get(directory);
            String dir = f == null ? null : f.directoryPath();
            if (dir == null) {
                return null;
            }
            base = dir;
        }
        return normalize(base + "/" + path);
    }

    private static String withoutSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static long notDirectory(int directory) {
        return files().get(directory) == null ? -EBADF : -ENOTDIR;
    }

    /**
     * Without symlinks, ".." can be taken lexically, as the parent of whatever came before it. Unlike
     * Linux, that lets a missing directory before a ".." go unnoticed. A trailing slash is kept,
     * since it means the path has to be a directory.
     */
    static String normalize(String path) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String part = path.substring(start, i);
                if (part.equals("..")) {
                    if (!parts.isEmpty()) {
                        parts.remove(parts.size() - 1);
                    }
                } else if (!part.isEmpty() && !part.equals(".")) {
                    parts.add(part);
                }
                start = i + 1;
            }
        }
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            out.append('/').append(part);
        }
        if (parts.isEmpty() || path.endsWith("/")) {
            out.append('/');
        }
        return out.toString();
    }

    private static final int UTSNAME_FIELD_BYTES = 65;
    private static final int UTSNAME_BYTES = 6 * UTSNAME_FIELD_BYTES;

    /**
     * Writes the six fields of the x86-64 struct utsname.
     * Validates the entire output buffer before writing anything.
     */
    private static long uname(long buffer) {
        if (!userWritable(buffer, UTSNAME_BYTES)) {
            return -EFAULT;
        }

        byte[] utsname = new byte[UTSNAME_BYTES];
        String[] fields = {"Duke", "duke", "0.8", "duke", "x86_64", "(none)"};
        for (int f = 0; f < fields.length; f++) {
            // Each field NUL-terminated and zero-padded, which the zeroed array already is.
            for (int i = 0; i < fields[f].length(); i++) {
                utsname[f * UTSNAME_FIELD_BYTES + i] = (byte) fields[f].charAt(i);
            }
        }
        return putBytes(buffer, utsname, 0, UTSNAME_BYTES) ? 0 : -EFAULT;
    }

    private static long clockGettime(long clockId, long address) {
        if (clockId != CLOCK_MONOTONIC) {
            return -EINVAL;
        }
        if (!userWritable(address, 16)) {
            return -EFAULT;
        }

        long millis = Timer.uptimeMillis();
        return putLongs(address, millis / 1000, (millis % 1000) * NANOS_PER_MILLISECOND) ? 0 : -EFAULT;
    }

    private static long nanosleep(long request, long remaining) {
        long[] timespec = userReadable(request, 16) ? getLongs(request, 2) : null;
        if (timespec == null) {
            return -EFAULT;
        }

        long seconds = timespec[0];
        long nanos = timespec[1];

        if (seconds < 0 || nanos < 0 || nanos >= NANOS_PER_SECOND) {
            return -EINVAL;
        }

        // Avoid overflow when converting the requested duration to nanoseconds.
        if (seconds > (Long.MAX_VALUE - nanos) / NANOS_PER_SECOND) {
            return -EINVAL;
        }
        long durationNanos = seconds * NANOS_PER_SECOND + nanos;
        if (durationNanos == 0) {
            return 0;
        }

        long endNanos = HpetClock.nanos() + durationNanos;
        long totalMillis = durationNanos / NANOS_PER_MILLISECOND + 1000 / Timer.HZ;
        long deadlineMillis = Timer.uptimeMillis() + totalMillis;
        while (true) {
            if (Process.interruptedHere()) {
                if (remaining != 0) {
                    long remNanos = Math.max(0L, endNanos - HpetClock.nanos());
                    if (!userWritable(remaining, 16)
                            || !putLongs(remaining, remNanos / NANOS_PER_SECOND, remNanos % NANOS_PER_SECOND)) {
                        return -EFAULT;
                    }
                }
                return -EINTR;
            }
            long leftMillis = deadlineMillis - Timer.uptimeMillis();
            if (leftMillis <= 0) {
                return 0;
            }
            Scheduler.sleep(Math.min(leftMillis, 10));
        }
    }

}
