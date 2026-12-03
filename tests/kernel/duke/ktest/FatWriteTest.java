package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.fs.Fat;
import duke.kernel.virtio.VirtioBlock;
import java.util.List;

// tools/KernelTests.java attaches a FAT32 scratch disk holding SCRATCH.TXT and sub/KEEP.TXT for
// these to write on, and runs fsck.fat over it once the kernel exits.
final class FatWriteTest {

    private static Fat scratch() {
        for (VirtioBlock disk : VirtioBlock.devices()) {
            Fat fat = Fat.mount(disk);
            if (fat != null && fat.fat32() && has(fat, "/", "SCRATCH.TXT")) {
                return fat;
            }
        }
        throw new AssertionError("no scratch disk");
    }

    private static boolean has(Fat fat, String dir, String name) {
        for (Fat.Entry e : fat.list(dir)) {
            if (e.name.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] bytes(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) s.charAt(i);
        }
        return out;
    }

    private static String text(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append((char) (x & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] pattern(int length, int seed) {
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) (i * 13 + seed);
        }
        return out;
    }

    private static void assertSame(byte[] expected, byte[] actual, String what) {
        assertEquals(expected.length, actual.length, what + " length");
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] != actual[i]) {
                assertEquals(expected[i], actual[i], what + " byte " + i);
            }
        }
    }

    private static boolean throwsIllegalArgument(Runnable r) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            return true;
        }
        return false;
    }

    static void testWritesNewFiles() {
        Fat fat = scratch();
        fat.write("/new.txt", bytes("written by duke\n"));
        fat.write("/EMPTY.DAT", new byte[0]);
        fat.write("/A long name, with spaces.text", bytes("long\n"));
        // Clusters are one sector in the scratch image, so this takes eleven.
        byte[] big = pattern(5300, 1);
        fat.write("/sub/big.bin", big);

        // A fresh mount reads it all from the disk, not from anything the first one kept.
        Fat again = scratch();
        assertEquals("written by duke\n", text(again.read("new.txt")), "new.txt");
        assertEquals(0, again.read("empty.dat").length, "empty file");
        assertEquals("long\n", text(again.read("/a LONG name, with spaces.text")), "long name");
        assertSame(big, again.read("/SUB/BIG.BIN"), "big.bin");
        assertEquals("keep\n", text(again.read("/sub/KEEP.TXT")), "the file that was there");
        assertTrue(has(again, "/", "EMPTY.DAT"), "a plain 8.3 name stays as it was given");
    }

    static void testReplacesContents() {
        Fat fat = scratch();
        byte[] first = pattern(3000, 2);
        fat.write("/replaced.bin", first);
        assertSame(first, fat.read("/replaced.bin"), "first contents");
        fat.write("/REPLACED.BIN", bytes("shorter\n"));
        assertEquals("shorter\n", text(scratch().read("/replaced.bin")), "shrunk");
        byte[] longer = pattern(7000, 3);
        fat.write("/replaced.bin", longer);
        assertSame(longer, scratch().read("/replaced.bin"), "grown");
        fat.write("/replaced.bin", new byte[0]);
        assertEquals(0, scratch().lookup("/replaced.bin").size, "emptied");
        int named = 0;
        for (Fat.Entry e : fat.list("/")) {
            named += e.name.equals("replaced.bin") ? 1 : 0;
        }
        assertEquals(1, named, "one entry however many times it's written");
    }

    // A one-sector cluster holds 16 entries, and each of these names takes four.
    static void testGrowsADirectory() {
        Fat fat = scratch();
        for (int i = 0; i < 30; i++) {
            fat.write("/sub/file number " + i + " of thirty.txt", bytes("file " + i + "\n"));
        }
        Fat again = scratch();
        List<Fat.Entry> listed = again.list("/sub");
        assertEquals(30, countStartingWith(listed, "file number "), "all thirty listed");
        for (int i = 0; i < 30; i++) {
            assertEquals("file " + i + "\n", text(again.read("/sub/file number " + i + " of thirty.txt")), "file " + i);
        }
    }

    private static int countStartingWith(List<Fat.Entry> entries, String prefix) {
        int n = 0;
        for (Fat.Entry e : entries) {
            n += e.name.startsWith(prefix) ? 1 : 0;
        }
        return n;
    }

    // Both shorten to LONGNA~n.TXT, and each needs its own.
    static void testShortNamesDontCollide() {
        Fat fat = scratch();
        fat.write("/longname one.txt", bytes("one\n"));
        fat.write("/longname two.txt", bytes("two\n"));
        fat.write("/hello.txt", bytes("lower case\n"));
        Fat again = scratch();
        assertEquals("one\n", text(again.read("/longname one.txt")), "first");
        assertEquals("two\n", text(again.read("/longname two.txt")), "second");
        assertEquals("one\n", text(again.read("/LONGNA~1.TXT")), "first by its short name");
        assertEquals("two\n", text(again.read("/LONGNA~2.TXT")), "second by its short name");
        assertEquals("lower case\n", text(again.read("/HELLO.TXT")), "a name that only differs in case fits 8.3");
    }

    static void testRefusesWhatItCantWrite() {
        Fat fat = scratch();
        assertTrue(throwsIllegalArgument(() -> fat.write("/sub", new byte[1])), "a directory");
        assertTrue(throwsIllegalArgument(() -> fat.write("/nope/x.txt", new byte[1])), "a missing directory");
        assertTrue(throwsIllegalArgument(() -> fat.write("/SCRATCH.TXT/x", new byte[1])), "a file as a directory");
        assertTrue(throwsIllegalArgument(() -> fat.write("/what?.txt", new byte[1])), "a reserved character");
        assertTrue(throwsIllegalArgument(() -> fat.write("/sub/..", new byte[1])), "dot-dot");
        assertTrue(throwsIllegalArgument(() -> fat.write("/", new byte[1])), "no name");
    }

    static void testWritesFat16() {
        Fat fat = null;
        for (VirtioBlock disk : VirtioBlock.devices()) {
            Fat f = Fat.mount(disk);
            if (f != null && !f.fat32()) {
                fat = f;
            }
        }
        assertTrue(fat != null, "a FAT16 disk");
        byte[] data = pattern(9000, 4);
        fat.write("/written on fat16.bin", data);
        fat.write("/docs/deeper/NEW.TXT", bytes("nested\n"));
        for (VirtioBlock disk : VirtioBlock.devices()) {
            Fat f = Fat.mount(disk);
            if (f != null && !f.fat32()) {
                assertSame(data, f.read("/written on fat16.bin"), "in the root region");
                assertEquals("nested\n", text(f.read("/docs/deeper/new.txt")), "in a subdirectory");
            }
        }
    }
}
