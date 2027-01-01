package duke.kernel.user;

import duke.kernel.fs.Fat;
import java.util.List;

/**
 * What a file descriptor refers to: the console, a file or directory on the FAT disk, or one end
 * of a pipe. Several descriptors can refer to the same one, in one process or across a fork, and
 * {@link FileTable} tells it as each starts and stops doing so.
 */
abstract class OpenFile {

    static final int SEEK_SET = 0;
    static final int SEEK_CUR = 1;
    static final int SEEK_END = 2;

    static final int POLLIN = 0x0001;
    static final int POLLOUT = 0x0004;
    static final int POLLERR = 0x0008;
    static final int POLLHUP = 0x0010;
    static final int POLLNVAL = 0x0020;

    // st_mode's file types, with the bits Linux's vfat shows by default: 0777 less a umask of 022.
    static final int MODE_REGULAR = 0100755;
    static final int MODE_DIRECTORY = 0040755;
    static final int MODE_CHARACTER = 0020620;
    static final int MODE_FIFO = 0010600;

    /** The keyboard and screen: one, shared by every process and the shell. */
    static final OpenFile CONSOLE = new Terminal();

    static OpenFile file(byte[] contents, long inode) {
        return new DiskFile(contents, null, null, inode);
    }

    /** {@code path} is where writes go back to, or null if this open can't write. */
    static OpenFile file(byte[] contents, long inode, String path, boolean readable, boolean append) {
        return new DiskFile(contents, null, null, inode, path, readable, append);
    }

    static OpenFile directory(String path, List<Fat.Entry> listing, long inode) {
        return new DiskFile(null, path, listing, inode);
    }

    /** Copies up to {@code count} bytes into user memory at {@code buffer}, already checked writable. */
    abstract long read(long buffer, long count);

    /** From user memory at {@code buffer}, already checked readable. */
    abstract long write(long buffer, long count);

    long seek(long offset, int whence) {
        return -SystemCalls.ESPIPE;
    }

    abstract int mode();

    long size() {
        return 0;
    }

    long inode() {
        return 0;
    }

    /** fsync and fdatasync: only disk/tmpfs files have anything to write back. */
    long sync() {
        return -SystemCalls.EINVAL;
    }

    /** ftruncate(2): supported on writable tmpfs files. */
    long truncate(long length) {
        return -SystemCalls.EINVAL;
    }

    /** Only the console is a terminal. */
    long ioctl(long request, long argument) {
        return -SystemCalls.ENOTTY;
    }

    /** linux_dirent64 records into user memory at {@code buffer}, already checked writable. */
    long getdents(long buffer, long count) {
        return -SystemCalls.ENOTDIR;
    }

    /** Canonical directory path if this descriptor refers to a directory, else null. */
    String directoryPath() {
        return null;
    }

    /** Subset of {@code events} (plus POLLHUP/POLLERR) currently ready for poll(2). */
    int pollEvents(int events) {
        return events & (POLLIN | POLLOUT);
    }

    /** One more descriptor refers to this. */
    void retain() {
    }

    /** One fewer descriptor refers to this. */
    void release() {
    }
}
