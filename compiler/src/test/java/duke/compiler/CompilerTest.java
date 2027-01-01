package duke.compiler;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import duke.compiler.image.ElfWriter;
import duke.compiler.image.Image;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompilerTest {

    private static final Path KERNEL_SOURCES = Path.of(System.getProperty("duke.kernelSources"));

    @TempDir
    Path tmp;

    @Test
    void kernelCompilesToLoadableElf() throws IOException {
        Image.Linked linked = new Compiler(ClassPool.load(compile())).compile("duke/kernel/Kernel", "main")
                .link(Compiler.KERNEL_BASE);
        ByteBuffer elf = ByteBuffer.wrap(ElfWriter.write(linked, linked.address(Compiler.ENTRY_SYMBOL)))
                .order(ByteOrder.LITTLE_ENDIAN);

        assertArrayEquals(new byte[] {0x7F, 'E', 'L', 'F', 2, 1, 1}, slice(elf, 0, 7));
        assertEquals(62, elf.getShort(18), "e_machine");
        assertEquals(linked.address(Compiler.ENTRY_SYMBOL), elf.getLong(24), "e_entry");
        int phnum = elf.getShort(56);
        assertEquals(3, phnum);
        for (int i = 0; i < phnum; i++) {
            int ph = 64 + i * 56;
            long offset = elf.getLong(ph + 8);
            long vaddr = elf.getLong(ph + 16);
            assertEquals(1, elf.getInt(ph), "PT_LOAD");
            assertTrue(Long.compareUnsigned(vaddr, Compiler.KERNEL_BASE) >= 0, "Limine requires higher-half segments");
            assertEquals(0, (vaddr - offset) % Image.PAGE, "offset and vaddr must agree modulo the page size");
        }
    }

    @Test
    void imageCarriesLimineBaseRevisionTag() throws IOException {
        Image image = new Compiler(ClassPool.load(compile())).compile("duke/kernel/Kernel", "main");
        Image.Linked linked = image.link(Compiler.KERNEL_BASE);
        Image.Placed data = linked.sections().stream().filter(p -> p.section() == image.data).findFirst().orElseThrow();
        ByteBuffer b = ByteBuffer.wrap(data.bytes()).order(ByteOrder.LITTLE_ENDIAN);
        // The static field holds a pointer to a build-time array; its elements start 16 bytes in.
        long field = linked.address("duke/boot/Limine::BASE_REVISION");
        long array = b.getLong((int) (field - data.address()));
        int elements = (int) (array - data.address()) + 16;
        assertEquals(0, elements % 8, "Limine only scans 8-byte aligned slots");
        assertEquals(0xf9562b2d5c95a6c8L, b.getLong(elements));
        assertEquals(0x6a7b384944536bdcL, b.getLong(elements + 8));
        assertEquals(6, b.getLong(elements + 16));
    }

    @Test
    void compileErrorNamesMethodAndLine() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static native int peek();
                    static int half(int x) {
                        x /= 2;
                        return x + peek();
                    }
                    public static void main() {
                        half(0);
                    }
                }
                """);
        CompileException e = assertThrows(CompileException.class,
                () -> new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main"));
        assertEquals("duke/test/Entry.half(I)I (line 6): call to native method duke/test/Entry.peek; only duke/rt/Magic intrinsics may be native",
                e.getMessage());
    }

    @Test
    void dispatchCompilesOnlyOverridesThatCanBeCalled() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static class A { int f() { return 1; } int g() { return 1; } }
                    static class B extends A { int f() { return 2; } int g() { return 2; } }
                    static int call(A a) { return a.f(); }
                    public static void main() {
                        call(new B());
                    }
                }
                """);
        Image image = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");
        assertTrue(image.isDefined("duke/test/Entry$A.f()I"));
        assertTrue(image.isDefined("duke/test/Entry$B.f()I"));
        assertTrue(!image.isDefined("duke/test/Entry$B.g()I"), "nothing dispatches g, so no override of it is compiled");
    }

    @Test
    void unreachableCodeIsNeverCompiled() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static Object unused() {
                        return new Object();
                    }
                    public static void main() {
                    }
                }
                """);
        Image image = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");
        assertTrue(image.isDefined("duke/test/Entry.main()V"));
        assertTrue(!image.isDefined("duke/test/Entry.unused()Ljava/lang/Object;"));
    }

    @Test
    void constantOnlyInitializersRunAtBuildTime() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static final class Table { static final long[] VALUES = {1, 2, 3}; }
                    static final class Effect { static long seen = Table.VALUES[0]; }
                    public static void main() {
                        long x = Table.VALUES[1] + Effect.seen;
                    }
                }
                """);
        Image image = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");
        assertTrue(!image.isDefined("initialize:duke/test/Entry$Table"), "constant-only initializer needs no stub");
        assertTrue(!image.isDefined("duke/test/Entry$Table.<clinit>()V"), "nor compiled code");
        assertTrue(image.isDefined("initialize:duke/test/Entry$Effect"), "reading another class's static runs at boot");
    }

    @Test
    void stackMapsListExactlyTheLiveReferenceSlots() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static int g(int x) {
                        int sum = 0;
                        for (int i = 0; i < x; i++) {
                            sum += i;
                        }
                        return sum;
                    }
                    static int f(Object a, long b, Object c) {
                        Object d = a;
                        int unused = 3;
                        return g(unused);
                    }
                    static int keepLive(Object a, long b, Object c) {
                        Object d = new Object();
                        int r = g(3);
                        return r + (a == c ? 1 : 0) + (d != null ? 2 : 0);
                    }
                    public static void main() {
                        f(null, 0, null);
                        keepLive(null, 0, null);
                    }
                }
                """);
        // Template backend retains every non-TOP local slot across calls.
        Compiler template = new Compiler(ClassPool.load(classes));
        template.templateMode();
        template.compile("duke/test/Entry", "main");
        List<Compiler.Safepoint> tplSites = template.safepoints("duke/test/Entry.f(Ljava/lang/Object;JLjava/lang/Object;)I");
        assertEquals(List.of(40, 16, -8), tplSites.getLast().refSlots());
        assertEquals(List.of(40, 16), tplSites.getFirst().refSlots(), "before any local is assigned only arguments are live");

        // SSA backend uses liveness analysis: dead references in f are dropped before calling g,
        // while live references in keepLive (a at +40, c at +16, newly allocated d at -8) stay rooted.
        Compiler ssa = new Compiler(ClassPool.load(classes));
        ssa.compile("duke/test/Entry", "main");
        List<Compiler.Safepoint> ssaDead = ssa.safepoints("duke/test/Entry.f(Ljava/lang/Object;JLjava/lang/Object;)I");
        assertEquals(List.of(40, 16), ssaDead.getFirst().refSlots());
        assertEquals(List.of(), ssaDead.getLast().refSlots());

        List<Compiler.Safepoint> ssaLive = ssa.safepoints("duke/test/Entry.keepLive(Ljava/lang/Object;JLjava/lang/Object;)I");
        assertEquals(List.of(40, 16), ssaLive.getFirst().refSlots());
        assertEquals(List.of(40, 16, -8), ssaLive.getLast().refSlots());
    }

    @Test
    void tableswitchJumpsThroughATable() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static int pick(int k) {
                        switch (k) {
                            case 0: return 10;
                            case 1: return 11;
                            case 2: return 12;
                            case 4: return 14;
                            case 5: return 15;
                            default: return 0;
                        }
                    }
                    public static void main() {
                        pick(3);
                    }
                }
                """);
        Image image = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");
        Image.Symbol pick = image.symbols().stream()
                .filter(s -> s.name().equals("duke/test/Entry.pick(I)I")).findFirst().orElseThrow();
        String code = HexFormat.of().formatHex(pick.section().toByteArray(), pick.offset(), pick.offset() + pick.size());
        // movsxd rax, [rcx + 4*rax]; add rax, rcx; jmp rax
        assertTrue(code.contains("48630481" + "4801c8" + "ffe0"), code);
        // A compare chain would test case 4 with cmp eax, 4; the table only compares against the range.
        assertTrue(!code.contains("83f804"), "no compare chain: " + code);
    }

    @Test
    void nonLatin1StringLiteralIsRejected() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    public static void main() {
                        "\\u2603".length();
                    }
                }
                """);
        CompileException e = assertThrows(CompileException.class,
                () -> new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main"));
        assertTrue(e.getMessage().contains("non-Latin-1"), e.getMessage());
    }

    private static final String ENTRY_WITH_HITS = """
            package duke.test;
            public final class Entry {
                static int hits;
                public static void main() {
                }
            }
            """;

    private static final String UNREFERENCED_HOOK = """
            package duke.test;
            final class Hook {
                static {
                    Entry.hits++;
                }
            }
            """;

    @Test
    void includedClassesAreCompiledInAndInitializedAtBoot() throws IOException {
        Path classes = compile(ENTRY_WITH_HITS, UNREFERENCED_HOOK);
        String hook = "initialize:duke/test/Hook";
        assertFalse(new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main").isDefined(hook),
                "nothing refers to Hook, so it is left out unless included");
        assertTrue(new Compiler(ClassPool.load(classes)).include("duke/test/Hook")
                .compile("duke/test/Entry", "main").isDefined(hook));
        assertTrue(new Compiler(ClassPool.load(classes)).include("duke/test/")
                .compile("duke/test/Entry", "main").isDefined(hook), "a trailing slash includes a whole package");
        assertFalse(new Compiler(ClassPool.load(classes)).include("duke/other/")
                .compile("duke/test/Entry", "main").isDefined(hook), "a package with no classes includes nothing");
    }

    @Test
    void includingAMissingClassIsAnError() throws IOException {
        Path classes = compile(ENTRY_WITH_HITS);
        CompileException e = assertThrows(CompileException.class,
                () -> new Compiler(ClassPool.load(classes)).include("duke/test/Nope").compile("duke/test/Entry", "main"));
        assertTrue(e.getMessage().contains("duke/test/Nope"), e.getMessage());
    }

    @Test
    void generatedJavaScriptIsIncludedByDefault() {
        assertTrue(Compiler.DEFAULT_INCLUDES.contains("duke/js/gen/"));
    }

    @Test
    void ssaCompilesKernelAndShrinksConsolePrintLongByAtLeastHalf() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    public static void main() {
                        duke.kernel.Console.print(42L);
                    }
                }
                """);
        Compiler templateCompiler = new Compiler(ClassPool.load(classes));
        templateCompiler.templateMode();
        Image template = templateCompiler.compile("duke/test/Entry", "main");
        Image ssa = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");

        String sym = "duke/kernel/Console.print(J)V";
        int templateSize = template.symbols().stream().filter(s -> s.name().equals(sym)).findFirst().orElseThrow().size();
        int ssaSize = ssa.symbols().stream().filter(s -> s.name().equals(sym)).findFirst().orElseThrow().size();
        System.out.println("Console.print(J)V: template=" + templateSize + " bytes, ssa=" + ssaSize + " bytes");
        assertTrue(ssaSize * 2 <= templateSize,
                "expected Console.print(J)V to shrink by at least half: template=" + templateSize + ", ssa=" + ssaSize);

        // Full kernel compiles cleanly under the default SSA backend.
        Image.Linked linked = new Compiler(ClassPool.load(classes))
                .compile("duke/kernel/Kernel", "main").link(Compiler.KERNEL_BASE);
        assertTrue(linked.address(Compiler.ENTRY_SYMBOL) >= Compiler.KERNEL_BASE);
    }

    @Test
    void ssaHandlesPhiSwapCyclesExceptionsAndSynchronized() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static synchronized int cycleAndCatch(int a, int b, int n) {
                        int acc = 0;
                        for (int i = 0; i < n; i++) {
                            int t = a;
                            a = b;
                            b = t + i;
                        }
                        try {
                            acc = a / b;
                        } catch (ArithmeticException e) {
                            acc = a + b;
                        }
                        return acc;
                    }
                    static long bciZeroLoop(long n) {
                        while (n != 0) {
                            n--;
                        }
                        return n;
                    }
                    public static void main() {
                        cycleAndCatch(1, 2, 10);
                        bciZeroLoop(5L);
                    }
                }
                """);
        Compiler ssa = new Compiler(ClassPool.load(classes));
        ssa.ssaMode();
        Image image = ssa.compile("duke/test/Entry", "main");
        assertTrue(image.isDefined("duke/test/Entry.cycleAndCatch(III)I"));
        assertTrue(image.isDefined("duke/test/Entry.bciZeroLoop(J)J"));
    }

    @Test
    void ssaInlinesSmallLeafMethodsAndEliminatesRedundantNullChecks() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static final class Box {
                        int x;
                        Box(int x) { this.x = x; }
                        int get() { return this.x; }
                    }
                    static int max(int a, int b) {
                        return a >= b ? a : b;
                    }
                    static int work(int a, int b) {
                        Box box = new Box(a);
                        int sum = 0;
                        for (int i = 0; i < b; i++) {
                            sum += max(box.get(), i);
                        }
                        return sum;
                    }
                    public static void main() {
                        work(5, 10);
                    }
                }
                """);
        Image image = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");
        assertTrue(image.isDefined("duke/test/Entry.work(II)I"));
        // Box.<init>, Box.get, and max are all small non-throwing leaf methods and get fully inlined into work.
        assertFalse(image.isDefined("duke/test/Entry$Box.<init>(I)V"), "small leaf constructor should inline");
        assertFalse(image.isDefined("duke/test/Entry$Box.get()I"), "small getter should inline");
        assertFalse(image.isDefined("duke/test/Entry.max(II)I"), "small multi-block leaf helper should inline");
    }

    @Test
    void ssaAllocatesXmmRegistersForFloatAndDouble() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static double poly(double x, double a, double b, double c, double d, int n) {
                        double x2 = x * x;
                        double acc = a;
                        for (int i = 0; i < n; i++) {
                            acc = acc * x2 + b;
                            acc = acc * x2 + c;
                            acc = acc * x2 + d;
                        }
                        return acc * x + x2;
                    }
                    static double xmmSwapCycleAndSpill(double x, int n) {
                        double a = x + 1.0, b = x + 2.0, c = x + 3.0, d = x + 4.0;
                        double e = x + 5.0, f = x + 6.0, g = x + 7.0, h = x + 8.0;
                        double p = x + 9.0, q = x + 10.0, r = x + 11.0, s = x + 12.0;
                        double t = x + 13.0, u = x + 14.0, v = x + 15.0, w = x + 16.0;
                        for (int i = 0; i < n; i++) {
                            double tmp = a;
                            a = b;
                            b = tmp;
                            c += d;
                        }
                        long bits = Double.doubleToRawLongBits(a + b + c + d + e + f + g + h + p + q + r + s + t + u + v + w);
                        return Double.longBitsToDouble(bits ^ 1L);
                    }
                    public static void main() {
                        poly(1.5, 2.0, 3.0, 4.0, 5.0, 4);
                        xmmSwapCycleAndSpill(1.0, 5);
                    }
                }
                """);
        Compiler templateCompiler = new Compiler(ClassPool.load(classes));
        templateCompiler.templateMode();
        Image template = templateCompiler.compile("duke/test/Entry", "main");
        Image ssa = new Compiler(ClassPool.load(classes)).compile("duke/test/Entry", "main");

        String sym = "duke/test/Entry.poly(DDDDDI)D";
        Image.Symbol tplSym = template.symbols().stream().filter(s -> s.name().equals(sym)).findFirst().orElseThrow();
        Image.Symbol ssaSym = ssa.symbols().stream().filter(s -> s.name().equals(sym)).findFirst().orElseThrow();
        assertTrue(ssaSym.size() * 2 <= tplSym.size(),
                "expected float-heavy poly to shrink by at least half: template=" + tplSym.size() + ", ssa=" + ssaSym.size());
        // Check that poly uses direct XMM loads (movsd xmm, [rbp+off]: f2 0f 10) and direct XMM arithmetic (mulsd/addsd).
        String code = HexFormat.of().formatHex(ssaSym.section().toByteArray(), ssaSym.offset(), ssaSym.offset() + ssaSym.size());
        assertTrue(code.contains("f20f10"), "expected movsd parameter load in " + code);
        assertTrue(code.contains("f20f59"), "expected mulsd in " + code);
        assertTrue(code.contains("f20f58"), "expected addsd in " + code);
        assertTrue(ssa.isDefined("duke/test/Entry.xmmSwapCycleAndSpill(DI)D"));
    }

    @Test
    void ssaGvnAndBoundsCheckElimination() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static int sumForward(int[] a) {
                        int sum = 0;
                        for (int i = 0; i < a.length; i++) {
                            sum += a[i];
                        }
                        return sum;
                    }
                    static int sumBackward(int[] a) {
                        int sum = 0;
                        for (int i = a.length - 1; i >= 0; i--) {
                            sum += a[i];
                        }
                        return sum;
                    }
                    static int sumPairs(int[] a) {
                        int sum = 0;
                        for (int i = 0; i < a.length - 1; i++) {
                            sum += a[i] + a[i + 1];
                        }
                        return sum;
                    }
                    static int fixedNewArray(int x) {
                        int[] a = new int[4];
                        a[0] = x;
                        a[1] = x + 1;
                        a[2] = x + 2;
                        a[3] = x + 3;
                        return a[0] + a[3];
                    }
                    static int sumString(String s) {
                        int sum = 0;
                        for (int i = 0; i < s.length(); i++) {
                            sum += s.charAt(i);
                        }
                        return sum;
                    }
                    static int unsafeDoWhile(int[] a, int i) {
                        int sum = 0;
                        do {
                            i++;
                            sum += a[i];
                        } while (i < a.length);
                        return sum;
                    }
                    static int gvnCommutative(int a, int b, int c, int[] arr) {
                        int x = a * b + c + arr.length;
                        int y = b * a + c + arr.length;
                        return x * y;
                    }
                    public static void main() {
                        int[] a = new int[4];
                        sumForward(a);
                        sumBackward(a);
                        sumPairs(a);
                        fixedNewArray(7);
                        sumString("hello");
                        unsafeDoWhile(a, 0);
                        gvnCommutative(2, 3, 4, a);
                    }
                }
                """);
        Compiler ssa = new Compiler(ClassPool.load(classes));
        Image image = ssa.compile("duke/test/Entry", "main");
        // Helper to inspect whether a method references arrayIndexOutOfBounds in its relocations.
        String oobSym = "duke/rt/Runtime.arrayIndexOutOfBounds(II)V";
        for (String name : List.of(
                "duke/test/Entry.sumForward([I)I",
                "duke/test/Entry.sumBackward([I)I",
                "duke/test/Entry.sumPairs([I)I",
                "duke/test/Entry.fixedNewArray(I)I",
                "duke/test/Entry.sumString(Ljava/lang/String;)I")) {
            Image.Symbol sym = image.symbols().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
            boolean hasOob = sym.section().relocs().stream()
                    .anyMatch(r -> r.offset() >= sym.offset() && r.offset() < sym.offset() + sym.size()
                            && r.symbol().equals(oobSym));
            assertFalse(hasOob, "expected bounds check to be eliminated in " + name);
        }
        // Unsafe do-while increment can overflow or exceed bounds, so its bounds check MUST stay.
        Image.Symbol unsafeSym = image.symbols().stream()
                .filter(s -> s.name().equals("duke/test/Entry.unsafeDoWhile([II)I")).findFirst().orElseThrow();
        boolean unsafeHasOob = unsafeSym.section().relocs().stream()
                .anyMatch(r -> r.offset() >= unsafeSym.offset() && r.offset() < unsafeSym.offset() + unsafeSym.size()
                        && r.symbol().equals(oobSym));
        assertTrue(unsafeHasOob, "unsafe do-while must keep its bounds check");
        assertTrue(image.isDefined("duke/test/Entry.gvnCommutative(III[I)I"));
    }

    @Test
    void ssaLicmAndPeepholes() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static int sink;
                    static int helper(int v) {
                        sink += v;
                        return sink;
                    }
                    static int licmArrayAndPure(int[] a, int scale, int bias) {
                        int sum = 0;
                        for (int i = 0; i < a.length; i++) {
                            int factor = scale * bias + 7;
                            sum += a[i] + factor;
                        }
                        return sum;
                    }
                    static int licmNested(int[] a, int rows, int x, int y) {
                        int sum = 0;
                        for (int r = 0; r < rows; r++) {
                            for (int i = 0; i < a.length; i++) {
                                sum += a[i] + (x * y);
                            }
                        }
                        return sum;
                    }
                    static int licmTryCatchSafe(int[] a, int n) {
                        int sum = 0;
                        for (int i = 0; i < n; i++) {
                            try {
                                sum += a.length;
                            } catch (NullPointerException e) {
                                return -1;
                            }
                        }
                        return sum;
                    }
                    static int bitTestInt(int flags, int n) {
                        int count = 0;
                        for (int i = 0; i < n; i++) {
                            if ((flags & 0x200) != 0) {
                                count++;
                            }
                            flags ^= i;
                        }
                        return count;
                    }
                    static int bitTestLong(long flags, int n) {
                        int count = 0;
                        for (int i = 0; i < n; i++) {
                            if ((flags & 0x200L) != 0L) {
                                count++;
                            }
                            flags ^= i;
                        }
                        return count;
                    }
                    static int bitTestMultiUse(int flags, int n) {
                        int sum = 0;
                        for (int i = 0; i < n; i++) {
                            int m = flags & 0x200;
                            if (m != 0) {
                                sum += m;
                            }
                            flags ^= i;
                        }
                        return sum;
                    }
                    static int threeAddressLea(int a, int b, int n) {
                        int acc = 0;
                        for (int i = 0; i < n; i++) {
                            int x = a + 1;
                            int y = a + b;
                            int z = b - 3;
                            acc ^= x ^ y ^ z;
                            a += 2;
                            b += 3;
                        }
                        return acc ^ a ^ b;
                    }
                    static long negLongImm(long x, int n) {
                        for (int i = 0; i < n; i++) {
                            x = (x == -1L) ? -100L : x + i;
                        }
                        return x;
                    }
                    static int spillAluAndCmp(int a, int b, int c) {
                        helper(c);
                        int r = (a + b) - c;
                        if (a < b) {
                            r += b;
                        }
                        if (10 < c) {
                            r -= a;
                        }
                        return r;
                    }
                    public static void main() {
                        int[] a = new int[4];
                        licmArrayAndPure(a, 3, 5);
                        licmNested(a, 2, 3, 4);
                        licmTryCatchSafe(a, 2);
                        bitTestInt(0x200, 4);
                        bitTestLong(0x200L, 4);
                        bitTestMultiUse(0x200, 4);
                        threeAddressLea(4, 9, 4);
                        negLongImm(-1L, 4);
                        spillAluAndCmp(1, 2, 3);
                    }
                }
                """);
        Compiler ssa = new Compiler(ClassPool.load(classes));
        Image image = ssa.compile("duke/test/Entry", "main");
        String oobSym = "duke/rt/Runtime.arrayIndexOutOfBounds(II)V";

        for (String name : List.of(
                "duke/test/Entry.licmArrayAndPure([III)I",
                "duke/test/Entry.licmNested([IIII)I")) {
            Image.Symbol sym = image.symbols().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
            boolean hasOob = sym.section().relocs().stream()
                    .anyMatch(r -> r.offset() >= sym.offset() && r.offset() < sym.offset() + sym.size()
                            && r.symbol().equals(oobSym));
            assertFalse(hasOob, "expected hoisted array length to enable BCE in " + name);
        }

        // Single-use (flags & 0x200) != 0 should fuse to IF_TEST and emit test r/m, imm32 (0xf7 ... 00 02 00 00).
        for (String name : List.of(
                "duke/test/Entry.bitTestInt(II)I",
                "duke/test/Entry.bitTestLong(JI)I")) {
            Image.Symbol sym = image.symbols().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
            String code = HexFormat.of().formatHex(sym.section().toByteArray(), sym.offset(), sym.offset() + sym.size());
            assertTrue(code.contains("f7") && code.contains("00020000"),
                    "expected fused test imm32 in " + name + ": " + code);
        }

        // Non-destructive adds/subs with live sources should emit 3-address lea (opcode 0x8d).
        Image.Symbol leaSym = image.symbols().stream()
                .filter(s -> s.name().equals("duke/test/Entry.threeAddressLea(III)I")).findFirst().orElseThrow();
        String leaCode = HexFormat.of().formatHex(leaSym.section().toByteArray(), leaSym.offset(), leaSym.offset() + leaSym.size());
        assertTrue(leaCode.contains("8d"), "expected 3-address lea in threeAddressLea: " + leaCode);

        // Negative 32-bit long immediate should use 7-byte REX.W C7 /0 id instead of 10-byte movabs.
        Image.Symbol negSym = image.symbols().stream()
                .filter(s -> s.name().equals("duke/test/Entry.negLongImm(JI)J")).findFirst().orElseThrow();
        String negCode = HexFormat.of().formatHex(negSym.section().toByteArray(), negSym.offset(), negSym.offset() + negSym.size());
        assertTrue(negCode.contains("c7") && negCode.contains("9cffffff"),
                "expected 7-byte sign-extended movImm64 for -100L in negLongImm: " + negCode);

        assertTrue(image.isDefined("duke/test/Entry.licmTryCatchSafe([II)I"));
        assertTrue(image.isDefined("duke/test/Entry.bitTestMultiUse(II)I"));
        assertTrue(image.isDefined("duke/test/Entry.spillAluAndCmp(III)I"));
    }

    @Test
    void dumpIrFiltersAndMatchesOutputBytes() throws IOException {
        Path classes = compile("""
                package duke.test;
                public final class Entry {
                    static int helper(int x) {
                        int total = 0;
                        for (int i = 0; i < x; i++) {
                            total += i ^ x;
                        }
                        return total;
                    }
                    static int sumWithSpill(int n, int seed) {
                        int acc = seed;
                        for (int i = 0; i < n; i++) {
                            acc += helper(i) + i;
                        }
                        return acc;
                    }
                    static int omittedMethod(int x) {
                        return x * 3;
                    }
                    public static void main() {
                        sumWithSpill(5, 1);
                        omittedMethod(7);
                    }
                }
                """);

        Image.Linked baselineLinked = new Compiler(ClassPool.load(classes))
                .compile("duke/test/Entry", "main")
                .link(Compiler.KERNEL_BASE);
        byte[] baselineElf = ElfWriter.write(baselineLinked, baselineLinked.address(Compiler.ENTRY_SYMBOL));

        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        Image.Linked dumpedLinked;
        try {
            System.setErr(new PrintStream(errBytes, true, StandardCharsets.UTF_8));
            Compiler compiler = new Compiler(ClassPool.load(classes));
            compiler.dumpIr("sumWithSpill");
            assertEquals("sumWithSpill", compiler.dumpIrFilter());
            dumpedLinked = compiler.compile("duke/test/Entry", "main").link(Compiler.KERNEL_BASE);
        } finally {
            System.setErr(originalErr);
        }
        byte[] dumpedElf = ElfWriter.write(dumpedLinked, dumpedLinked.address(Compiler.ENTRY_SYMBOL));
        String ir = errBytes.toString(StandardCharsets.UTF_8);

        assertArrayEquals(baselineElf, dumpedElf, "--dump-ir must not change emitted binary");
        assertTrue(ir.contains("=== SSA IR: duke/test/Entry.sumWithSpill(II)I"), ir);
        assertTrue(ir.contains("frameSlots="), ir);
        assertTrue(ir.contains("B0 (preds:"), ir);
        assertTrue(ir.contains("= PHI ["), ir);
        assertTrue(ir.contains("CALL_STATIC duke/test/Entry.helper(I)I"), ir);
        assertTrue(ir.contains(" @ [rbp"), "expected spill location in IR:\n" + ir);
        assertTrue(ir.contains(" @ R"), "expected register location in IR:\n" + ir);
        assertFalse(ir.contains("omittedMethod"), "non-matching method must be omitted:\n" + ir);
        assertFalse(ir.contains("Entry.main()V"), "non-matching method must be omitted:\n" + ir);
        assertFalse(ir.contains("=== SSA IR: duke/test/Entry.helper"), "non-matching method must be omitted:\n" + ir);
    }

    /** Compiles the kernel sources plus {@code extra} (each a full compilation unit in package duke.test). */
    private Path compile(String... extra) throws IOException {
        Path out = tmp.resolve("classes");
        Path extraDir = tmp.resolve("extra");
        // javac rejects module source path entries that do not exist.
        String sourcePath = "java.base=" + KERNEL_SOURCES + (extra.length == 0 ? "" : java.io.File.pathSeparator + extraDir);
        // Same flags as KERNEL_JAVAC in the Makefile.
        List<String> args = new ArrayList<>(List.of("--system", "none", "-XDstringConcat=inline",
                "--module-source-path", sourcePath, "-d", out.toString()));
        try (Stream<Path> files = Files.walk(KERNEL_SOURCES)) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(p -> args.add(p.toString()));
        }
        for (int i = 0; i < extra.length; i++) {
            Path file = extraDir.resolve("duke/test/Entry" + (i == 0 ? "" : i) + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, extra[i]);
            args.add(file.toString());
        }
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, args.toArray(String[]::new));
        assertEquals(0, status, diagnostics.toString());
        return out;
    }

    private static byte[] slice(ByteBuffer b, int from, int length) {
        byte[] out = new byte[length];
        b.get(from, out);
        return out;
    }
}
