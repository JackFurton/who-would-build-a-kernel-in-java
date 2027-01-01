package duke.kernel.fs;

import duke.kernel.Console;
import duke.kernel.virtio.VirtioBlock;
import java.util.ArrayList;
import java.util.List;

/**
 * A FAT32 (and FAT16) filesystem on a virtio disk, either the whole disk or the first FAT
 * partition in its MBR. Paths are {@code /}-separated and match long or short names, ignoring case
 * the way FAT does. One lock covers every operation, since a write moves clusters and entries a
 * reader could be walking.
 */
public final class Fat {

    public static final class Entry {
        public final String name;
        public final boolean directory;
        public final long size;
        final long cluster;
        /** The 8.3 name, which a path can use instead of a long one. */
        final String shortName;

        Entry(String name, boolean directory, long size, long cluster) {
            this(name, directory, size, cluster, name);
        }

        Entry(String name, boolean directory, long size, long cluster, String shortName) {
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.cluster = cluster;
            this.shortName = shortName;
        }
    }

    /** Filesystem geometry and free cluster count for statfs(2). */
    public record Stats(long clusterSize, long blocks, long free) {}

    /** A write that needed more clusters or directory entries than the disk had free. */
    public static final class NoSpace extends IllegalStateException {
        NoSpace(String message) {
            super(message);
        }
    }

    /** A change to the tree that the tree as it stands rules out, with which rule, for the system calls' errno. */
    public static final class Refused extends IllegalArgumentException {
        public static final int MISSING = 1;
        public static final int EXISTS = 2;
        public static final int NOT_EMPTY = 3;
        public static final int IS_DIRECTORY = 4;
        public static final int NOT_DIRECTORY = 5;
        public static final int INVALID = 6;
        public final int why;

        Refused(int why, String message) {
            super(message);
            this.why = why;
        }
    }

    private static final int SECTOR = VirtioBlock.SECTOR_SIZE;
    private static final int ENTRY_LENGTH = 32;
    private static final int ATTR_VOLUME_LABEL = 0x08;
    private static final int ATTR_DIRECTORY = 0x10;
    private static final int ATTR_ARCHIVE = 0x20;
    private static final int ATTR_LONG_NAME = 0x0F;
    private static final int DELETED = 0xE5;
    private static final int LOWERCASE_BASE = 0x08;
    private static final int LOWERCASE_EXTENSION = 0x10;

    private static Fat mounted;

    private final VirtioBlock disk;
    private final boolean fat32;
    private final int sectorsPerCluster;
    private final long fatStart;
    private final long rootStart;
    private final int rootSectors;
    private final long dataStart;
    private final long rootCluster;
    private final long clusters;
    private final int fats;
    private final long fatSize;
    private final long fsInfo;
    private final byte[] fatSector = new byte[SECTOR];
    private long fatSectorNumber = -1;
    private boolean fatSectorDirty;
    private long searchFrom = 2;
    /** Free clusters, counted on the first write and kept from then on; -1 before that. */
    private long free = -1;

    private Fat(VirtioBlock disk, long volume, byte[] boot) {
        this.disk = disk;
        sectorsPerCluster = boot[13] & 0xFF;
        int reserved = u16(boot, 14);
        fats = boot[16] & 0xFF;
        int rootEntries = u16(boot, 17);
        long totalSectors = u16(boot, 19) != 0 ? u16(boot, 19) : u32(boot, 32);
        fatSize = u16(boot, 22) != 0 ? u16(boot, 22) : u32(boot, 36);
        rootSectors = (rootEntries * ENTRY_LENGTH + SECTOR - 1) / SECTOR;
        fatStart = volume + reserved;
        rootStart = fatStart + fats * fatSize;
        dataStart = rootStart + rootSectors;
        clusters = (totalSectors - (dataStart - volume)) / sectorsPerCluster;
        // A 16-bit FAT size of 0 means the FAT32 layout. The spec goes by cluster count alone, but
        // QEMU's fat:32: disks are FAT32 with too few clusters for that, and Linux checks this field too.
        fat32 = u16(boot, 22) == 0;
        if (!fat32 && clusters < 4085) {
            throw new IllegalStateException("FAT12 isn't supported");
        }
        rootCluster = fat32 ? u32(boot, 44) : 0;
        fsInfo = fat32 && u16(boot, 48) != 0 && u16(boot, 48) != 0xFFFF ? volume + u16(boot, 48) : -1;
    }

    /** Mounts the first virtio disk that holds a FAT filesystem. */
    public static void init() {
        for (VirtioBlock disk : VirtioBlock.devices()) {
            try {
                mounted = mount(disk);
            } catch (IllegalStateException e) {
                Console.println("fat: " + disk.function().address() + ": " + e.getMessage());
            }
            if (mounted != null) {
                return;
            }
        }
    }

