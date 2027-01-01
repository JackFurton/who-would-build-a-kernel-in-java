package duke.kernel.user;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory POSIX filesystem mounted at {@code /tmp}. Writable even when the FAT disk is mounted
 * read-only (or absent), with a 16 MiB total capacity cap so ring-3 scratch writes cannot exhaust
 * the kernel heap. Unlinked open files stay alive until their last descriptor closes, and multiple
 * opens of the same file share live contents.
 */
public final class Tmpfs {

    /** Linux TMPFS_MAGIC for statfs(2) / fstatfs(2). */
    public static final long TMPFS_MAGIC = 0x0102_1994L;
    static final long BLOCK_SIZE = 4096;
    static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024;

    private static final int DT_DIR = 4;
    private static final int DT_REG = 8;
    private static final int DIRENT_HEADER = 19;
    private static final int NAME_MAX = 255;
    private static final byte[] EMPTY = new byte[0];

    // Synthetic inodes below VirtualFiles (0x7FFF_xxxx) and well above FAT's 32-bit cluster inodes.
    private static final long INO_ROOT = 0x7FFE_0001L;

    private static final Object LOCK = new Object();
    private static long nextInode = INO_ROOT + 1;
    private static long totalBytes;

    private abstract static class Node {
        final long inode;

        Node(long inode) {
            this.inode = inode;
        }
    }

    private static final class DirNode extends Node {
        DirNode parent;
        final Map<String, Node> entries = new LinkedHashMap<>();

        DirNode(long inode, DirNode parent) {
            super(inode);
            this.parent = parent;
        }
    }

    private static final class FileNode extends Node {
        byte[] data = EMPTY;
        int length;
        int links = 1;
        int opens;

        FileNode(long inode) {
            super(inode);
        }
    }

    private static final DirNode ROOT = new DirNode(INO_ROOT, null);

    private Tmpfs() {
    }

    /** True if normalized absolute {@code path} lives at {@code /tmp} or underneath it. */
    public static boolean handles(String path) {
        return path != null && (path.equals("/tmp") || path.startsWith("/tmp/"));
    }

    /** True if {@code file} is an open descriptor on tmpfs (for fstatfs). */
    static boolean owns(OpenFile file) {
        return file instanceof TmpFile || file instanceof TmpDir;
    }

