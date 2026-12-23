package duke.kernel.user;

import duke.kernel.fs.Fat;
import java.util.Arrays;
import java.util.List;

/**
 * A file or directory on the FAT disk. Files are read whole when they're opened, so reads and
 * writes work on a copy in memory, which goes back to the disk when the last descriptor closes
 * or on fsync. Two separate opens of one file each have their own copy, and the last to close
 * wins. A directory is listed when it's opened, and its position counts entries.
 */
final class DiskFile extends OpenFile {

    private static final int DT_DIR = 4;
    private static final int DT_REG = 8;
    /** d_ino, d_off, d_reclen and d_type, before the name. */
    private static final int DIRENT_HEADER = 19;

    private byte[] contents;
    private int length;
    /** A directory's, from the root with no "." or "..", for fchdir and the *at calls; null for a file. */
    final String path;
    /** Where a file written through this goes back to; null if it can't be written. */
    private final String filePath;
    private final boolean readable;
    private final boolean append;
    private final List<Fat.Entry> listing;
    private final long inode;
    private long position;
    private boolean dirty;
    private int references;

    DiskFile(byte[] contents, String path, List<Fat.Entry> listing, long inode) {
        this(contents, path, listing, inode, null, true, false);
    }

    DiskFile(byte[] contents, String path, List<Fat.Entry> listing, long inode, String filePath, boolean readable,
            boolean append) {
        this.contents = contents;
        this.length = contents == null ? 0 : contents.length;
        this.path = path;
        this.listing = listing;
        this.inode = inode;
        this.filePath = filePath;
        this.readable = readable;
        this.append = append;
    }

    @Override
    synchronized long read(long buffer, long count) {
        if (listing != null) {
            return -SystemCalls.EISDIR;
        }
        if (!readable) {
            return -SystemCalls.EBADF;
        }
        long n = Math.max(0, Math.min(count, length - position));
        if (n > 0) {
            if (!SystemCalls.putBytes(buffer, contents, position, n)) {
                return -SystemCalls.EFAULT;
            }
            position += n;
        }
        return n;
    }

    @Override
    synchronized long write(long buffer, long count) {
        if (filePath == null) {
            return -SystemCalls.EBADF;
        }
        if (append) {
            position = length;
        }
        long end = position + count;
        // A FAT file's size is 32 bits, and this copy is one array.
        if (end > Integer.MAX_VALUE - 16) {
            return -SystemCalls.EFBIG;
        }
        byte[] bytes = SystemCalls.getBytes(buffer, (int) count);
        if (bytes == null) {
            return -SystemCalls.EFAULT;
        }
        if (end > contents.length) {
            contents = Arrays.copyOf(contents, (int) Math.max(end, Math.min(2L * contents.length, Integer.MAX_VALUE - 16)));
        }
        System.arraycopy(bytes, 0, contents, (int) position, (int) count);
        position = end;
        length = (int) Math.max(length, end);
        dirty = true;
        return count;
    }

    /** Writes what's changed back to the disk. */
    @Override
    synchronized long sync() {
        if (!dirty) {
            return 0;
        }
        try {
            Fat.mounted().write(filePath, Arrays.copyOf(contents, length));
        } catch (Fat.NoSpace e) {
            return -SystemCalls.ENOSPC;
        } catch (IllegalArgumentException e) {
            return -SystemCalls.ENOENT;
        } catch (IllegalStateException e) {
            return -SystemCalls.EIO;
        }
        dirty = false;
        return 0;
    }

    @Override
    synchronized void retain() {
        references++;
    }

    /** The last descriptor closing writes the file back. close can't report a failure, so fsync is how to see one. */
    @Override
    synchronized void release() {
        if (--references == 0) {
            sync();
        }
    }

    /** A directory takes SEEK_SET to a d_off it handed out, which is how rewinddir and seekdir work. */
    @Override
    synchronized long seek(long offset, int whence) {
        if (listing != null) {
            if (whence != SEEK_SET || offset < 0) {
                return -SystemCalls.EINVAL;
            }
            position = offset;
            return offset;
        }
        long base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? position : whence == SEEK_END ? size() : -1;
        if (base < 0) {
            return -SystemCalls.EINVAL;
        }
        long target = base + offset;
        if (target < 0) {
            return -SystemCalls.EINVAL;
        }
        position = target;
        return target;
    }

    @Override
    String directoryPath() {
        return path;
    }

    @Override
    int mode() {
        return listing != null ? MODE_DIRECTORY : MODE_REGULAR;
    }

    @Override
    long size() {
        return length;
    }

    @Override
    long inode() {
        return inode;
    }

    @Override
    synchronized long getdents(long buffer, long count) {
        if (listing == null) {
            return -SystemCalls.ENOTDIR;
        }
        Fat fs = Fat.mounted();
        byte[] out = new byte[(int) Math.min(count, 1 << 16)];
        int n = 0;
        for (; position < listing.size(); position++) {
            Fat.Entry e = listing.get((int) position);
            byte[] name = utf8(e.name);
            int length = (DIRENT_HEADER + name.length + 1 + 7) & ~7;
            if (n + length > out.length) {
                if (n == 0) {
                    return -SystemCalls.EINVAL;
                }
                break;
            }
            putLong(out, n, fs.inode(e));
            putLong(out, n + 8, position + 1);
            out[n + 16] = (byte) length;
            out[n + 17] = (byte) (length >> 8);
            out[n + 18] = (byte) (e.directory ? DT_DIR : DT_REG);
            System.arraycopy(name, 0, out, n + DIRENT_HEADER, name.length);
            n += length;
        }
        return SystemCalls.putBytes(buffer, out, 0, n) ? n : -SystemCalls.EFAULT;
    }

    private static void putLong(byte[] out, int at, long value) {
        for (int i = 0; i < 8; i++) {
            out[at + i] = (byte) (value >>> 8 * i);
        }
    }

    /** Strings are Latin-1, so a char is one byte of UTF-8 or two. */
    private static byte[] utf8(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            n += s.charAt(i) < 0x80 ? 1 : 2;
        }
        byte[] out = new byte[n];
        int at = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                out[at++] = (byte) c;
            } else {
                out[at++] = (byte) (0xC0 | c >> 6);
                out[at++] = (byte) (0x80 | c & 0x3F);
            }
        }
        return out;
    }
}