    /** The mounted filesystem, or null if no disk had one. */
    public static Fat mounted() {
        return mounted;
    }

    /** The filesystem on {@code disk}, or null if there isn't one. */
    public static Fat mount(VirtioBlock disk) {
        if (disk.capacity() == 0) {
            return null;
        }
        byte[] sector = new byte[SECTOR];
        disk.read(0, sector);
        if (bootSector(sector)) {
            return new Fat(disk, 0, sector);
        }
        if (u16(sector, 510) != 0xAA55) {
            return null;
        }
        for (int i = 0; i < 4; i++) {
            int entry = 446 + 16 * i;
            if (fatPartition(sector[entry + 4] & 0xFF)) {
                long start = u32(sector, entry + 8);
                byte[] boot = new byte[SECTOR];
                disk.read(start, boot);
                return bootSector(boot) ? new Fat(disk, start, boot) : null;
            }
        }
        return null;
    }

    public boolean fat32() {
        return fat32;
    }

    public VirtioBlock disk() {
        return disk;
    }

    /** Cluster size, total clusters and free clusters, counting the FAT once and caching the result. */
    public synchronized Stats stats() {
        return new Stats((long) sectorsPerCluster * SECTOR, clusters, freeClusters());
    }

    /**
     * A number for stat's st_ino and getdents' d_ino: the first cluster, which no two files or
     * directories share. Empty files have none, so they share one that's never a cluster, since a
     * d_ino of 0 reads as a deleted entry.
     */
    public long inode(Entry e) {
        if (e.cluster != 0) {
            return e.cluster;
        }
        return e.directory ? Math.max(rootCluster, 1) : 0x0FFFFFFF;
    }

    /** What getdents64 lists for the directory at {@code path}: its entries, with "." and ".." first in the root too. */
    public synchronized List<Entry> listing(String path) {
        Entry dir = lookup(path);
        if (!dir.directory) {
            throw new IllegalArgumentException(path + " is not a directory");
        }
        List<Entry> out = new ArrayList<>();
        if (dir.cluster == rootCluster) {
            // The root has no "." or ".." of its own on disk.
            out.add(new Entry(".", true, 0, rootCluster));
            out.add(new Entry("..", true, 0, rootCluster));
        }
        out.addAll(entries(dir.cluster));
        return out;
    }

    /** The entries of the directory at {@code path}. */
    public synchronized List<Entry> list(String path) {
        Entry dir = lookup(path);
        if (!dir.directory) {
            throw new IllegalArgumentException(path + " is not a directory");
        }
        return entries(dir.cluster);
    }

    public synchronized byte[] read(String path) {
        Entry file = lookup(path);
        if (file.directory) {
            throw new IllegalArgumentException(path + " is a directory");
        }
        byte[] contents = new byte[(int) file.size];
        byte[] buffer = new byte[sectorsPerCluster * SECTOR];
        long cluster = file.cluster;
        for (int done = 0; done < contents.length; done += buffer.length) {
            if (!valid(cluster)) {
                throw new IllegalStateException(path + ": cluster chain ends early");
            }
            disk.read(clusterSector(cluster), buffer);
            System.arraycopy(buffer, 0, contents, done, Math.min(buffer.length, contents.length - done));
            cluster = next(cluster);
        }
        return contents;
    }

    public synchronized Entry lookup(String path) {
        Entry current = new Entry("/", true, 0, rootCluster);
        for (String part : split(path)) {
            if (part.equals(".")) {
                continue;
            }
            if (!current.directory) {
                throw new IllegalArgumentException(current.name + " is not a directory");
            }
            Entry found = null;
            for (Entry e : entries(current.cluster)) {
                if (sameName(e.name, part) || sameName(e.shortName, part)) {
                    found = e;
                    break;
                }
            }
            if (found == null) {
                throw new IllegalArgumentException(path + ": no such file or directory");
            }
            // ".." stores cluster 0 when it points at the root. An empty file has cluster 0 too.
            current = found.directory && found.cluster == 0 ? new Entry("/", true, 0, rootCluster) : found;
        }
        return current;
    }

    /**
     * Creates the file at {@code path}, or replaces what it holds, with {@code contents}. The data
     * goes to new clusters before the entry points at them, and the old chain is freed after, so a
     * write cut short leaves the old contents or leaks clusters, never a file pointing at garbage.
     */
    public synchronized void write(String path, byte[] contents) {
        int slash = path.lastIndexOf('/');
        String name = path.substring(slash + 1);
        if (!validName(name)) {
            throw new IllegalArgumentException(path + ": not a name FAT can hold");
        }
        Entry parent = lookup(slash < 0 ? "" : path.substring(0, slash));
        if (!parent.directory) {
            throw new IllegalArgumentException(parent.name + " is not a directory");
        }
        startWriting();
        try {
            Directory dir = new Directory(parent.cluster);
            int at = dir.find(name);
            if (at >= 0 && (dir.bytes[at + 11] & ATTR_DIRECTORY) != 0) {
                throw new IllegalArgumentException(path + " is a directory");
            }
            long first = writeData(contents);
            if (at >= 0) {
                long old = (long) u16(dir.bytes, at + 20) << 16 | u16(dir.bytes, at + 26);
                dir.point(at, first, contents.length);
                dir.save(at, ENTRY_LENGTH);
                freeChain(old);
            } else {
                try {
                    add(dir, name, first, contents.length, ATTR_ARCHIVE);
                } catch (RuntimeException e) {
                    freeChain(first);
                    throw e;
                }
            }
        } finally {
            finishWriting();
        }
    }