    private static String stripSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /** Splits a path under {@code /tmp} into component names, returning empty array for {@code /tmp}. */
    private static String[] splitComponents(String path) {
        String clean = stripSlash(path);
        if (clean.equals("/tmp")) {
            return new String[0];
        }
        String rel = clean.substring(5); // after "/tmp/"
        if (rel.isEmpty()) {
            return new String[0];
        }
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= rel.length(); i++) {
            if (i == rel.length() || rel.charAt(i) == '/') {
                if (i > start) {
                    parts.add(rel.substring(start, i));
                }
                start = i + 1;
            }
        }
        String[] result = new String[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            result[i] = parts.get(i);
        }
        return result;
    }

    private record Lookup(DirNode parent, String name, Node node, int error) {}

    /** Resolves {@code path} under {@code LOCK}. */
    private static Lookup lookupLocked(String path) {
        String[] parts = splitComponents(path);
        if (parts.length == 0) {
            return new Lookup(null, "", ROOT, 0);
        }
        DirNode dir = ROOT;
        for (int i = 0; i < parts.length - 1; i++) {
            String part = parts[i];
            if (part.length() > NAME_MAX) {
                return new Lookup(null, null, null, -SystemCalls.ENAMETOOLONG);
            }
            Node next = dir.entries.get(part);
            if (next == null) {
                return new Lookup(null, null, null, -SystemCalls.ENOENT);
            }
            if (!(next instanceof DirNode d)) {
                return new Lookup(null, null, null, -SystemCalls.ENOTDIR);
            }
            dir = d;
        }
        String leaf = parts[parts.length - 1];
        if (leaf.length() > NAME_MAX) {
            return new Lookup(null, null, null, -SystemCalls.ENAMETOOLONG);
        }
        return new Lookup(dir, leaf, dir.entries.get(leaf), 0);
    }

    private static void reclaimLocked(FileNode file) {
        if (file.links == 0 && file.opens == 0) {
            totalBytes -= file.length;
            file.data = EMPTY;
            file.length = 0;
        }
    }

    private static long truncateLocked(FileNode file, long newLen) {
        if (newLen < 0) {
            return -SystemCalls.EINVAL;
        }
        if (newLen > MAX_TOTAL_BYTES) {
            return -SystemCalls.EFBIG;
        }
        int target = (int) newLen;
        long delta = target - (long) file.length;
        if (delta > 0 && totalBytes + delta > MAX_TOTAL_BYTES) {
            return -SystemCalls.ENOSPC;
        }
        if (target > file.data.length) {
            file.data = Arrays.copyOf(file.data, growCapacity(file.data.length, target));
        } else if (target < file.length) {
            if (target == 0) {
                file.data = EMPTY;
            } else {
                for (int i = target; i < file.length; i++) {
                    file.data[i] = 0;
                }
                if (file.data.length > 4096 && target * 4 < file.data.length) {
                    file.data = Arrays.copyOf(file.data, target);
                }
            }
        }
        file.length = target;
        totalBytes += delta;
        return 0;
    }

    private static int growCapacity(int current, int needed) {
        long cap = Math.max(64L, current);
        while (cap < needed) {
            cap = Math.min(cap * 2, MAX_TOTAL_BYTES);
        }
        return (int) Math.max(cap, needed);
    }

    // ── Syscall entry points ──────────────────────────────────────────────────

    /**
     * Opens a tmpfs file or directory, returning an {@link OpenFile} with one caller-owned
     * reference (to be released after adding to {@link FileTable}), or null with negated errno in
     * {@code error[0]}.
     */
    static OpenFile open(String path, long flags, int access, boolean writing, int[] error) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        String clean = stripSlash(path);
        boolean create = (flags & SystemCalls.O_CREAT) != 0;
        boolean excl = (flags & SystemCalls.O_EXCL) != 0;
        boolean trunc = (flags & SystemCalls.O_TRUNC) != 0;
        boolean wantDir = (flags & SystemCalls.O_DIRECTORY) != 0;
        boolean append = (flags & SystemCalls.O_APPEND) != 0;

        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                error[0] = lu.error;
                return null;
            }
            Node node = lu.node;
            if (node != null && create && excl) {
                error[0] = -SystemCalls.EEXIST;
                return null;
            }
            if (node instanceof DirNode dir) {
                if (writing || (create && !trailingSlash)) {
                    error[0] = -SystemCalls.EISDIR;
                    return null;
                }
                return new TmpDir(clean, snapshotDirLocked(dir), dir.inode);
            }
            if (wantDir) {
                error[0] = node == null ? -SystemCalls.ENOENT : -SystemCalls.ENOTDIR;
                return null;
            }
            if (node == null) {
                if (!create) {
                    error[0] = -SystemCalls.ENOENT;
                    return null;
                }
                if (trailingSlash) {
                    error[0] = -SystemCalls.EISDIR;
                    return null;
                }
                FileNode created = new FileNode(nextInode++);
                lu.parent.entries.put(lu.name, created);
                created.opens++;
                return new TmpFile(created, access != SystemCalls.O_WRONLY, writing, append);
            }
            if (trailingSlash) {
                error[0] = -SystemCalls.ENOTDIR;
                return null;
            }
            FileNode file = (FileNode) node;
            if (writing && trunc) {
                long r = truncateLocked(file, 0);
                if (r < 0) {
                    error[0] = (int) r;
                    return null;
                }
            }
            file.opens++;
            return new TmpFile(file, access != SystemCalls.O_WRONLY, writing, append);
        }
    }

    static long stat(String path, long buffer) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        int mode;
        long size;
        long inode;
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (trailingSlash && !(lu.node instanceof DirNode)) {
                return -SystemCalls.ENOTDIR;
            }
            if (lu.node instanceof DirNode) {
                mode = OpenFile.MODE_DIRECTORY;
                size = 0;
            } else {
                mode = OpenFile.MODE_REGULAR;
                size = ((FileNode) lu.node).length;
            }
            inode = lu.node.inode;
        }
        return SystemCalls.putStat(buffer, mode, size, inode);
    }

    static long access(String path, long mode) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (trailingSlash && !(lu.node instanceof DirNode)) {
                return -SystemCalls.ENOTDIR;
            }
            int bits = lu.node instanceof DirNode ? OpenFile.MODE_DIRECTORY : OpenFile.MODE_REGULAR;
            if ((mode & 1) != 0 && (bits & 0111) == 0) {
                return -SystemCalls.EACCES;
            }
            return 0;
        }
    }

    static boolean isDirectory(String path) {
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            return lu.error == 0 && lu.node instanceof DirNode;
        }
    }

    static long checkChdir(String path) {
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            return lu.node instanceof DirNode ? 0 : -SystemCalls.ENOTDIR;
        }
    }

    static long mkdir(String path) {
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node != null) {
                return -SystemCalls.EEXIST;
            }
            DirNode dir = new DirNode(nextInode++, lu.parent);
            lu.parent.entries.put(lu.name, dir);
            return 0;
        }
    }

    static long remove(String path, boolean removeDir) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (lu.node == ROOT) {
                return removeDir ? -SystemCalls.EBUSY : -SystemCalls.EISDIR;
            }
            if (removeDir) {
                if (!(lu.node instanceof DirNode dir)) {
                    return -SystemCalls.ENOTDIR;
                }
                if (!dir.entries.isEmpty()) {
                    return -SystemCalls.ENOTEMPTY;
                }
                lu.parent.entries.remove(lu.name);
                dir.parent = null;
                return 0;
            }
            if (lu.node instanceof DirNode) {
                return -SystemCalls.EISDIR;
            }
            if (trailingSlash) {
                return -SystemCalls.ENOTDIR;
            }
            lu.parent.entries.remove(lu.name);
            FileNode file = (FileNode) lu.node;
            file.links--;
            reclaimLocked(file);
            return 0;
        }
    }

    static long rename(String fromPath, String toPath) {
        boolean fromSlash = fromPath.length() > 1 && fromPath.endsWith("/");
        boolean toSlash = toPath.length() > 1 && toPath.endsWith("/");
        synchronized (LOCK) {
            Lookup from = lookupLocked(fromPath);
            if (from.error != 0) {
                return from.error;
            }
            if (from.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (fromSlash && !(from.node instanceof DirNode)) {
                return -SystemCalls.ENOTDIR;
            }
            Lookup to = lookupLocked(toPath);
            if (to.error != 0) {
                return to.error;
            }
            if (from.node == ROOT || to.node == ROOT) {
                return -SystemCalls.EBUSY;
            }
            if (from.node == to.node) {
                if (toSlash && !(from.node instanceof DirNode)) {
                    return -SystemCalls.ENOTDIR;
                }
                return 0;
            }
            if (from.node instanceof DirNode fromDir) {
                // Prevent moving a directory into its own subtree.
                for (DirNode cur = to.parent; cur != null; cur = cur.parent) {
                    if (cur == fromDir) {
                        return -SystemCalls.EINVAL;
                    }
                }
                if (to.node != null) {
                    if (!(to.node instanceof DirNode toDir)) {
                        return -SystemCalls.ENOTDIR;
                    }
                    if (!toDir.entries.isEmpty()) {
                        return -SystemCalls.ENOTEMPTY;
                    }
                    toDir.parent = null;
                }
                from.parent.entries.remove(from.name);
                to.parent.entries.put(to.name, fromDir);
                fromDir.parent = to.parent;
                return 0;
            }
            if (toSlash) {
                return -SystemCalls.ENOTDIR;
            }
            if (to.node instanceof DirNode) {
                return -SystemCalls.EISDIR;
            }
            if (to.node instanceof FileNode replaced) {
                replaced.links--;
                reclaimLocked(replaced);
            }
            from.parent.entries.remove(from.name);
            to.parent.entries.put(to.name, from.node);
            return 0;
        }
    }

    static long truncate(String path, long length) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (lu.node instanceof DirNode) {
                return -SystemCalls.EISDIR;
            }
            if (trailingSlash) {
                return -SystemCalls.ENOTDIR;
            }
            return truncateLocked((FileNode) lu.node, length);
        }
    }

    static long statfs(String path, long buffer) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0) {
                return lu.error;
            }
            if (lu.node == null) {
                return -SystemCalls.ENOENT;
            }
            if (trailingSlash && !(lu.node instanceof DirNode)) {
                return -SystemCalls.ENOTDIR;
            }
        }
        return putStatfs(buffer);
    }

    static long putStatfs(long buffer) {
        long used;
        synchronized (LOCK) {
            used = totalBytes;
        }
        long blocks = MAX_TOTAL_BYTES / BLOCK_SIZE;
        long usedBlocks = (used + BLOCK_SIZE - 1) / BLOCK_SIZE;
        long freeBlocks = Math.max(0, blocks - usedBlocks);
        long[] statfs = new long[SystemCalls.STATFS_BYTES / 8];
        statfs[0] = TMPFS_MAGIC;        // f_type
        statfs[1] = BLOCK_SIZE;         // f_bsize
        statfs[2] = blocks;             // f_blocks
        statfs[3] = freeBlocks;         // f_bfree
        statfs[4] = freeBlocks;         // f_bavail
        statfs[8] = NAME_MAX;           // f_namelen
        statfs[9] = BLOCK_SIZE;         // f_frsize
        return SystemCalls.putLongs(buffer, statfs) ? 0 : -SystemCalls.EFAULT;
    }

    /** Reads a tmpfs regular file for execve or shell commands; returns null if missing. */
    public static byte[] readFile(String path) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error != 0 || lu.node == null) {
                return null;
            }
            if (lu.node instanceof DirNode) {
                throw new IllegalArgumentException(path + " is a directory");
            }
            if (trailingSlash) {
                throw new IllegalArgumentException(path + " is not a directory");
            }
            FileNode file = (FileNode) lu.node;
            return Arrays.copyOf(file.data, file.length);
        }
    }

    /** Formatted directory listing for shell {@code ls}, matching FAT's format. */
    public static List<String> listFormatted(String path) {
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error == -SystemCalls.ENOTDIR) {
                throw new IllegalArgumentException(path + " is not a directory");
            }
            if (lu.error != 0 || lu.node == null) {
                throw new IllegalArgumentException("no such file or directory: " + path);
            }
            if (!(lu.node instanceof DirNode dir)) {
                throw new IllegalArgumentException(path + " is not a directory");
            }
            List<String> lines = new ArrayList<>(dir.entries.size());
            for (Map.Entry<String, Node> e : dir.entries.entrySet()) {
                if (e.getValue() instanceof DirNode) {
                    lines.add(e.getKey() + "/");
                } else {
                    lines.add(e.getKey() + "  " + ((FileNode) e.getValue()).length);
                }
            }
            return lines;
        }
    }

    /** Creates an empty file in {@code /tmp} for shell {@code touch}, leaving an existing file untouched. */
    public static void touch(String path) {
        boolean trailingSlash = path.length() > 1 && path.endsWith("/");
        synchronized (LOCK) {
            Lookup lu = lookupLocked(path);
            if (lu.error == -SystemCalls.ENOTDIR) {
                throw new IllegalArgumentException(path + " is not a directory");
            }
            if (lu.error != 0) {
                throw new IllegalArgumentException("no such directory: " + path);
            }
            if (lu.node instanceof DirNode) {
                throw new IllegalArgumentException(path + " is a directory");
            }
            if (trailingSlash) {
                throw new IllegalArgumentException(path + " is a directory");
            }
            if (lu.node == null) {
                lu.parent.entries.put(lu.name, new FileNode(nextInode++));
            }
        }
    }

    // ── OpenFile implementations ──────────────────────────────────────────────

    private record DirEntry(String name, long inode, int type) {}

    private static List<DirEntry> snapshotDirLocked(DirNode dir) {
        List<DirEntry> list = new ArrayList<>(dir.entries.size() + 2);
        list.add(new DirEntry(".", dir.inode, DT_DIR));
        list.add(new DirEntry("..", dir.parent == null ? 1L : dir.parent.inode, DT_DIR));
        for (Map.Entry<String, Node> e : dir.entries.entrySet()) {
            Node child = e.getValue();
            list.add(new DirEntry(e.getKey(), child.inode, child instanceof DirNode ? DT_DIR : DT_REG));
        }
        return list;
    }

    private static final class TmpFile extends OpenFile {
        private final FileNode node;
        private final boolean readable;
        private final boolean writable;
        private final boolean append;
        private long position;
        private int refs = 1; // caller holds one ref until released after FileTable.add

        TmpFile(FileNode node, boolean readable, boolean writable, boolean append) {
            this.node = node;
            this.readable = readable;
            this.writable = writable;
            this.append = append;
        }

        @Override
        long read(long buffer, long count) {
            if (!readable) {
                return -SystemCalls.EBADF;
            }
            byte[] slice;
            synchronized (LOCK) {
                long avail = node.length - position;
                if (avail <= 0 || count <= 0) {
                    return 0;
                }
                int n = (int) Math.min(count, avail);
                slice = new byte[n];
                System.arraycopy(node.data, (int) position, slice, 0, n);
                position += n;
            }
            return SystemCalls.putBytes(buffer, slice, 0, slice.length) ? slice.length : -SystemCalls.EFAULT;
        }

        @Override
        long write(long buffer, long count) {
            if (!writable) {
                return -SystemCalls.EBADF;
            }
            if (count == 0) {
                return 0;
            }
            if (count > MAX_TOTAL_BYTES) {
                return -SystemCalls.EFBIG;
            }
            byte[] bytes = SystemCalls.getBytes(buffer, (int) count);
            if (bytes == null) {
                return -SystemCalls.EFAULT;
            }
            synchronized (LOCK) {
                if (append) {
                    position = node.length;
                }
                long end = position + count;
                if (end > MAX_TOTAL_BYTES) {
                    return -SystemCalls.EFBIG;
                }
                int newLen = Math.max(node.length, (int) end);
                long delta = newLen - (long) node.length;
                if (delta > 0 && totalBytes + delta > MAX_TOTAL_BYTES) {
                    return -SystemCalls.ENOSPC;
                }
                if (newLen > node.data.length) {
                    node.data = Arrays.copyOf(node.data, growCapacity(node.data.length, newLen));
                }
                System.arraycopy(bytes, 0, node.data, (int) position, (int) count);
                position = end;
                node.length = newLen;
                totalBytes += delta;
                return count;
            }
        }

        @Override
        long seek(long offset, int whence) {
            synchronized (LOCK) {
                long base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? position : whence == SEEK_END ? node.length : -1;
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
        }

        @Override
        long truncate(long length) {
            if (!writable) {
                return -SystemCalls.EINVAL;
            }
            synchronized (LOCK) {
                return truncateLocked(node, length);
            }
        }

        @Override
        long sync() {
            return 0;
        }

        @Override
        int mode() {
            return MODE_REGULAR;
        }

        @Override
        long size() {
            synchronized (LOCK) {
                return node.length;
            }
        }

        @Override
        long inode() {
            return node.inode;
        }

        @Override
        void retain() {
            synchronized (LOCK) {
                refs++;
            }
        }

        @Override
        void release() {
            synchronized (LOCK) {
                if (--refs == 0) {
                    node.opens--;
                    reclaimLocked(node);
                }
            }
        }
    }

    private static final class TmpDir extends OpenFile {
        private final String path;
        private final List<DirEntry> entries;
        private final long inode;
        private int position;

        TmpDir(String path, List<DirEntry> entries, long inode) {
            this.path = path;
            this.entries = entries;
            this.inode = inode;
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
            position = (int) Math.min(offset, entries.size());
            return offset;
        }

        @Override
        String directoryPath() {
            return path;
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
        long sync() {
            return 0;
        }

        @Override
        synchronized long getdents(long buffer, long count) {
            byte[] out = new byte[(int) Math.min(count, 1 << 16)];
            int n = 0;
            for (; position < entries.size(); position++) {
                DirEntry e = entries.get(position);
                byte[] name = utf8(e.name);
                int reclen = (DIRENT_HEADER + name.length + 1 + 7) & ~7;
                if (n + reclen > out.length) {
                    if (n == 0) {
                        return -SystemCalls.EINVAL;
                    }
                    break;
                }
                putLong(out, n, e.inode);
                putLong(out, n + 8, position + 1);
                out[n + 16] = (byte) reclen;
                out[n + 17] = (byte) (reclen >> 8);
                out[n + 18] = (byte) e.type;
                System.arraycopy(name, 0, out, n + DIRENT_HEADER, name.length);
                n += reclen;
            }
            return SystemCalls.putBytes(buffer, out, 0, n) ? n : -SystemCalls.EFAULT;
        }
    }

    private static void putLong(byte[] out, int at, long value) {
        for (int i = 0; i < 8; i++) {
            out[at + i] = (byte) (value >>> 8 * i);
        }
    }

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