    /** Counts the free clusters the first time, which takes one pass over the FAT. */
    private void startWriting() {
        if (disk.readOnly()) {
            throw new IllegalStateException("the disk is read-only");
        }
        freeClusters();
    }

    /** Returns the cached free cluster count, scanning the FAT once if not yet known. */
    private long freeClusters() {
        if (free < 0) {
            long n = 0;
            for (long c = 2; c < clusters + 2; c++) {
                n += next(c) == 0 ? 1 : 0;
            }
            free = n;
        }
        return free;
    }

    /** Deletes the file, or with {@code directory} the empty directory, at {@code path}. */
    public synchronized void remove(String path, boolean directory) {
        String name = leaf(path);
        Entry parent = parentDirectory(path);
        startWriting();
        try {
            Directory dir = new Directory(parent.cluster);
            int at = dir.find(name);
            if (at < 0) {
                throw new Refused(Refused.MISSING, path + ": no such file or directory");
            }
            if (dir.directory(at) != directory) {
                throw new Refused(directory ? Refused.NOT_DIRECTORY : Refused.IS_DIRECTORY,
                        path + (directory ? ": not a directory" : ": is a directory"));
            }
            long cluster = dir.cluster(at);
            if (directory && !emptyDirectory(cluster)) {
                throw new Refused(Refused.NOT_EMPTY, path + ": directory not empty");
            }
            dir.delete(dir.foundFrom, at);
            freeChain(cluster);
        } finally {
            finishWriting();
        }
    }

    /** Makes an empty directory at {@code path}, holding just "." and "..". */
    public synchronized void mkdir(String path) {
        String name = leaf(path);
        Entry parent = parentDirectory(path);
        startWriting();
        try {
            Directory dir = new Directory(parent.cluster);
            if (dir.find(name) >= 0) {
                throw new Refused(Refused.EXISTS, path + ": file exists");
            }
            long cluster = allocate(1)[0];
            byte[] block = new byte[sectorsPerCluster * SECTOR];
            dotEntry(block, 0, ".", cluster);
            dotEntry(block, ENTRY_LENGTH, "..", dotDot(parent.cluster));
            disk.write(clusterSector(cluster), block);
            try {
                add(dir, name, cluster, 0, ATTR_DIRECTORY);
            } catch (RuntimeException e) {
                freeChain(cluster);
                throw e;
            }
        } finally {
            finishWriting();
        }
    }

    /**
     * Moves {@code from} to {@code to}, replacing a file there, or an empty directory if {@code from}
     * is one, the way rename(2) does. The new entry is written before the old one is deleted, so a
     * rename cut short leaves both names rather than neither.
     */
    public synchronized void rename(String from, String to) {
        String fromName = leaf(from);
        String toName = leaf(to);
        Entry fromParent = parentDirectory(from);
        Entry toParent = parentDirectory(to);
        startWriting();
        try {
            Directory source = new Directory(fromParent.cluster);
            int at = source.find(fromName);
            if (at < 0) {
                throw new Refused(Refused.MISSING, from + ": no such file or directory");
            }
            int start = source.foundFrom;
            boolean isDirectory = source.directory(at);
            long cluster = source.cluster(at);
            long size = u32(source.bytes, at + 28);
            int attributes = source.bytes[at + 11] & 0x3F;
            if (isDirectory && cluster != 0 && inside(toParent.cluster, cluster)) {
                throw new Refused(Refused.INVALID, to + " is inside " + from);
            }
            Directory target = new Directory(toParent.cluster);
            int there = target.find(toName);
            boolean same = there >= 0 && sameDirectory(fromParent.cluster, toParent.cluster) && there == at;
            if (same && fromName.equals(toName)) {
                return;
            }
            if (there >= 0 && !same) {
                if (target.directory(there) != isDirectory) {
                    throw new Refused(isDirectory ? Refused.NOT_DIRECTORY : Refused.IS_DIRECTORY,
                            to + (isDirectory ? ": not a directory" : ": is a directory"));
                }
                long replaced = target.cluster(there);
                if (isDirectory && !emptyDirectory(replaced)) {
                    throw new Refused(Refused.NOT_EMPTY, to + ": directory not empty");
                }
                target.delete(target.foundFrom, there);
                freeChain(replaced);
                target = new Directory(toParent.cluster);
            }
            add(target, toName, cluster, size, attributes);
            // Adding only fills free entries, so the old ones are still where find left them.
            new Directory(fromParent.cluster).delete(start, at);
            if (isDirectory && !sameDirectory(fromParent.cluster, toParent.cluster)) {
                byte[] first = new byte[SECTOR];
                disk.read(clusterSector(cluster), first);
                put16(first, ENTRY_LENGTH + 20, (int) (dotDot(toParent.cluster) >> 16));
                put16(first, ENTRY_LENGTH + 26, (int) dotDot(toParent.cluster));
                disk.write(clusterSector(cluster), first);
            }
        } finally {
            finishWriting();
        }
    }

    /** The last part of {@code path}, refused if it's one FAT can't hold or "." or "..". */
    private static String leaf(String path) {
        String trimmed = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        String name = trimmed.substring(trimmed.lastIndexOf('/') + 1);
        if (!validName(name)) {
            throw new Refused(Refused.INVALID, path + ": not a name FAT can hold");
        }
        return name;
    }

    /** The directory {@code path}'s last part is in, refused if it's missing or a file. */
    private Entry parentDirectory(String path) {
        String trimmed = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        Entry parent;
        try {
            parent = lookup(slash <= 0 ? "/" : trimmed.substring(0, slash));
        } catch (Refused e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new Refused(Refused.MISSING, path + ": no such file or directory");
        }
        if (!parent.directory) {
            throw new Refused(Refused.NOT_DIRECTORY, parent.name + " is not a directory");
        }
        return parent;
    }

    private boolean emptyDirectory(long cluster) {
        for (Entry e : entries(cluster)) {
            if (!e.name.equals(".") && !e.name.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /** True if the directory at {@code cluster} is {@code ancestor} or somewhere under it, found by following "..". */
    private boolean inside(long cluster, long ancestor) {
        for (int depth = 0; depth < 1000; depth++) {
            if (sameDirectory(cluster, ancestor)) {
                return true;
            }
            if (cluster == 0 || cluster == rootCluster) {
                return false;
            }
            long up = -1;
            for (Entry e : entries(cluster)) {
                if (e.name.equals("..")) {
                    up = e.cluster;
                    break;
                }
            }
            if (up < 0) {
                return false;
            }
            cluster = up;
        }
        return false;
    }

    /** The root is cluster 0 in ".." and FAT16, and rootCluster everywhere else on FAT32. */
    private boolean sameDirectory(long a, long b) {
        return (a == 0 ? rootCluster : a) == (b == 0 ? rootCluster : b);
    }

    /** What ".." holds for a directory in {@code parent}: 0 for the root, as the spec has it. */
    private long dotDot(long parent) {
        return parent == 0 || parent == rootCluster ? 0 : parent;
    }

    private void dotEntry(byte[] block, int at, String name, long cluster) {
        for (int i = 0; i < 11; i++) {
            block[at + i] = (byte) (i < name.length() ? name.charAt(i) : ' ');
        }
        block[at + 11] = (byte) ATTR_DIRECTORY;
        put16(block, at + 20, (int) (cluster >> 16));
        put16(block, at + 26, (int) cluster);
    }

    /**
     * Writes out the FAT, and FAT32's FSInfo free count and next-free hint. fsck.fat reports a
     * count of "unknown" though the spec allows one, and statfs wants the number anyway.
     */
    private void finishWriting() {
        flushFat();
        if (fsInfo < 0) {
            return;
        }
        byte[] sector = new byte[SECTOR];
        disk.read(fsInfo, sector);
        if (u32(sector, 0) == 0x41615252L && u32(sector, 484) == 0x61417272L) {
            put32(sector, 488, free);
            put32(sector, 492, searchFrom);
            disk.write(fsInfo, sector);
        }
    }

    /** Writes {@code contents} to a new chain and returns its first cluster, or 0 for nothing. */
    private long writeData(byte[] contents) {
        int bytesPerCluster = sectorsPerCluster * SECTOR;
        int count = (contents.length + bytesPerCluster - 1) / bytesPerCluster;
        long[] chain = allocate(count);
        byte[] buffer = new byte[bytesPerCluster];
        for (int i = 0; i < count; i++) {
            int from = i * bytesPerCluster;
            int n = Math.min(bytesPerCluster, contents.length - from);
            System.arraycopy(contents, from, buffer, 0, n);
            for (int j = n; j < bytesPerCluster; j++) {
                buffer[j] = 0;
            }
            disk.write(clusterSector(chain[i]), buffer);
        }
        return count == 0 ? 0 : chain[0];
    }

    /** {@code count} free clusters, chained together and ended, or NoSpace with nothing taken. */
    private long[] allocate(int count) {
        long[] chain = new long[count];
        int found = 0;
        for (long i = 0; i < clusters && found < count; i++) {
            long c = 2 + (searchFrom - 2 + i) % clusters;
            if (next(c) == 0) {
                chain[found++] = c;
            }
        }
        if (found < count) {
            throw new NoSpace("no space left: " + count + " clusters wanted, " + found + " free");
        }
        long end = fat32 ? 0x0FFF_FFFF : 0xFFFF;
        for (int i = 0; i < count; i++) {
            setNext(chain[i], i + 1 < count ? chain[i + 1] : end);
        }
        if (count > 0) {
            searchFrom = chain[count - 1] + 1 < clusters + 2 ? chain[count - 1] + 1 : 2;
        }
        free -= count;
        return chain;
    }

    private void freeChain(long cluster) {
        while (valid(cluster)) {
            long after = next(cluster);
            setNext(cluster, 0);
            free++;
            cluster = after;
        }
    }

    /** Adds an entry for {@code name}, with long-name entries before it unless it's already a plain 8.3 name. */
    private void add(Directory dir, String name, long cluster, long size, int attributes) {
        byte[] shortName = plainShortName(name);
        int longEntries = 0;
        if (shortName == null) {
            shortName = dir.unusedShortName(name);
            longEntries = (name.length() + 12) / 13;
        }
        int slots = longEntries + 1;
        int at = dir.freeRun(slots);
        while (at < 0) {
            grow(dir);
            dir = new Directory(dir.cluster);
            at = dir.freeRun(slots);
        }
        int checksum = shortNameChecksum(shortName, 0);
        for (int i = 0; i < longEntries; i++) {
            int sequence = longEntries - i;
            int e = at + i * ENTRY_LENGTH;
            for (int j = 0; j < ENTRY_LENGTH; j++) {
                dir.bytes[e + j] = 0;
            }
            dir.bytes[e] = (byte) (sequence | (i == 0 ? 0x40 : 0));
            dir.bytes[e + 11] = (byte) ATTR_LONG_NAME;
            dir.bytes[e + 13] = (byte) checksum;
            for (int k = 0; k < 13; k++) {
                int index = 13 * (sequence - 1) + k;
                int c = index < name.length() ? name.charAt(index) : index == name.length() ? 0 : 0xFFFF;
                put16(dir.bytes, e + Names.NAME_OFFSETS[k], c);
            }
        }
        int e = at + longEntries * ENTRY_LENGTH;
        for (int j = 0; j < ENTRY_LENGTH; j++) {
            dir.bytes[e + j] = 0;
        }
        System.arraycopy(shortName, 0, dir.bytes, e, 11);
        if ((dir.bytes[e] & 0xFF) == DELETED) {
            dir.bytes[e] = 0x05;
        }
        dir.bytes[e + 11] = (byte) attributes;
        dir.point(e, cluster, size);
        int end = e + ENTRY_LENGTH;
        // Entries after the end marker are free whatever they hold, so the one after the new
        // entries has to say the directory ends there again.
        boolean endMoved = end > dir.endAt && end < dir.bytes.length && dir.bytes[end] != 0;
        if (endMoved) {
            for (int j = 0; j < ENTRY_LENGTH; j++) {
                dir.bytes[end + j] = 0;
            }
        }
        dir.save(at, slots * ENTRY_LENGTH + (endMoved ? ENTRY_LENGTH : 0));
    }

    /** Adds a zeroed cluster to the end of {@code dir}. FAT16's root has a fixed size and can't grow. */
    private void grow(Directory dir) {
        if (dir.cluster == 0 && !fat32) {
            throw new NoSpace("the root directory is full");
        }
        long last = dir.cluster == 0 ? rootCluster : dir.cluster;
        while (valid(next(last))) {
            last = next(last);
        }
        long added = allocate(1)[0];
        disk.write(clusterSector(added), new byte[sectorsPerCluster * SECTOR]);
        setNext(last, added);
        flushFat();
    }

    /** A directory's entries as one array, with the sectors they came from to write them back to. */
    private final class Directory {
        final long cluster;
        final long[] sectors;
        final byte[] bytes;
        /** Where the end-of-directory marker is, or the length if there isn't one. */
        final int endAt;

        Directory(long cluster) {
            this.cluster = cluster;
            List<Long> list = new ArrayList<>();
            if (cluster == 0 && !fat32) {
                for (int i = 0; i < rootSectors; i++) {
                    list.add(rootStart + i);
                }
            } else {
                for (long c = cluster == 0 ? rootCluster : cluster; valid(c); c = next(c)) {
                    for (int i = 0; i < sectorsPerCluster; i++) {
                        list.add(clusterSector(c) + i);
                    }
                }
            }
            sectors = new long[list.size()];
            bytes = new byte[list.size() * SECTOR];
            byte[] sector = new byte[SECTOR];
            for (int i = 0; i < sectors.length; i++) {
                sectors[i] = list.get(i);
                disk.read(sectors[i], sector);
                System.arraycopy(sector, 0, bytes, i * SECTOR, SECTOR);
            }
            int end = 0;
            while (end < bytes.length && bytes[end] != 0) {
                end += ENTRY_LENGTH;
            }
            endAt = end;
        }

        /** Where the last entry {@link #find} found starts: its first long-name entry, or the short one. */
        int foundFrom;

        /** The offset of {@code name}'s short entry, or -1. */
        int find(String name) {
            Names names = new Names();
            int longStart = -1;
            for (int at = 0; at < endAt; at += ENTRY_LENGTH) {
                int first = bytes[at] & 0xFF;
                int attributes = bytes[at + 11] & 0xFF;
                if (first == DELETED) {
                    names.clear();
                } else if ((attributes & 0x3F) == ATTR_LONG_NAME) {
                    if ((first & 0x40) != 0) {
                        longStart = at;
                    }
                    names.add(bytes, at);
                } else if ((attributes & ATTR_VOLUME_LABEL) != 0) {
                    names.clear();
                } else {
                    String found = names.take(bytes, at);
                    if (sameName(found != null ? found : shortName(bytes, at), name)
                            || found != null && sameName(shortName(bytes, at), name)) {
                        foundFrom = found != null && longStart >= 0 ? longStart : at;
                        return at;
                    }
                }
            }
            return -1;
        }

        /** Marks the entries from {@code from} through the short entry at {@code at} deleted. */
        void delete(int from, int at) {
            for (int e = from; e <= at; e += ENTRY_LENGTH) {
                bytes[e] = (byte) DELETED;
            }
            save(from, at + ENTRY_LENGTH - from);
        }

        long cluster(int at) {
            return (fat32 ? (long) u16(bytes, at + 20) << 16 : 0) | u16(bytes, at + 26);
        }

        boolean directory(int at) {
            return (bytes[at + 11] & ATTR_DIRECTORY) != 0;
        }

        /** The offset of the first {@code slots} free entries in a row, or -1. */
        int freeRun(int slots) {
            int run = 0;
            for (int at = 0; at < bytes.length; at += ENTRY_LENGTH) {
                int first = bytes[at] & 0xFF;
                run = at >= endAt || first == DELETED ? run + 1 : 0;
                if (run == slots) {
                    return at - (slots - 1) * ENTRY_LENGTH;
                }
            }
            return -1;
        }

        /** A short name made from {@code name} with a ~n tail no entry here has, the way Windows makes them. */
        byte[] unusedShortName(String name) {
            String upper = name.toUpperCase();
            int dot = upper.lastIndexOf('.');
            StringBuilder base = new StringBuilder();
            StringBuilder extension = new StringBuilder();
            boolean lossy = shortChars(dot > 0 ? upper.substring(0, dot) : upper, base, 8);
            if (dot > 0) {
                lossy |= shortChars(upper.substring(dot + 1), extension, 3);
            }
            if (base.length() == 0) {
                base.append('_');
                lossy = true;
            }
            byte[] candidate = new byte[11];
            for (int n = lossy ? 1 : 0; n < 1_000_000; n++) {
                String tail = n == 0 ? "" : "~" + n;
                String b = base.toString().substring(0, Math.min(base.length(), 8 - tail.length())) + tail;
                for (int i = 0; i < 11; i++) {
                    char c = i < 8 ? (i < b.length() ? b.charAt(i) : ' ')
                            : (i - 8 < extension.length() ? extension.charAt(i - 8) : ' ');
                    candidate[i] = (byte) c;
                }
                if (!hasShortName(candidate)) {
                    return candidate;
                }
            }
            throw new NoSpace(name + ": no short name left");
        }

        private boolean hasShortName(byte[] candidate) {
            for (int at = 0; at < endAt; at += ENTRY_LENGTH) {
                int attributes = bytes[at + 11] & 0xFF;
                if ((bytes[at] & 0xFF) == DELETED || (attributes & 0x3F) == ATTR_LONG_NAME) {
                    continue;
                }
                boolean same = true;
                for (int i = 0; i < 11 && same; i++) {
                    int b = i == 0 && bytes[at] == 0x05 ? DELETED : bytes[at + i] & 0xFF;
                    same = b == (candidate[i] & 0xFF);
                }
                if (same) {
                    return true;
                }
            }
            return false;
        }

        void point(int at, long first, long size) {
            put16(bytes, at + 20, (int) (first >> 16));
            put16(bytes, at + 26, (int) first);
            put32(bytes, at + 28, size);
        }

        /** Writes back the sectors holding {@code length} bytes of entries from {@code at}. */
        void save(int at, int length) {
            byte[] sector = new byte[SECTOR];
            for (int i = at / SECTOR; i <= (at + length - 1) / SECTOR; i++) {
                System.arraycopy(bytes, i * SECTOR, sector, 0, SECTOR);
                disk.write(sectors[i], sector);
            }
        }
    }

    /** {@code name} as an 11-byte 8.3 name if it already is one, in capitals with nothing lost, or null. */
    private static byte[] plainShortName(String name) {
        int dot = name.indexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        String extension = dot < 0 ? "" : name.substring(dot + 1);
        if (base.isEmpty() || base.length() > 8 || extension.length() > 3 || dot >= 0 && extension.isEmpty()
                || extension.indexOf('.') >= 0) {
            return null;
        }
        byte[] out = new byte[11];
        for (int i = 0; i < 11; i++) {
            char c = i < 8 ? (i < base.length() ? base.charAt(i) : ' ')
                    : (i - 8 < extension.length() ? extension.charAt(i - 8) : ' ');
            if (c != ' ' && (!shortChar(c) || c != Character.toUpperCase(c))) {
                return null;
            }
            out[i] = (byte) c;
        }
        return out;
    }

    /** Appends up to {@code limit} of {@code part}'s characters that a short name can hold. True if any were lost or changed. */
    private static boolean shortChars(String part, StringBuilder out, int limit) {
        boolean lossy = false;
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == ' ' || c == '.') {
                lossy = true;
                continue;
            }
            if (!shortChar(c)) {
                c = '_';
                lossy = true;
            }
            if (out.length() == limit) {
                return true;
            }
            out.append(c);
        }
        return lossy;
    }

    private static boolean shortChar(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || "!#$%&'()-@^_`{}~".indexOf(c) >= 0;
    }

    /** What Linux's vfat accepts: up to 255 UTF-16 units, none of the reserved characters, not "." or "..". */
    private static boolean validName(String name) {
        if (name.isEmpty() || name.length() > 255 || name.equals(".") || name.equals("..")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || "\\\"*/:<>?|".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static int shortNameChecksum(byte[] b, int at) {
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = ((sum & 1) << 7) + (sum >> 1) + (b[at + i] & 0xFF) & 0xFF;
        }
        return sum;
    }

    private static List<String> split(String path) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                if (i > start) {
                    parts.add(path.substring(start, i));
                }
                start = i + 1;
            }
        }
        return parts;
    }

    private static boolean sameName(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        for (int i = 0; i < a.length(); i++) {
            if (Character.toLowerCase(a.charAt(i)) != Character.toLowerCase(b.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Cluster 0 means the root directory, which FAT16 keeps in a fixed region before the data. */
    private List<Entry> entries(long cluster) {
        List<Entry> out = new ArrayList<>();
        Names names = new Names();
        if (cluster == 0 && !fat32) {
            byte[] root = new byte[rootSectors * SECTOR];
            disk.read(rootStart, root);
            parse(root, names, out);
            return out;
        }
        byte[] buffer = new byte[sectorsPerCluster * SECTOR];
        for (long c = cluster == 0 ? rootCluster : cluster; valid(c); c = next(c)) {
            disk.read(clusterSector(c), buffer);
            if (!parse(buffer, names, out)) {
                break;
            }
        }
        return out;
    }

    /** False once the end-of-directory marker turns up. */
    private static boolean parse(byte[] block, Names names, List<Entry> out) {
        for (int at = 0; at < block.length; at += ENTRY_LENGTH) {
            int first = block[at] & 0xFF;
            if (first == 0) {
                return false;
            }
            int attributes = block[at + 11] & 0xFF;
            if (first == DELETED) {
                names.clear();
            } else if ((attributes & 0x3F) == ATTR_LONG_NAME) {
                names.add(block, at);
            } else if ((attributes & ATTR_VOLUME_LABEL) != 0) {
                names.clear();
            } else {
                String name = names.take(block, at);
                String shortName = shortName(block, at);
                long cluster = (long) u16(block, at + 20) << 16 | u16(block, at + 26);
                out.add(new Entry(name != null ? name : shortName, (attributes & ATTR_DIRECTORY) != 0,
                        u32(block, at + 28), cluster, shortName));
            }
        }
        return true;
    }

    /** "README  TXT" as README.TXT, lowercased where Windows NT's case flags say so. */
    private static String shortName(byte[] block, int at) {
        int flags = block[at + 12] & 0xFF;
        StringBuilder sb = new StringBuilder();
        appendTrimmed(sb, block, at, 8, (flags & LOWERCASE_BASE) != 0);
        if (block[at + 8] != ' ') {
            sb.append('.');
            appendTrimmed(sb, block, at + 8, 3, (flags & LOWERCASE_EXTENSION) != 0);
        }
        return sb.toString();
    }

    private static void appendTrimmed(StringBuilder sb, byte[] block, int at, int length, boolean lower) {
        int end = length;
        while (end > 0 && block[at + end - 1] == ' ') {
            end--;
        }
        for (int i = 0; i < end; i++) {
            char c = (char) (i == 0 && (block[at] & 0xFF) == 0x05 ? 0xE5 : block[at + i] & 0xFF);
            sb.append(lower ? Character.toLowerCase(c) : c);
        }
    }

    /**
     * Long-name entries come before their short entry, last part first. Each holds 13 UTF-16
     * characters and a checksum of the short name, so a stale long name can't attach itself to a
     * file that was renamed by something that only knew short names.
     */
    private static final class Names {
        private static final int[] NAME_OFFSETS = {1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30};
        private final char[] chars = new char[20 * 13];
        private int length = -1;
        private int checksum;

        void clear() {
            length = -1;
        }

        void add(byte[] block, int at) {
            int sequence = block[at] & 0x1F;
            if ((block[at] & 0x40) != 0) {
                length = 13 * sequence;
                checksum = block[at + 13] & 0xFF;
            }
            if (length < 0 || sequence == 0 || 13 * sequence > chars.length || (block[at + 13] & 0xFF) != checksum) {
                length = -1;
                return;
            }
            int base = 13 * (sequence - 1);
            for (int i = 0; i < 13; i++) {
                char c = (char) u16(block, at + NAME_OFFSETS[i]);
                chars[base + i] = c;
                if (c == 0 && base + i < length) {
                    length = base + i;
                }
            }
        }

        /** The long name for the short entry at {@code at}, or null if there isn't a valid one. */
        String take(byte[] block, int at) {
            if (length <= 0 || shortNameChecksum(block, at) != checksum) {
                length = -1;
                return null;
            }
            StringBuilder name = new StringBuilder();
            for (int i = 0; i < length; i++) {
                name.append(chars[i]);
            }
            length = -1;
            return name.toString();
        }
    }

    private long clusterSector(long cluster) {
        return dataStart + (cluster - 2) * sectorsPerCluster;
    }

    private boolean valid(long cluster) {
        return cluster >= 2 && cluster < clusters + 2;
    }

    // Synchronized for fatSector, which every caller shares.
    private synchronized long next(long cluster) {
        int at = loadFatEntry(cluster);
        return fat32 ? u32(fatSector, at) & 0x0FFF_FFFF : u16(fatSector, at);
    }

    /** Points {@code cluster} at {@code value} in the cached FAT sector. {@link #flushFat} writes it to every copy. */
    private void setNext(long cluster, long value) {
        int at = loadFatEntry(cluster);
        if (fat32) {
            // The top four bits are reserved, and kept as they were.
            put32(fatSector, at, u32(fatSector, at) & 0xF000_0000L | value & 0x0FFF_FFFF);
        } else {
            put16(fatSector, at, (int) value);
        }
        fatSectorDirty = true;
    }

    /** Caches the FAT sector holding {@code cluster}'s entry and returns where in it the entry is. */
    private int loadFatEntry(long cluster) {
        long offset = cluster * (fat32 ? 4 : 2);
        long sector = fatStart + offset / SECTOR;
        if (sector != fatSectorNumber) {
            flushFat();
            disk.read(sector, fatSector);
            fatSectorNumber = sector;
        }
        return (int) (offset % SECTOR);
    }

    private void flushFat() {
        if (fatSectorDirty) {
            for (int copy = 0; copy < fats; copy++) {
                disk.write(fatSectorNumber + copy * fatSize, fatSector);
            }
            fatSectorDirty = false;
        }
    }

    private static boolean bootSector(byte[] s) {
        int jump = s[0] & 0xFF;
        int perCluster = s[13] & 0xFF;
        return (jump == 0xEB || jump == 0xE9) && u16(s, 11) == SECTOR && perCluster != 0
                && (perCluster & (perCluster - 1)) == 0 && s[16] != 0 && u16(s, 510) == 0xAA55;
    }

    /** FAT12/16 types 0x01, 0x04, 0x06, 0x0E and FAT32 types 0x0B, 0x0C. */
    private static boolean fatPartition(int type) {
        return type == 0x01 || type == 0x04 || type == 0x06 || type == 0x0B || type == 0x0C || type == 0x0E;
    }

    static void put16(byte[] b, int at, int value) {
        b[at] = (byte) value;
        b[at + 1] = (byte) (value >> 8);
    }

    static void put32(byte[] b, int at, long value) {
        put16(b, at, (int) value);
        put16(b, at + 2, (int) (value >> 16));
    }

    static int u16(byte[] b, int at) {
        return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8;
    }

    static long u32(byte[] b, int at) {
        return (u16(b, at) | (long) u16(b, at + 2) << 16) & 0xFFFF_FFFFL;
    }
}
