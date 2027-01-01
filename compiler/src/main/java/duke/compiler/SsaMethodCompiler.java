package duke.compiler;

import static duke.compiler.asm.Reg.RAX;
import static duke.compiler.asm.Reg.RBP;
import static duke.compiler.asm.Reg.RCX;
import static duke.compiler.asm.Reg.RDX;
import static duke.compiler.asm.Reg.RSI;
import static duke.compiler.asm.Reg.RSP;

import duke.compiler.SsaIr.Block;
import duke.compiler.SsaIr.CatchRange;
import duke.compiler.SsaIr.Function;
import duke.compiler.SsaIr.HandlerLocal;
import duke.compiler.SsaIr.Insn;
import duke.compiler.SsaIr.Location;
import duke.compiler.SsaIr.Op;
import duke.compiler.SsaIr.Phi;
import duke.compiler.SsaIr.RegLoc;
import duke.compiler.SsaIr.SpillLoc;
import duke.compiler.SsaIr.Type;
import duke.compiler.SsaIr.Value;
import duke.compiler.SsaIr.XmmLoc;
import duke.compiler.asm.Cond;
import duke.compiler.asm.Mem;
import duke.compiler.asm.Reg;
import duke.compiler.asm.X64;
import duke.compiler.asm.X64.Alu;
import duke.compiler.asm.X64.Shift;
import duke.compiler.asm.X64.Sse;
import duke.compiler.image.Image;
import duke.compiler.image.Section;
import java.lang.classfile.Attributes;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits x86-64 machine code from a register-allocated SSA {@link SsaIr.Function}.
 *
 * <p>Uses the same stack-passed calling convention, {@code [rbp - 8]} monitor slot, exception table
 * layout and GC safepoint format as {@link MethodCompiler}, so both backends interoperate with the
 * runtime and stubs without changes.
 */
final class SsaMethodCompiler {

    private static final String RUNTIME = "duke/rt/Runtime";
    private static final String MAGIC = "duke/rt/Magic";
    private static final String HEAP = "duke/rt/Heap";
    private static final String TYPES = "duke/rt/Types";
    private static final String EXCEPTIONS = "duke/rt/Exceptions";
    private static final Mem MONITOR_SLOT = Mem.at(RBP, -8);
    private static final int INTERRUPT_FLAG = 0x200;
    private static final int CLONE = 56;
    private static final Reg[] FRAME_REGISTERS = {
            Reg.R15, Reg.R14, Reg.R13, Reg.R12, Reg.R11, Reg.R10, Reg.R9, Reg.R8,
            Reg.RDI, RSI, RBP, Reg.RBX, RDX, RCX, RAX
    };

    private final Compiler program;
    private final ClassPool pool;
    private final ClassPool.ResolvedMethod method;
    private final X64 a;
    private final Function fn;
    private final LinearScan.Allocation alloc;

    private final Map<Block, X64.Label> blockLabels = new IdentityHashMap<>();
    private final Map<Label, X64.Label> bytecodeLabels = new IdentityHashMap<>();
    private final List<Compiler.Safepoint> safepoints = new ArrayList<>();
    private final List<int[]> lines = new ArrayList<>();

    private int methodStart;
    private int monitorHeldFrom;
    private boolean monitorActive;
    private int lastLine = -1;

    private SsaMethodCompiler(Compiler program, ClassPool.ResolvedMethod method) {
        this.program = program;
        this.pool = program.pool();
        this.method = method;
        this.a = new X64(program.image().text);
        this.fn = SsaBuilder.build(program, method);
        SsaOptimize.run(fn);
        SsaInline.run(program, fn);
        SsaOptimize.run(fn);
        SsaBuilder.splitCriticalEdges(fn);
        this.alloc = LinearScan.allocate(program, fn);
        String filter = program.dumpIrFilter();
        String symbol = Compiler.methodSymbol(method.ownerName(), method.name(), method.descriptor());
        if (filter != null && symbol.contains(filter)) {
            System.err.print(formatIr(symbol, fn, alloc));
        }
    }

    static String formatIr(String symbol, Function fn, LinearScan.Allocation alloc) {
        StringBuilder out = new StringBuilder();
        out.append("=== SSA IR: ").append(symbol).append(" (frameSlots=").append(alloc.frameSlots());
        if (fn.synchronizedMethod) {
            out.append(", synchronized");
        }
        out.append(") ===\n");
        if (!fn.params.isEmpty()) {
            for (Value p : fn.params) {
                out.append("  param ").append(formatDef(p)).append(" (slot=").append(p.paramSlot).append(")\n");
            }
        }
        for (Block b : fn.blocks) {
            out.append(b).append(" (preds: ").append(b.preds).append(", succs: ").append(b.succs).append(")");
            if (b.isHandler) {
                out.append(" [handler]");
            }
            if (b.synthetic) {
                out.append(" [synthetic]");
            }
            out.append(":\n");
            for (Phi phi : b.phis) {
                out.append("  ").append(formatDef(phi.result)).append(" = PHI [");
                boolean first = true;
                for (Map.Entry<Block, Value> entry : phi.inputs.entrySet()) {
                    if (!first) {
                        out.append(", ");
                    }
                    first = false;
                    out.append(entry.getKey()).append(": ").append(entry.getValue());
                }
                out.append("]\n");
            }
            for (Insn ins : b.insns) {
                out.append("  ");
                if (ins.result != null) {
                    out.append(formatDef(ins.result)).append(" = ");
                }
                out.append(ins.op.name());
                appendInsnPayload(out, ins);
                if (ins.nonNull) {
                    out.append(" [nonNull]");
                }
                if (ins.inBounds) {
                    out.append(" [inBounds]");
                }
                if (ins.nonZeroDivisor) {
                    out.append(" [nonZeroDiv]");
                }
                if (ins.nonNegOneDivisor) {
                    out.append(" [nonNegOneDiv]");
                }
                if (ins.backEdge) {
                    out.append(" [backEdge]");
                }
                List<Value> liveBefore = alloc.liveBefore().get(ins);
                if (liveBefore != null && !liveBefore.isEmpty()) {
                    out.append(" [liveBefore=").append(liveBefore).append(']');
                }
                List<Value> liveAfter = alloc.liveAfter().get(ins);
                if (liveAfter != null && !liveAfter.isEmpty()) {
                    out.append(" [liveAfter=").append(liveAfter).append(']');
                }
                if (ins.line >= 0) {
                    out.append(" ; line ").append(ins.line);
                }
                out.append('\n');
            }
        }
        out.append('\n');
        return out.toString();
    }

    private static String formatDef(Value v) {
        if (v.location != null) {
            return v + " @ " + v.location;
        }
        return v.toString();
    }

    private static void appendInsnPayload(StringBuilder out, Insn ins) {
        switch (ins.op) {
            case CONST_INT -> out.append(' ').append(ins.imm);
            case CONST_LONG -> out.append(' ').append(ins.imm).append('L');
            case CONST_FLOAT -> out.append(' ').append(Float.intBitsToFloat((int) ins.imm)).append('f');
            case CONST_DOUBLE -> out.append(' ').append(Double.longBitsToDouble(ins.imm));
            case CONST_STRING, CONST_CLASS, INSTANCEOF, CHECKCAST -> out.append(' ').append(ins.str);
            case CONST_NULL -> { }
            case LOAD_LOCAL -> out.append(" local=").append(ins.localSlot).append(ins.localIsRef ? ":REF" : "");
            case STORE_LOCAL -> {
                out.append(" local=").append(ins.localSlot).append(ins.localIsRef ? ":REF" : "");
                appendArgs(out, ins.args);
            }
            case GETSTATIC, PUTSTATIC, GETFIELD, PUTFIELD -> {
                out.append(' ');
                if (ins.extra instanceof ClassPool.ResolvedField f) {
                    out.append(f.ownerName()).append('.').append(f.name()).append(':').append(ins.descriptor);
                } else {
                    out.append(ins.descriptor);
                }
                appendArgs(out, ins.args);
            }
            case CALL_STATIC, CALL_SPECIAL, CALL_VIRTUAL, CALL_INTERFACE, CALL_DYNAMIC -> {
                out.append(' ').append(ins.owner).append('.').append(ins.name).append(ins.descriptor);
                appendArgs(out, ins.args);
            }
            case MAGIC -> {
                out.append(' ').append(ins.name);
                appendArgs(out, ins.args);
            }
            case NEW_OBJECT -> out.append(' ').append(ins.owner);
            case NEW_ARRAY -> {
                out.append(' ').append(ins.descriptor);
                appendArgs(out, ins.args);
            }
            case NEW_MULTI_ARRAY -> {
                out.append(' ').append(ins.descriptor).append(" dims=").append(ins.imm);
                appendArgs(out, ins.args);
            }
            case ARRAY_LOAD, ARRAY_STORE -> {
                if (ins.typeKind != null) {
                    out.append(' ').append(ins.typeKind);
                }
                appendArgs(out, ins.args);
            }
            case GOTO -> out.append(" -> ").append(ins.target);
            case IF_ZERO, IF_CMP, IF_LONG_CMP, IF_NULL, IF_TEST -> {
                out.append(' ').append(ins.cond);
                appendArgs(out, ins.args);
                out.append(" -> ").append(ins.target).append(" else ").append(ins.fallthrough);
            }
            case TABLE_SWITCH -> {
                appendArgs(out, ins.args);
                out.append(" low=").append(ins.switchLow).append(" default=").append(ins.target).append(" targets=[");
                for (int i = 0; i < ins.switchTargets.length; i++) {
                    if (i > 0) {
                        out.append(", ");
                    }
                    out.append(ins.switchLow + i).append("->").append(ins.switchTargets[i]);
                }
                out.append(']');
            }
            case LOOKUP_SWITCH -> {
                appendArgs(out, ins.args);
                out.append(" default=").append(ins.target).append(" cases=[");
                for (int i = 0; i < ins.switchTargets.length; i++) {
                    if (i > 0) {
                        out.append(", ");
                    }
                    out.append(ins.switchKeys[i]).append("->").append(ins.switchTargets[i]);
                }
                out.append(']');
            }
            default -> appendArgs(out, ins.args);
        }
    }

    private static void appendArgs(StringBuilder out, Value[] args) {
        if (args == null || args.length == 0) {
            return;
        }
        out.append(' ');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                out.append(", ");
            }
            out.append(args[i]);
        }
    }

    static void compile(Compiler program, ClassPool.ResolvedMethod method) {
        new SsaMethodCompiler(program, method).emit();
    }

    private void emit() {
        Section text = program.image().text;
        text.align(16);
        methodStart = a.position();

        // Prologue.
        a.push(RBP);
        a.mov(RBP, RSP);
        if (fn.frameSlots > 0) {
            a.aluImm(Alu.SUB, true, RSP, 8 * fn.frameSlots);
        }
        prologueStackCheck();
        if (fn.synchronizedMethod) {
            enterMethodMonitor();
        }
        // Load register-allocated parameters from their incoming stack slots after prologue safepoints.
        for (Value p : fn.params) {
            if (p.location instanceof RegLoc(Reg r)) {
                a.load(8, false, r, Mem.at(RBP, LinearScan.paramOffset(fn.argSlots, p.paramSlot)));
            } else if (p.location instanceof XmmLoc(int x)) {
                a.loadXmm(p.type.wide, x, Mem.at(RBP, LinearScan.paramOffset(fn.argSlots, p.paramSlot)));
            }
        }

        // Emit blocks in order: bytecode blocks first (preserving catch ranges), then synthetic trampolines.
        boolean boundEndLabels = false;
        for (int bi = 0; bi < fn.blocks.size(); bi++) {
            Block b = fn.blocks.get(bi);
            if (b.synthetic && !boundEndLabels) {
                bindEndLabels();
                boundEndLabels = true;
            }
            a.bind(blockLabel(b));
            for (Label l : b.labels) {
                bindBytecodeLabel(l);
            }
            Block nextBlock = bi + 1 < fn.blocks.size() ? fn.blocks.get(bi + 1) : null;
            for (Insn ins : b.insns) {
                if (ins.line >= 0 && ins.line != lastLine) {
                    lastLine = ins.line;
                    lines.add(new int[] {a.position() - methodStart, lastLine});
                }
                emitInsn(b, ins, nextBlock);
            }
        }
        if (!boundEndLabels) {
            bindEndLabels();
        }

        String symbol = Compiler.methodSymbol(method.ownerName(), method.name(), method.descriptor());
        program.image().define(symbol, text, methodStart, a.position() - methodStart, Image.SymbolType.FUNC);
        String sourceFile = method.owner().findAttribute(Attributes.sourceFile())
                .map(f -> f.sourceFile().stringValue()).orElse(null);
        program.recordLines(symbol, sourceFile, lines);
        recordExceptionTable(symbol);
        if (fn.synchronizedMethod) {
            program.recordMonitorHeld(symbol, monitorHeldFrom);
        }
        program.recordSafepoints(symbol, safepoints);
    }

    private void bindEndLabels() {
        for (Label l : fn.endLabels) {
            bindBytecodeLabel(l);
        }
    }

    private void bindBytecodeLabel(Label l) {
        X64.Label xl = bytecodeLabels.computeIfAbsent(l, k -> new X64.Label());
        if (!xl.isBound()) {
            a.bind(xl);
        }
    }

    private X64.Label blockLabel(Block b) {
        return blockLabels.computeIfAbsent(b, k -> new X64.Label());
    }

    private void prologueStackCheck() {
        program.requireStackOverflowStub();
        X64.Label ok = new X64.Label();
        a.alu(Alu.CMP, true, Compiler.STACK_LIMIT, RSP);
        a.jccShort(Cond.BE, ok);
        a.call(Compiler.STACK_OVERFLOW);
        recordPrologueSafepoint();
        a.bind(ok);
    }

    private void enterMethodMonitor() {
        if (method.is(AccessFlag.STATIC)) {
            a.lea(RAX, Mem.rip(program.requireTib(method.ownerName())));
        } else {
            a.load(8, false, RAX, Mem.at(RBP, LinearScan.paramOffset(fn.argSlots, 0)));
        }
        a.store(8, MONITOR_SLOT, RAX);
        a.push(RAX);
        a.call(program.requireMethod(RUNTIME, "monitorEnter", "(Ljava/lang/Object;)V"));
        recordPrologueSafepoint();
        a.aluImm(Alu.ADD, true, RSP, 8);
        monitorHeldFrom = a.position() - methodStart;
        monitorActive = true;
    }

    private void recordPrologueSafepoint() {
        List<Integer> refs = new ArrayList<>();
        for (Value p : fn.params) {
            if (p.type.ref) {
                refs.add(LinearScan.paramOffset(fn.argSlots, p.paramSlot));
            }
        }
        safepoints.add(new Compiler.Safepoint(a.position() - methodStart, refs));
    }

    private void recordSafepoint(List<Value> liveValues, int[] handlerRefLocals, List<Integer> extraRefOffsets) {
        Set<Integer> refs = new LinkedHashSet<>();
        if (fn.synchronizedMethod && monitorActive) {
            refs.add(-8);
        }
        if (liveValues != null) {
            for (Value v : liveValues) {
                if (v.type.ref && v.location instanceof SpillLoc(int off)) {
                    refs.add(off);
                }
            }
        }
        if (handlerRefLocals != null) {
            for (int slot : handlerRefLocals) {
                Integer off = fn.handlerLocalOffsets.get(new HandlerLocal(slot, true));
                if (off != null) {
                    refs.add(off);
                }
            }
        }
        if (extraRefOffsets != null) {
            refs.addAll(extraRefOffsets);
        }
        safepoints.add(new Compiler.Safepoint(a.position() - methodStart, new ArrayList<>(refs)));
    }

    private void emitInsn(Block block, Insn ins, Block nextBlock) {
        switch (ins.op) {
            case CONST_INT, CONST_LONG, CONST_FLOAT, CONST_DOUBLE, CONST_NULL, CONST_STRING, CONST_CLASS -> {
                // Rematerialized on demand at uses and phi moves.
            }
            case COPY -> emitCopy(ins);
            case LOAD_LOCAL -> {
                int off = fn.handlerLocalOffsets.get(new HandlerLocal(ins.localSlot, ins.localIsRef));
                if (ins.result.type.isFloat()) {
                    int d = dstXmm(ins.result, 0);
                    a.loadXmm(ins.result.type.wide, d, Mem.at(RBP, off));
                    finishXmmDst(ins.result, d);
                } else {
                    Reg d = dstReg(ins.result, RAX);
                    a.load(8, false, d, Mem.at(RBP, off));
                    finishDst(ins.result, d);
                }
            }
            case STORE_LOCAL -> {
                int off = fn.handlerLocalOffsets.get(new HandlerLocal(ins.localSlot, ins.localIsRef));
                if (ins.args[0].type.isFloat()) {
                    int s = xmmOf(ins.args[0], 0, RAX);
                    a.storeXmm(ins.args[0].type.wide, Mem.at(RBP, off), s);
                } else {
                    Reg s = regOf(ins.args[0], RAX);
                    a.store(8, Mem.at(RBP, off), s);
                }
            }
            case CATCH_EXCEPTION -> {
                Reg d = dstReg(ins.result, RAX);
                a.pop(d);
                finishDst(ins.result, d);
            }

            case IADD -> emitAlu(Alu.ADD, false, true, ins);
            case ISUB -> emitAlu(Alu.SUB, false, false, ins);
            case IAND -> emitAlu(Alu.AND, false, true, ins);
            case IOR -> emitAlu(Alu.OR, false, true, ins);
            case IXOR -> emitAlu(Alu.XOR, false, true, ins);
            case LADD -> emitAlu(Alu.ADD, true, true, ins);
            case LSUB -> emitAlu(Alu.SUB, true, false, ins);
            case LAND -> emitAlu(Alu.AND, true, true, ins);
            case LOR -> emitAlu(Alu.OR, true, true, ins);
            case LXOR -> emitAlu(Alu.XOR, true, true, ins);
            case IMUL -> emitMul(false, ins);
            case LMUL -> emitMul(true, ins);
            case IDIV -> emitDivide(false, false, ins);
            case IREM -> emitDivide(false, true, ins);
            case LDIV -> emitDivide(true, false, ins);
            case LREM -> emitDivide(true, true, ins);
            case INEG -> emitNeg(false, ins);
            case LNEG -> emitNeg(true, ins);
            case ISHL -> emitShift(Shift.SHL, false, ins);
            case ISHR -> emitShift(Shift.SAR, false, ins);
            case IUSHR -> emitShift(Shift.SHR, false, ins);
            case LSHL -> emitShift(Shift.SHL, true, ins);
            case LSHR -> emitShift(Shift.SAR, true, ins);
            case LUSHR -> emitShift(Shift.SHR, true, ins);
            case LCMP -> emitLcmp(ins);

            case FADD -> emitFloatBinary(Sse.ADD, false, true, ins);
            case FSUB -> emitFloatBinary(Sse.SUB, false, false, ins);
            case FMUL -> emitFloatBinary(Sse.MUL, false, true, ins);
            case FDIV -> emitFloatBinary(Sse.DIV, false, false, ins);
            case DADD -> emitFloatBinary(Sse.ADD, true, true, ins);
            case DSUB -> emitFloatBinary(Sse.SUB, true, false, ins);
            case DMUL -> emitFloatBinary(Sse.MUL, true, true, ins);
            case DDIV -> emitFloatBinary(Sse.DIV, true, false, ins);
            case FREM -> emitFloatRem(false, ins);
            case DREM -> emitFloatRem(true, ins);
            case FNEG -> {
                loadTo(ins.args[0], RAX);
                a.aluImm(Alu.XOR, false, RAX, Integer.MIN_VALUE);
                storeFrom(RAX, ins.result);
            }
            case DNEG -> {
                loadTo(ins.args[0], RAX);
                a.movImm64(RCX, Long.MIN_VALUE);
                a.alu(Alu.XOR, true, RAX, RCX);
                storeFrom(RAX, ins.result);
            }
            case FCMPL -> emitFloatCompare(false, -1, ins);
            case FCMPG -> emitFloatCompare(false, 1, ins);
            case DCMPL -> emitFloatCompare(true, -1, ins);
            case DCMPG -> emitFloatCompare(true, 1, ins);

            case I2L -> {
                Reg d = dstReg(ins.result, RAX);
                Reg s = regOf(ins.args[0], RAX);
                a.movsxd(d, s);
                finishDst(ins.result, d);
            }
            case L2I -> {
                Reg d = dstReg(ins.result, RAX);
                loadTo(ins.args[0], d);
                finishDst(ins.result, d);
            }
            case I2B -> {
                Reg d = dstReg(ins.result, RAX);
                Reg s = regOf(ins.args[0], RAX);
                a.movsx8(d, s);
                finishDst(ins.result, d);
            }
            case I2C -> {
                Reg d = dstReg(ins.result, RAX);
                Reg s = regOf(ins.args[0], RAX);
                a.movzx16(d, s);
                finishDst(ins.result, d);
            }
            case I2S -> {
                Reg d = dstReg(ins.result, RAX);
                Reg s = regOf(ins.args[0], RAX);
                a.movsx16(d, s);
                finishDst(ins.result, d);
            }
            case I2F, I2D, L2F, L2D -> {
                boolean wide = ins.op == Op.L2F || ins.op == Op.L2D;
                boolean dbl = ins.op == Op.I2D || ins.op == Op.L2D;
                Reg s = regOf(ins.args[0], RAX);
                int d = dstXmm(ins.result, 0);
                a.cvtsi2s(dbl, wide, d, s);
                finishXmmDst(ins.result, d);
            }
            case F2D, D2F -> {
                boolean fromDouble = ins.op == Op.D2F;
                int sx = xmmOf(ins.args[0], 0, RAX);
                int d = dstXmm(ins.result, 0);
                a.cvts2s(fromDouble, d, sx);
                finishXmmDst(ins.result, d);
            }
            case F2I -> emitFloatToInt(false, false, ins);
            case F2L -> emitFloatToInt(false, true, ins);
            case D2I -> emitFloatToInt(true, false, ins);
            case D2L -> emitFloatToInt(true, true, ins);

            case GETSTATIC -> emitGetStatic(ins);
            case PUTSTATIC -> emitPutStatic(ins);
            case GETFIELD -> emitGetField(ins);
            case PUTFIELD -> emitPutField(ins);
            case ARRAY_LENGTH -> {
                Reg arr = regOf(ins.args[0], RAX);
                if (!ins.nonNull) {
                    nullCheck(arr, ins);
                }
                Reg d = dstReg(ins.result, RAX);
                a.load(4, false, d, Mem.at(arr, Layouts.ARRAY_LENGTH_OFFSET));
                finishDst(ins.result, d);
            }
            case ARRAY_LOAD -> emitArrayLoad(ins);
            case ARRAY_STORE -> emitArrayStore(ins);
            case NEW_OBJECT -> emitNewObject(ins);
            case NEW_ARRAY -> emitNewArray(ins);
            case NEW_MULTI_ARRAY -> emitNewMultiArray(ins);
            case INSTANCEOF -> emitInstanceOf(ins);
            case CHECKCAST -> emitCheckCast(ins);
            case MONITOR_ENTER, MONITOR_EXIT -> emitMonitor(ins);
            case NULL_CHECK -> {
                Reg ref = regOf(ins.args[0], RAX);
                nullCheck(ref, ins);
            }

            case CALL_STATIC, CALL_SPECIAL, CALL_VIRTUAL, CALL_INTERFACE, CALL_DYNAMIC -> emitCallInsn(ins);
            case MAGIC -> emitMagic(ins);

            case GOTO -> {
                if (ins.backEdge) {
                    emitPreemptionPoll(ins);
                }
                resolvePhis(block, ins.target);
                if (ins.target != nextBlock) {
                    jumpBlock(ins.target);
                }
            }
            case IF_ZERO, IF_CMP, IF_LONG_CMP, IF_NULL, IF_TEST -> emitConditionalBranch(block, ins, nextBlock);
            case TABLE_SWITCH -> emitTableSwitch(ins);
            case LOOKUP_SWITCH -> emitLookupSwitch(ins);
            case RETURN -> emitReturn(ins);
            case THROW -> {
                ensureInitialized(EXCEPTIONS, ins);
                loadTo(ins.args[0], RAX);
                if (!ins.nonNull) {
                    nullCheck(RAX, ins);
                }
                a.push(RAX);
                a.call(program.requireMethod(EXCEPTIONS, "raise", "(Ljava/lang/Throwable;)V"));
                recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
                a.ud2();
            }
            default -> throw new IllegalStateException("unexpected op " + ins.op);
        }
    }

    // ── Arithmetic, bitwise, shifts, comparisons ──────────────────────────────

    private void emitAlu(Alu alu, boolean wide, boolean commutative, Insn ins) {
        Value lhs = ins.args[0];
        Value rhs = ins.args[1];
        if (commutative && isImm32(lhs, wide) && !isImm32(rhs, wide)) {
            Value tmp = lhs;
            lhs = rhs;
            rhs = tmp;
        }
        Reg d = dstReg(ins.result, RAX);
        if (isImm32(rhs, wide)) {
            int imm = imm32(rhs, wide);
            if ((alu == Alu.ADD || (alu == Alu.SUB && imm != Integer.MIN_VALUE))
                    && lhs.location instanceof RegLoc(Reg rl) && rl != d) {
                int disp = (alu == Alu.ADD) ? imm : -imm;
                if (wide) {
                    a.lea(d, Mem.at(rl, disp));
                } else {
                    a.lea32(d, Mem.at(rl, disp));
                }
                finishDst(ins.result, d);
                return;
            }
            loadTo(lhs, d);
            a.aluImm(alu, wide, d, imm);
            finishDst(ins.result, d);
            return;
        }
        if (alu == Alu.ADD
                && lhs.location instanceof RegLoc(Reg rl) && rl != d
                && rhs.location instanceof RegLoc(Reg rr) && rr != d) {
            if (wide) {
                a.lea(d, Mem.at(rl, rr, 1, 0));
            } else {
                a.lea32(d, Mem.at(rl, rr, 1, 0));
            }
            finishDst(ins.result, d);
            return;
        }
        // Avoid clobbering rhs if rhs happens to live in d.
        if (rhs.location instanceof RegLoc(Reg rr) && rr == d) {
            if (commutative) {
                if (lhs.location instanceof SpillLoc(int off)) {
                    a.alu(alu, wide, d, Mem.at(RBP, off));
                } else {
                    Reg rl = regOf(lhs, RCX);
                    a.alu(alu, wide, d, rl);
                }
                finishDst(ins.result, d);
                return;
            }
            if (alu == Alu.SUB && isImm32(lhs, wide)) {
                a.neg(wide, d);
                int imm = imm32(lhs, wide);
                if (imm != 0) {
                    a.aluImm(Alu.ADD, wide, d, imm);
                }
                finishDst(ins.result, d);
                return;
            }
            a.mov(RCX, rr);
            loadTo(lhs, d);
            a.alu(alu, wide, d, RCX);
            finishDst(ins.result, d);
            return;
        }
        loadTo(lhs, d);
        if (rhs.location instanceof SpillLoc(int off)) {
            a.alu(alu, wide, d, Mem.at(RBP, off));
        } else {
            Reg rr = regOf(rhs, RCX);
            a.alu(alu, wide, d, rr);
        }
        finishDst(ins.result, d);
    }

    private void emitMul(boolean wide, Insn ins) {
        Value lhs = ins.args[0];
        Value rhs = ins.args[1];
        if (isImm32(lhs, wide) && !isImm32(rhs, wide)) {
            Value tmp = lhs;
            lhs = rhs;
            rhs = tmp;
        }
        Reg d = dstReg(ins.result, RAX);
        if (isImm32(rhs, wide)) {
            Reg rl = regOf(lhs, RAX);
            a.imulImm(wide, d, rl, imm32(rhs, wide));
            finishDst(ins.result, d);
            return;
        }
        if (rhs.location instanceof RegLoc(Reg rr) && rr == d) {
            Reg rl = regOf(lhs, RCX);
            a.imul(wide, d, rl);
            finishDst(ins.result, d);
            return;
        }
        loadTo(lhs, d);
        Reg rr = regOf(rhs, RCX);
        a.imul(wide, d, rr);
        finishDst(ins.result, d);
    }

    private void emitDivide(boolean wide, boolean remainder, Insn ins) {
        Value num = ins.args[0];
        Value den = ins.args[1];

        loadTo(num, RAX);
        Reg denReg;
        if (den.location instanceof RegLoc(Reg r)) {
            denReg = r;
        } else {
            loadTo(den, RCX);
            denReg = RCX;
        }

        if (!ins.nonZeroDivisor) {
            X64.Label nonZero = new X64.Label();
            a.test(wide, denReg, denReg);
            a.jccShort(Cond.NE, nonZero);
            a.call(program.requireMethod(RUNTIME, "divideByZero", "()V"));
            recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
            a.bind(nonZero);
        }

        if (!ins.nonNegOneDivisor) {
            X64.Label normal = new X64.Label();
            X64.Label done = new X64.Label();
            a.aluImm(Alu.CMP, wide, denReg, -1);
            a.jccShort(Cond.NE, normal);
            if (remainder) {
                a.alu(Alu.XOR, false, RAX, RAX);
            } else {
                a.neg(wide, RAX);
            }
            a.jmpShort(done);
            a.bind(normal);
            if (wide) {
                a.cqo();
            } else {
                a.cdq();
            }
            a.idiv(wide, denReg);
            if (remainder) {
                a.mov(RAX, RDX);
            }
            a.bind(done);
        } else {
            if (wide) {
                a.cqo();
            } else {
                a.cdq();
            }
            a.idiv(wide, denReg);
            if (remainder) {
                a.mov(RAX, RDX);
            }
        }
        storeFrom(RAX, ins.result);
    }

    private void emitNeg(boolean wide, Insn ins) {
        Reg d = dstReg(ins.result, RAX);
        loadTo(ins.args[0], d);
        a.neg(wide, d);
        finishDst(ins.result, d);
    }

    private void emitShift(Shift kind, boolean wide, Insn ins) {
        Reg d = dstReg(ins.result, RAX);
        if (ins.args[1].isConstInt()) {
            loadTo(ins.args[0], d);
            int count = ins.args[1].constInt() & (wide ? 63 : 31);
            if (count != 0) {
                a.shiftImm(kind, wide, d, count);
            }
            finishDst(ins.result, d);
            return;
        }
        loadTo(ins.args[1], RCX);
        loadTo(ins.args[0], d);
        a.shiftCl(kind, wide, d);
        finishDst(ins.result, d);
    }

    private void emitLcmp(Insn ins) {
        Reg ra = regOf(ins.args[0], RAX);
        Reg rb = regOf(ins.args[1], RCX);
        a.alu(Alu.CMP, true, ra, rb);
        a.setcc(Cond.G, RAX);
        a.setcc(Cond.L, RCX);
        a.movzx8(RAX, RAX);
        a.movzx8(RCX, RCX);
        a.alu(Alu.SUB, false, RAX, RCX);
        storeFrom(RAX, ins.result);
    }

    // ── Float / double ────────────────────────────────────────────────────────

    private void emitCopy(Insn ins) {
        Value src = ins.args[0];
        Value dst = ins.result;
        if (dst.type.isFloat()) {
            if (src.type.isFloat()) {
                int d = dstXmm(dst, 0);
                loadToXmm(src, d, RAX);
                finishXmmDst(dst, d);
            } else {
                Reg s = regOf(src, RAX);
                storeFrom(s, dst);
            }
        } else {
            Reg d = dstReg(dst, RAX);
            loadTo(src, d);
            finishDst(dst, d);
        }
    }

    private void emitFloatBinary(Sse op, boolean dbl, boolean commutative, Insn ins) {
        Value lhs = ins.args[0];
        Value rhs = ins.args[1];
        int d = dstXmm(ins.result, 0);
        // Avoid clobbering rhs if rhs happens to live in d.
        if (rhs.location instanceof XmmLoc(int rx) && rx == d) {
            if (commutative) {
                int lx = xmmOf(lhs, 1, RAX);
                a.sse(op, dbl, d, lx);
                finishXmmDst(ins.result, d);
                return;
            }
            a.movXmm(1, rx);
            loadToXmm(lhs, d, RAX);
            a.sse(op, dbl, d, 1);
            finishXmmDst(ins.result, d);
            return;
        }
        loadToXmm(lhs, d, RAX);
        int rx = xmmOf(rhs, 1, RAX);
        a.sse(op, dbl, d, rx);
        finishXmmDst(ins.result, d);
    }

    private void emitFloatRem(boolean dbl, Insn ins) {
        a.aluImm(Alu.SUB, true, RSP, 16);
        int xb = xmmOf(ins.args[1], 0, RAX);
        a.storeXmm(dbl, Mem.at(RSP, 8), xb);
        int xa = xmmOf(ins.args[0], 0, RAX);
        a.storeXmm(dbl, Mem.at(RSP), xa);
        a.fld(dbl, Mem.at(RSP, 8));
        a.fld(dbl, Mem.at(RSP));
        X64.Label partial = new X64.Label();
        a.bind(partial);
        a.fprem();
        a.fnstswAx();
        a.aluImm(Alu.AND, false, RAX, 0x400);
        a.jccShort(Cond.NE, partial);
        a.fstp(1);
        a.fstp(dbl, Mem.at(RSP));
        int d = dstXmm(ins.result, 0);
        a.loadXmm(dbl, d, Mem.at(RSP));
        a.aluImm(Alu.ADD, true, RSP, 16);
        finishXmmDst(ins.result, d);
    }

    private void emitFloatCompare(boolean dbl, int ifNaN, Insn ins) {
        int xa = xmmOf(ins.args[0], 0, RAX);
        int xb = xmmOf(ins.args[1], 1, RAX);
        a.alu(Alu.XOR, false, RAX, RAX);
        a.alu(Alu.XOR, false, RCX, RCX);
        a.ucomis(dbl, xa, xb);
        X64.Label unordered = new X64.Label();
        X64.Label done = new X64.Label();
        a.jccShort(Cond.P, unordered);
        a.setcc(Cond.A, RAX);
        a.setcc(Cond.B, RCX);
        a.alu(Alu.SUB, false, RAX, RCX);
        a.jmpShort(done);
        a.bind(unordered);
        a.movImm32(RAX, ifNaN);
        a.bind(done);
        storeFrom(RAX, ins.result);
    }

    private void emitFloatToInt(boolean dbl, boolean wide, Insn ins) {
        int sx = xmmOf(ins.args[0], 0, RAX);
        a.cvtts2si(dbl, wide, RAX, sx);
        X64.Label done = new X64.Label();
        if (wide) {
            a.movImm64(RDX, Long.MIN_VALUE);
            a.alu(Alu.CMP, true, RAX, RDX);
        } else {
            a.aluImm(Alu.CMP, false, RAX, Integer.MIN_VALUE);
        }
        a.jccShort(Cond.NE, done);
        X64.Label nan = new X64.Label();
        a.ucomis(dbl, sx, sx);
        a.jccShort(Cond.P, nan);
        a.movFromXmm(dbl, RCX, sx);
        a.test(dbl, RCX, RCX);
        a.jccShort(Cond.S, done);
        a.aluImm(Alu.SUB, wide, RAX, 1);
        a.jmpShort(done);
        a.bind(nan);
        a.alu(Alu.XOR, false, RAX, RAX);
        a.bind(done);
        storeFrom(RAX, ins.result);
    }

    // ── Fields, arrays, objects, type checks, monitors ────────────────────────

    private void emitGetStatic(Insn ins) {
        ClassPool.ResolvedField field = (ClassPool.ResolvedField) ins.extra;
        ensureInitialized(field.ownerName(), ins);
        if (ins.result.type.isFloat()) {
            int d = dstXmm(ins.result, 0);
            a.loadXmm(ins.result.type.wide, d, Mem.rip(program.requireStatic(field)));
            finishXmmDst(ins.result, d);
            return;
        }
        int width = Layouts.width(ins.descriptor);
        boolean signed = Layouts.signed(ins.descriptor);
        Reg d = dstReg(ins.result, RAX);
        a.load(width, signed, d, Mem.rip(program.requireStatic(field)));
        finishDst(ins.result, d);
    }

    private void emitPutStatic(Insn ins) {
        ClassPool.ResolvedField field = (ClassPool.ResolvedField) ins.extra;
        ensureInitialized(field.ownerName(), ins);
        if (ins.args[0].type.isFloat() && !ins.args[0].isRematerializable()) {
            int sx = xmmOf(ins.args[0], 0, RAX);
            a.storeXmm(ins.args[0].type.wide, Mem.rip(program.requireStatic(field)), sx);
            return;
        }
        int width = Layouts.width(ins.descriptor);
        Reg v = regOf(ins.args[0], RAX);
        a.store(width, Mem.rip(program.requireStatic(field)), v);
    }

    private void emitGetField(Insn ins) {
        ClassPool.ResolvedField field = (ClassPool.ResolvedField) ins.extra;
        int offset = program.layouts().of(field.ownerName()).offsetOf(field.name());
        Reg obj = regOf(ins.args[0], RAX);
        if (!ins.nonNull) {
            nullCheck(obj, ins);
        }
        if (ins.result.type.isFloat()) {
            int d = dstXmm(ins.result, 0);
            a.loadXmm(ins.result.type.wide, d, Mem.at(obj, offset));
            finishXmmDst(ins.result, d);
            return;
        }
        int width = Layouts.width(ins.descriptor);
        boolean signed = Layouts.signed(ins.descriptor);
        Reg d = dstReg(ins.result, RAX);
        a.load(width, signed, d, Mem.at(obj, offset));
        finishDst(ins.result, d);
    }

    private void emitPutField(Insn ins) {
        ClassPool.ResolvedField field = (ClassPool.ResolvedField) ins.extra;
        int offset = program.layouts().of(field.ownerName()).offsetOf(field.name());
        Reg obj = regOf(ins.args[0], RAX);
        if (!ins.nonNull) {
            nullCheck(obj, ins);
        }
        if (ins.args[1].type.isFloat() && !ins.args[1].isRematerializable()) {
            int sx = xmmOf(ins.args[1], 0, RDX);
            a.storeXmm(ins.args[1].type.wide, Mem.at(obj, offset), sx);
            return;
        }
        int width = Layouts.width(ins.descriptor);
        Reg val = regOf(ins.args[1], RDX);
        a.store(width, Mem.at(obj, offset), val);
    }

    private void emitArrayLoad(Insn ins) {
        int width = arrayWidth(ins.typeKind);
        Mem addr;
        if (ins.nonNull && ins.inBounds) {
            Reg arr = regOf(ins.args[0], RAX);
            if (ins.args[1].isConstInt() && constArrayOffsetFits(ins.args[1].constInt(), width)) {
                addr = Mem.at(arr, Layouts.ARRAY_DATA_OFFSET + ins.args[1].constInt() * width);
            } else {
                Reg idx = regOf(ins.args[1], RCX);
                a.mov32(RCX, idx);
                addr = Mem.at(arr, RCX, width, Layouts.ARRAY_DATA_OFFSET);
            }
        } else {
            loadTo(ins.args[0], RAX);
            loadTo(ins.args[1], RCX);
            checkedArrayAccess(ins);
            addr = Mem.at(RAX, RCX, width, Layouts.ARRAY_DATA_OFFSET);
        }
        if (ins.result.type.isFloat()) {
            int d = dstXmm(ins.result, 0);
            a.loadXmm(ins.result.type.wide, d, addr);
            finishXmmDst(ins.result, d);
            return;
        }
        Reg d = dstReg(ins.result, RAX);
        a.load(width, ins.typeKind == TypeKind.BYTE || ins.typeKind == TypeKind.SHORT, d, addr);
        finishDst(ins.result, d);
    }

    private void emitArrayStore(Insn ins) {
        int width = arrayWidth(ins.typeKind);
        if (ins.typeKind == TypeKind.REFERENCE) {
            emitArrayStoreCheck(ins);
        }
        Mem addr;
        if (ins.nonNull && ins.inBounds) {
            Reg arr = regOf(ins.args[0], RAX);
            if (ins.args[1].isConstInt() && constArrayOffsetFits(ins.args[1].constInt(), width)) {
                addr = Mem.at(arr, Layouts.ARRAY_DATA_OFFSET + ins.args[1].constInt() * width);
            } else {
                Reg idx = regOf(ins.args[1], RCX);
                a.mov32(RCX, idx);
                addr = Mem.at(arr, RCX, width, Layouts.ARRAY_DATA_OFFSET);
            }
        } else {
            loadTo(ins.args[0], RAX);
            loadTo(ins.args[1], RCX);
            checkedArrayAccess(ins);
            addr = Mem.at(RAX, RCX, width, Layouts.ARRAY_DATA_OFFSET);
        }
        if (ins.args[2].type.isFloat() && !ins.args[2].isRematerializable()) {
            int sx = xmmOf(ins.args[2], 0, RDX);
            a.storeXmm(ins.args[2].type.wide, addr, sx);
            return;
        }
        Reg val = regOf(ins.args[2], RDX);
        a.store(width, addr, val);
    }

    private static boolean constArrayOffsetFits(int index, int width) {
        if (index < 0) {
            return false;
        }
        long off = Layouts.ARRAY_DATA_OFFSET + (long) index * width;
        return off <= Integer.MAX_VALUE;
    }

    private void emitArrayStoreCheck(Insn ins) {
        X64.Label ok = new X64.Label();
        loadTo(ins.args[2], RDX);
        a.test(true, RDX, RDX);
        a.jccShort(Cond.E, ok);
        loadTo(ins.args[0], RAX);
        a.test(true, RAX, RAX);
        a.jccShort(Cond.E, ok);
        a.load(8, false, RAX, Mem.at(RAX));
        a.load(8, false, RAX, Mem.at(RAX, Layouts.TIB_ELEMENT));
        a.load(8, false, RDX, Mem.at(RDX));
        a.alu(Alu.CMP, true, RAX, RDX);
        a.jccShort(Cond.E, ok);
        a.lea(RDX, Mem.rip(program.requireTib(ClassPool.OBJECT)));
        a.alu(Alu.CMP, true, RAX, RDX);
        a.jccShort(Cond.E, ok);
        ensureInitialized(TYPES, ins);
        loadTo(ins.args[0], RAX);
        a.push(RAX);
        loadTo(ins.args[2], RDX);
        a.push(RDX);
        ClassPool.ResolvedMethod m = pool.resolveMethod(TYPES, "checkArrayStore", "(Ljava/lang/Object;Ljava/lang/Object;)V");
        a.call(program.requireMethod(m));
        recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 16);
        a.bind(ok);
    }

    /** Expects array in RAX and index in RCX; null-checks, bounds-checks and zero-extends RCX. */
    private void checkedArrayAccess(Insn ins) {
        if (!ins.nonNull) {
            nullCheck(RAX, ins);
        }
        if (!ins.inBounds) {
            X64.Label inBounds = new X64.Label();
            a.alu(Alu.CMP, false, Mem.at(RAX, Layouts.ARRAY_LENGTH_OFFSET), RCX);
            a.jccShort(Cond.A, inBounds);
            a.push(RCX);
            a.push(Mem.at(RAX, Layouts.ARRAY_LENGTH_OFFSET));
            a.call(program.requireMethod(RUNTIME, "arrayIndexOutOfBounds", "(II)V"));
            recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
            a.bind(inBounds);
        }
        a.mov32(RCX, RCX);
    }

    private void emitNewObject(Insn ins) {
        ensureInitialized(ins.owner, ins);
        ensureInitialized(HEAP, ins);
        a.lea(RAX, Mem.rip(Compiler.tibSymbol(ins.owner)));
        a.push(RAX);
        a.push(RAX);
        a.pushImm(program.layouts().of(ins.owner).size());
        ClassPool.ResolvedMethod allocate = pool.resolveMethod(HEAP, "allocateObject", "(JI)Ljava/lang/Object;");
        a.call(program.requireMethod(allocate));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 24);
        storeFrom(RAX, ins.result);
    }

    private void emitNewArray(Insn ins) {
        ensureInitialized(HEAP, ins);
        a.lea(RAX, Mem.rip(program.requireArrayTib(ins.descriptor)));
        a.push(RAX);
        a.push(RAX);
        pushSingleSlot(ins.args[0]);
        a.pushImm(Layouts.width(ins.descriptor.substring(1)));
        ClassPool.ResolvedMethod allocate = pool.resolveMethod(HEAP, "allocateArray", "(JII)Ljava/lang/Object;");
        a.call(program.requireMethod(allocate));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 32);
        storeFrom(RAX, ins.result);
    }

    private void emitNewMultiArray(Insn ins) {
        ensureInitialized(HEAP, ins);
        int dims = (int) ins.imm;
        for (int i = 0; i < dims; i++) {
            pushSingleSlot(ins.args[i]);
        }
        a.mov(RAX, RSP);
        a.lea(RCX, Mem.rip(program.requireMultiArrayDescriptor(ins.descriptor, dims)));
        a.push(RCX);
        a.push(RCX);
        a.push(RAX);
        a.push(RAX);
        ClassPool.ResolvedMethod allocate = pool.resolveMethod(HEAP, "allocateMultiArray", "(JJ)Ljava/lang/Object;");
        a.call(program.requireMethod(allocate));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 8 * (4 + dims));
        storeFrom(RAX, ins.result);
    }

    private void emitInstanceOf(Insn ins) {
        ensureInitialized(TYPES, ins);
        pushSingleSlot(ins.args[0]);
        a.lea(RCX, Mem.rip(ins.str));
        a.push(RCX);
        a.push(RCX);
        ClassPool.ResolvedMethod m = pool.resolveMethod(TYPES, "instanceOf", "(Ljava/lang/Object;J)Z");
        a.call(program.requireMethod(m));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 24);
        storeFrom(RAX, ins.result);
    }

    private void emitCheckCast(Insn ins) {
        ensureInitialized(TYPES, ins);
        X64.Label done = new X64.Label();
        loadTo(ins.args[0], RAX);
        a.test(true, RAX, RAX);
        a.jccShort(Cond.E, done);
        a.load(8, false, RCX, Mem.at(RAX));
        a.lea(RDX, Mem.rip(ins.str));
        a.alu(Alu.CMP, true, RCX, RDX);
        a.jccShort(Cond.E, done);
        a.push(RAX);
        a.push(RDX);
        a.push(RDX);
        ClassPool.ResolvedMethod m = pool.resolveMethod(TYPES, "checkCast", "(Ljava/lang/Object;J)V");
        a.call(program.requireMethod(m));
        recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 24);
        // Reload after call in case checkCast returned (never throws when valid interface/subclass).
        loadTo(ins.args[0], RAX);
        a.bind(done);
        storeFrom(RAX, ins.result);
    }

    private void emitMonitor(Insn ins) {
        loadTo(ins.args[0], RAX);
        if (!ins.nonNull) {
            nullCheck(RAX, ins);
        }
        a.push(RAX);
        String name = ins.op == Op.MONITOR_ENTER ? "monitorEnter" : "monitorExit";
        a.call(program.requireMethod(RUNTIME, name, "(Ljava/lang/Object;)V"));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.aluImm(Alu.ADD, true, RSP, 8);
    }

    // ── Calls ─────────────────────────────────────────────────────────────────

    private void emitCallInsn(Insn ins) {
        ClassPool.ResolvedMethod m = (ClassPool.ResolvedMethod) ins.extra;
        switch (ins.op) {
            case CALL_STATIC, CALL_DYNAMIC -> {
                ensureInitialized(m.ownerName(), ins);
                int slots = pushCallArgs(ins.args);
                a.call(program.requireMethod(m));
                recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
                finishCall(ins, slots);
            }
            case CALL_SPECIAL -> {
                program.requireClass(m.ownerName());
                if (!"<init>".equals(m.name()) && !ins.nonNull) {
                    loadTo(ins.args[0], RAX);
                    nullCheck(RAX, ins);
                }
                int slots = pushCallArgs(ins.args);
                a.call(program.requireMethod(m));
                recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
                finishCall(ins, slots);
            }
            case CALL_VIRTUAL -> {
                if (m.owner().flags().has(AccessFlag.INTERFACE)) {
                    emitInterfaceCall(m.ownerName(), ins);
                    return;
                }
                boolean exact = m.is(AccessFlag.PRIVATE) || m.is(AccessFlag.FINAL)
                        || m.owner().flags().has(AccessFlag.FINAL) || !pool.isOverridden(m);
                program.requireClass(m.ownerName());
                if (!ins.nonNull) {
                    loadTo(ins.args[0], RAX);
                    nullCheck(RAX, ins);
                }
                int slots = pushCallArgs(ins.args);
                if (exact) {
                    a.call(program.requireMethod(m));
                } else {
                    int vslot = program.vtables().slot(ins.owner, ins.name, ins.descriptor);
                    program.requireVirtual(ins.owner, ins.name, ins.descriptor);
                    a.load(8, false, RAX, Mem.at(RSP, 8 * (slots - 1)));
                    a.load(8, false, RAX, Mem.at(RAX));
                    a.call(Mem.at(RAX, Layouts.TIB_VTABLE + 8 * vslot));
                }
                recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
                finishCall(ins, slots);
            }
            case CALL_INTERFACE -> {
                if (m.is(AccessFlag.PRIVATE)) {
                    if (!ins.nonNull) {
                        loadTo(ins.args[0], RAX);
                        nullCheck(RAX, ins);
                    }
                    int slots = pushCallArgs(ins.args);
                    a.call(program.requireMethod(m));
                    recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
                    finishCall(ins, slots);
                } else {
                    emitInterfaceCall(ins.owner, ins);
                }
            }
            default -> throw new IllegalStateException(ins.op.name());
        }
    }

    private void emitInterfaceCall(String iface, Insn ins) {
        int selector = program.requireInterfaceCall(iface, ins.name, ins.descriptor);
        if (!ins.nonNull) {
            loadTo(ins.args[0], RAX);
            nullCheck(RAX, ins);
        }
        int slots = pushCallArgs(ins.args);
        a.load(8, false, RAX, Mem.at(RSP, 8 * (slots - 1)));
        a.load(8, false, RAX, Mem.at(RAX));
        a.load(8, false, RAX, Mem.at(RAX, Layouts.TIB_ITABLE));
        a.call(Mem.at(RAX, 8 * selector));
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        finishCall(ins, slots);
    }

    private int pushCallArgs(Value[] args) {
        int slots = 0;
        for (Value v : args) {
            if (v.type.jvmSlots == 2) {
                if (v.location instanceof SpillLoc(int off)) {
                    a.push(Mem.at(RBP, off));
                    a.push(Mem.at(RBP, off));
                } else {
                    Reg r = regOf(v, RAX);
                    a.push(r);
                    a.push(r);
                }
                slots += 2;
            } else {
                pushSingleSlot(v);
                slots += 1;
            }
        }
        return slots;
    }

    private void pushSingleSlot(Value v) {
        if (v.isConstInt()) {
            a.pushImm(v.constInt());
        } else if (v.def != null && v.def.op == Op.CONST_NULL) {
            a.pushImm(0);
        } else if (v.def != null && v.def.op == Op.CONST_FLOAT) {
            a.pushImm((int) v.def.imm);
        } else if (v.location instanceof SpillLoc(int off)) {
            a.push(Mem.at(RBP, off));
        } else if (v.location instanceof RegLoc(Reg r)) {
            a.push(r);
        } else {
            loadTo(v, RAX);
            a.push(RAX);
        }
    }

    private void finishCall(Insn ins, int slots) {
        if (slots > 0) {
            a.aluImm(Alu.ADD, true, RSP, 8 * slots);
        }
        if (ins.result != null) {
            storeFrom(RAX, ins.result);
        }
    }

    // ── Branches, switches, returns ───────────────────────────────────────────

    private void emitConditionalBranch(Block block, Insn ins, Block nextBlock) {
        if (ins.target == ins.fallthrough) {
            if (ins.backEdge) {
                emitPreemptionPoll(ins);
            }
            resolvePhis(block, ins.target);
            if (ins.target != nextBlock) {
                jumpBlock(ins.target);
            }
            return;
        }
        if (ins.backEdge) {
            emitPreemptionPoll(ins);
        }
        Cond cond = ins.cond;
        switch (ins.op) {
            case IF_ZERO -> emitTestZero(ins.args[0], false);
            case IF_NULL -> emitTestZero(ins.args[0], true);
            case IF_CMP -> cond = emitCompare(ins.args[0], ins.args[1], ins.args[0].type == Type.REF, cond);
            case IF_LONG_CMP -> cond = emitCompare(ins.args[0], ins.args[1], true, cond);
            case IF_TEST -> emitTest(ins.args[0], ins.args[1], ins.args[0].type.wide);
            default -> throw new IllegalStateException();
        }
        if (ins.target == nextBlock) {
            jccBlock(invert(cond), ins.fallthrough);
        } else {
            jccBlock(cond, ins.target);
            if (ins.fallthrough != nextBlock) {
                jumpBlock(ins.fallthrough);
            }
        }
    }

    private void emitTestZero(Value v, boolean wide) {
        if (v.location instanceof SpillLoc(int off)) {
            a.aluImm(Alu.CMP, wide, Mem.at(RBP, off), 0);
        } else {
            Reg r = regOf(v, RAX);
            a.test(wide, r, r);
        }
    }

    private void emitTest(Value lhs, Value rhs, boolean wide) {
        if (isImm32(lhs, wide) && !isImm32(rhs, wide)) {
            Value tmp = lhs;
            lhs = rhs;
            rhs = tmp;
        }
        if (isImm32(rhs, wide)) {
            int imm = imm32(rhs, wide);
            if (lhs.location instanceof SpillLoc(int off)) {
                a.testImm(wide, Mem.at(RBP, off), imm);
            } else {
                a.testImm(wide, regOf(lhs, RAX), imm);
            }
            return;
        }
        Reg rl = regOf(lhs, RAX);
        Reg rr = regOf(rhs, RCX);
        a.test(wide, rl, rr);
    }

    private Cond emitCompare(Value lhs, Value rhs, boolean wide, Cond cond) {
        if (isImm32(lhs, wide) && !isImm32(rhs, wide)) {
            Value tmp = lhs;
            lhs = rhs;
            rhs = tmp;
            cond = swap(cond);
        }
        if (isImm32(rhs, wide)) {
            int imm = imm32(rhs, wide);
            if (lhs.location instanceof SpillLoc(int off)) {
                a.aluImm(Alu.CMP, wide, Mem.at(RBP, off), imm);
                return cond;
            }
            Reg rl = regOf(lhs, RAX);
            if (imm == 0) {
                a.test(wide, rl, rl);
            } else {
                a.aluImm(Alu.CMP, wide, rl, imm);
            }
            return cond;
        }
        if (lhs.location instanceof RegLoc(Reg rl) && rhs.location instanceof SpillLoc(int off)) {
            a.alu(Alu.CMP, wide, rl, Mem.at(RBP, off));
            return cond;
        }
        if (lhs.location instanceof SpillLoc(int off) && rhs.location instanceof RegLoc(Reg rr)) {
            a.alu(Alu.CMP, wide, Mem.at(RBP, off), rr);
            return cond;
        }
        Reg rl = regOf(lhs, RAX);
        Reg rr = regOf(rhs, RCX);
        a.alu(Alu.CMP, wide, rl, rr);
        return cond;
    }

    private void jumpBlock(Block target) {
        X64.Label lbl = blockLabel(target);
        if (lbl.isBound()) {
            int delta = lbl.position() - (a.position() + 2);
            if (delta == (byte) delta) {
                a.jmpShort(lbl);
                return;
            }
        }
        a.jmp(lbl);
    }

    private void jccBlock(Cond cond, Block target) {
        X64.Label lbl = blockLabel(target);
        if (lbl.isBound()) {
            int delta = lbl.position() - (a.position() + 2);
            if (delta == (byte) delta) {
                a.jccShort(cond, lbl);
                return;
            }
        }
        a.jcc(cond, lbl);
    }

    private static Cond swap(Cond c) {
        return switch (c) {
            case E -> Cond.E;
            case NE -> Cond.NE;
            case L -> Cond.G;
            case GE -> Cond.LE;
            case G -> Cond.L;
            case LE -> Cond.GE;
            default -> throw new IllegalArgumentException(c.name());
        };
    }

    private static Cond invert(Cond c) {
        return switch (c) {
            case E -> Cond.NE;
            case NE -> Cond.E;
            case L -> Cond.GE;
            case GE -> Cond.L;
            case G -> Cond.LE;
            case LE -> Cond.G;
            default -> throw new IllegalArgumentException(c.name());
        };
    }

    private void emitTableSwitch(Insn ins) {
        if (ins.backEdge) {
            emitPreemptionPoll(ins);
        }
        X64.Label table = new X64.Label();
        loadTo(ins.args[0], RAX);
        a.aluImm(Alu.SUB, false, RAX, ins.switchLow);
        a.aluImm(Alu.CMP, false, RAX, ins.switchTargets.length - 1);
        jccBlock(Cond.A, ins.target);
        a.lea(RCX, table);
        a.load(4, true, RAX, Mem.at(RCX, RAX, 4, 0));
        a.alu(Alu.ADD, true, RAX, RCX);
        a.jmp(RAX);
        a.bind(table);
        for (Block t : ins.switchTargets) {
            a.tableEntry(table, blockLabel(t));
        }
    }

    private void emitLookupSwitch(Insn ins) {
        if (ins.backEdge) {
            emitPreemptionPoll(ins);
        }
        Reg key = regOf(ins.args[0], RAX);
        for (int i = 0; i < ins.switchKeys.length; i++) {
            a.aluImm(Alu.CMP, false, key, ins.switchKeys[i]);
            jccBlock(Cond.E, ins.switchTargets[i]);
        }
        jumpBlock(ins.target);
    }

    private void emitReturn(Insn ins) {
        if (fn.synchronizedMethod) {
            a.push(MONITOR_SLOT);
            a.call(program.requireMethod(RUNTIME, "monitorExit", "(Ljava/lang/Object;)V"));
            recordSafepoint(ins.args.length > 0 ? List.of(ins.args[0]) : null, ins.handlerRefLocals, null);
            a.aluImm(Alu.ADD, true, RSP, 8);
        }
        if (ins.args.length > 0) {
            loadTo(ins.args[0], RAX);
        }
        a.leave();
        a.ret();
    }

    /**
     * Loop back-edge preemption poll: fast path is a single cmp + jne with zero register clobbers;
     * cold path saves every live allocatable GPR on the stack, records pushed REF offsets in the
     * safepoint, calls the overflow/preempt stub, and restores them.
     */
    private void emitPreemptionPoll(Insn ins) {
        program.requireStackOverflowStub();
        X64.Label ok = new X64.Label();
        a.aluImm(Alu.CMP, true, Compiler.STACK_LIMIT, Compiler.PREEMPT);

        List<Value> live = alloc.liveBefore().get(ins);
        List<Reg> savedRegs = new ArrayList<>();
        List<Integer> savedXmms = new ArrayList<>();
        List<Integer> pushedRefOffsets = new ArrayList<>();
        if (live != null) {
            Set<Reg> seen = new LinkedHashSet<>();
            Set<Integer> seenXmms = new LinkedHashSet<>();
            for (Value v : live) {
                if (v.location instanceof RegLoc(Reg r) && seen.add(r)) {
                    savedRegs.add(r);
                    if (v.type.ref) {
                        pushedRefOffsets.add(-8 * (fn.frameSlots + savedRegs.size()));
                    }
                } else if (v.location instanceof XmmLoc(int x) && seenXmms.add(x)) {
                    savedXmms.add(x);
                }
            }
        }
        int maxColdBytes = savedRegs.size() * 4 + savedXmms.size() * 12 + 5;
        if (maxColdBytes <= 127) {
            a.jccShort(Cond.NE, ok);
        } else {
            a.jcc(Cond.NE, ok);
        }
        for (Reg r : savedRegs) {
            a.push(r);
        }
        for (int x : savedXmms) {
            a.movFromXmm(true, RAX, x);
            a.push(RAX);
        }
        a.call(Compiler.STACK_OVERFLOW);
        recordSafepoint(live, ins.handlerRefLocals, pushedRefOffsets);
        for (int i = savedXmms.size() - 1; i >= 0; i--) {
            a.pop(RAX);
            a.movToXmm(true, savedXmms.get(i), RAX);
        }
        for (int i = savedRegs.size() - 1; i >= 0; i--) {
            a.pop(savedRegs.get(i));
        }
        a.bind(ok);
    }

    // ── Parallel phi resolution ───────────────────────────────────────────────

    private static final class PendingMove {
        final Location dst;
        Location src;
        final boolean dbl;

        PendingMove(Location dst, Location src, boolean dbl) {
            this.dst = dst;
            this.src = src;
            this.dbl = dbl;
        }
    }

    private void resolvePhis(Block from, Block to) {
        if (to.phis.isEmpty()) {
            return;
        }
        List<PendingMove> regMoves = new ArrayList<>();
        List<Map.Entry<Location, Value>> constMoves = new ArrayList<>();
        for (Phi phi : to.phis) {
            Value src = phi.inputs.get(from);
            if (src == null) {
                continue;
            }
            Location dst = phi.result.location;
            if (src.isRematerializable()) {
                constMoves.add(Map.entry(dst, src));
            } else if (!dst.equals(src.location)) {
                regMoves.add(new PendingMove(dst, src.location, phi.result.type.wide));
            }
        }
        // Emit non-constant parallel moves first (before constants can overwrite read locations).
        while (!regMoves.isEmpty()) {
            PendingMove ready = null;
            for (PendingMove m : regMoves) {
                boolean readByOther = false;
                for (PendingMove o : regMoves) {
                    if (o != m && o.src.equals(m.dst)) {
                        readByOther = true;
                        break;
                    }
                }
                if (!readByOther) {
                    ready = m;
                    break;
                }
            }
            if (ready != null) {
                emitMoveLoc(ready.dst, ready.src, ready.dbl);
                regMoves.remove(ready);
            } else {
                // Pure cycle: save one dst into RAX (or xmm0 for XMM cycles) and rewrite reads of it.
                PendingMove victim = regMoves.getFirst();
                Location saved = victim.dst;
                Location scratch;
                if (saved instanceof XmmLoc(int sx)) {
                    a.movXmm(0, sx);
                    scratch = new XmmLoc(0);
                } else {
                    loadLoc(saved, RAX, victim.dbl);
                    scratch = new RegLoc(RAX);
                }
                for (PendingMove o : regMoves) {
                    if (o.src.equals(saved)) {
                        o.src = scratch;
                    }
                }
            }
        }
        // Now materialize any constant phi inputs into their destination locations.
        for (Map.Entry<Location, Value> e : constMoves) {
            Location dst = e.getKey();
            Value src = e.getValue();
            if (dst instanceof RegLoc(Reg r)) {
                loadTo(src, r);
            } else if (dst instanceof XmmLoc(int x)) {
                loadToXmm(src, x, RAX);
            } else {
                loadTo(src, RAX);
                storeLoc(RAX, dst, src.type.wide);
            }
        }
    }

    private void emitMoveLoc(Location dst, Location src, boolean dbl) {
        if (dst.equals(src)) {
            return;
        }
        if (dst instanceof RegLoc(Reg dr)) {
            if (src instanceof RegLoc(Reg sr)) {
                a.mov(dr, sr);
            } else if (src instanceof SpillLoc(int off)) {
                a.load(8, false, dr, Mem.at(RBP, off));
            } else if (src instanceof XmmLoc(int sx)) {
                a.movFromXmm(dbl, dr, sx);
            }
        } else if (dst instanceof XmmLoc(int dx)) {
            if (src instanceof XmmLoc(int sx)) {
                a.movXmm(dx, sx);
            } else if (src instanceof SpillLoc(int off)) {
                a.loadXmm(dbl, dx, Mem.at(RBP, off));
            } else if (src instanceof RegLoc(Reg sr)) {
                a.movToXmm(dbl, dx, sr);
            }
        } else if (dst instanceof SpillLoc(int doff)) {
            if (src instanceof RegLoc(Reg sr)) {
                a.store(8, Mem.at(RBP, doff), sr);
            } else if (src instanceof XmmLoc(int sx)) {
                a.storeXmm(dbl, Mem.at(RBP, doff), sx);
            } else if (src instanceof SpillLoc(int soff)) {
                // Use RCX so RAX and xmm0 remain safe during cycle-breaking.
                a.load(8, false, RCX, Mem.at(RBP, soff));
                a.store(8, Mem.at(RBP, doff), RCX);
            }
        }
    }

    private void loadLoc(Location loc, Reg dst, boolean dbl) {
        if (loc instanceof RegLoc(Reg r)) {
            if (r != dst) {
                a.mov(dst, r);
            }
        } else if (loc instanceof XmmLoc(int x)) {
            a.movFromXmm(dbl, dst, x);
        } else if (loc instanceof SpillLoc(int off)) {
            a.load(8, false, dst, Mem.at(RBP, off));
        }
    }

    private void storeLoc(Reg src, Location loc, boolean dbl) {
        if (loc instanceof RegLoc(Reg r)) {
            if (r != src) {
                a.mov(r, src);
            }
        } else if (loc instanceof XmmLoc(int x)) {
            a.movToXmm(dbl, x, src);
        } else if (loc instanceof SpillLoc(int off)) {
            a.store(8, Mem.at(RBP, off), src);
        }
    }

    // ── Magic intrinsics ──────────────────────────────────────────────────────

    private void emitMagic(Insn ins) {
        String name = ins.name;
        Value[] args = ins.args;
        switch (name) {
            case "outb" -> portOut(1, args);
            case "outw" -> portOut(2, args);
            case "outl" -> portOut(4, args);
            case "inb" -> portIn(1, args, ins.result);
            case "inw" -> portIn(2, args, ins.result);
            case "inl" -> portIn(4, args, ins.result);
            case "peekByte" -> peek(1, args[0], ins.result);
            case "peekShort" -> peek(2, args[0], ins.result);
            case "peekInt" -> peek(4, args[0], ins.result);
            case "peekLong" -> peek(8, args[0], ins.result);
            case "pokeByte" -> poke(1, args[0], args[1]);
            case "pokeShort" -> poke(2, args[0], args[1]);
            case "pokeInt" -> poke(4, args[0], args[1]);
            case "pokeLong" -> poke(8, args[0], args[1]);
            case "copyMemory" -> emitCopyMemory(args);
            case "zeroMemoryWords" -> {
                loadMultiple(args[0], Reg.RDI, args[1], RCX);
                a.movImm32(RAX, 0);
                a.repStosq();
            }
            case "fillMemory" -> emitFillMemory(args);
            case "sqrt" -> {
                int sx = xmmOf(args[0], 0, RAX);
                int d = dstXmm(ins.result, 0);
                a.sse(Sse.SQRT, true, d, sx);
                finishXmmDst(ins.result, d);
            }
            case "heapArenaStart" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.HEAP_ARENA));
                finishDst(ins.result, d);
            }
            case "heapArenaEnd" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.HEAP_ARENA, Compiler.HEAP_ARENA_SIZE));
                finishDst(ins.result, d);
            }
            case "interruptStubs" -> {
                ensureInitialized(Compiler.INTERRUPTS, ins);
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(program.requireInterruptStubs()));
                finishDst(ins.result, d);
            }
            case "loadSegments" -> {
                loadMultiple(args[0], RCX, args[1], RAX);
                for (int sreg : new int[] {3, 0, 2, 4}) {
                    a.movToSegment(sreg, RAX);
                }
                X64.Label reloaded = new X64.Label();
                a.push(RCX);
                a.lea(RAX, reloaded);
                a.push(RAX);
                a.retfq();
                a.bind(reloaded);
            }
            case "loadTaskRegister" -> {
                Reg r = regOf(args[0], RAX);
                a.ltr(r);
            }
            case "cpuBlock" -> {
                Reg d = dstReg(ins.result, RAX);
                a.load(8, false, d, Compiler.CPU_SELF);
                finishDst(ins.result, d);
            }
            case "cpuIndex" -> {
                Reg d = dstReg(ins.result, RAX);
                a.load(4, false, d, Compiler.CPU_INDEX);
                finishDst(ins.result, d);
            }
            case "exchangeInt" -> {
                Reg addr = regOf(args[0], RCX);
                loadTo(args[1], RAX);
                a.xchg(false, Mem.at(addr), RAX);
                storeFrom(RAX, ins.result);
            }
            case "compareAndExchangeLong" -> {
                loadTo(args[0], RDX);
                loadTo(args[1], RAX);
                loadTo(args[2], RCX);
                a.lockCmpxchg(true, Mem.at(RDX), RCX);
                storeFrom(RAX, ins.result);
            }
            case "stackLimit" -> {
                Reg d = dstReg(ins.result, RAX);
                a.load(8, false, d, Compiler.STACK_LIMIT);
                finishDst(ins.result, d);
            }
            case "setStackLimit" -> {
                Reg r = regOf(args[0], RAX);
                a.store(8, Compiler.STACK_LIMIT, r);
            }
            case "loadIdt" -> {
                Reg r = regOf(args[0], RAX);
                a.lidt(Mem.at(r));
            }
            case "loadGdt" -> {
                Reg r = regOf(args[0], RAX);
                a.lgdt(Mem.at(r));
            }
            case "readCr0", "readCr2", "readCr3", "readCr4" -> {
                Reg d = dstReg(ins.result, RAX);
                a.readCr(name.charAt(6) - '0', d);
                finishDst(ins.result, d);
            }
            case "writeCr0", "writeCr3", "writeCr4" -> {
                Reg r = regOf(args[0], RAX);
                a.writeCr(name.charAt(7) - '0', r);
            }
            case "invalidatePage" -> {
                Reg r = regOf(args[0], RAX);
                a.invlpg(Mem.at(r));
            }
            case "fxsave" -> {
                Reg r = regOf(args[0], RAX);
                a.fxsave(Mem.at(r));
            }
            case "fxrstor" -> {
                Reg r = regOf(args[0], RAX);
                a.fxrstor(Mem.at(r));
            }
            case "readMsr" -> {
                loadTo(args[0], RCX);
                a.rdmsr();
                combineEdxEax(ins.result);
            }
            case "writeMsr" -> {
                loadTo(args[0], RCX);
                loadTo(args[1], RAX);
                a.mov(RDX, RAX);
                a.shiftImm(Shift.SHR, true, RDX, 32);
                a.wrmsr();
            }
            case "readTimestamp" -> {
                a.rdtsc();
                combineEdxEax(ins.result);
            }
            case "flags" -> {
                a.pushfq();
                Reg d = dstReg(ins.result, RAX);
                a.pop(d);
                finishDst(ins.result, d);
            }
            case "cpuid" -> {
                loadMultiple(args[0], RAX, args[1], RCX, args[2], RSI);
                a.cpuid();
                a.store(4, Mem.at(RSI), RAX);
                a.store(4, Mem.at(RSI, 4), Reg.RBX);
                a.store(4, Mem.at(RSI, 8), RCX);
                a.store(4, Mem.at(RSI, 12), RDX);
            }
            case "breakpoint" -> a.int3();
            case "syscall" -> {
                loadMultiple(args[0], RAX, args[1], Reg.RDI, args[2], RSI, args[3], RDX,
                        args[4], Reg.R10, args[5], Reg.R8, args[6], Reg.R9);
                a.syscall();
                storeFrom(RAX, ins.result);
            }
            case "resetStackLimit" -> {
                a.load(8, false, RAX, Compiler.STACK_BASE);
                a.lea(RAX, Mem.at(RAX, Compiler.STACK_RESERVE));
                a.store(8, Compiler.STACK_LIMIT, RAX);
            }
            case "stackBase" -> {
                Reg d = dstReg(ins.result, RAX);
                a.load(8, false, d, Compiler.STACK_BASE);
                finishDst(ins.result, d);
            }
            case "setStackBase" -> {
                Reg r = regOf(args[0], RAX);
                a.store(8, Compiler.STACK_BASE, r);
            }
            case "requestPreemption" -> {
                X64.Label done = new X64.Label();
                a.load(8, false, RAX, Compiler.STACK_LIMIT);
                a.test(true, RAX, RAX);
                a.jccShort(Cond.E, done);
                a.aluImm(Alu.CMP, true, RAX, Compiler.PREEMPT);
                a.jccShort(Cond.E, done);
                a.store(8, Compiler.STACK_LIMIT_SAVED, RAX);
                a.movImm64(RAX, Compiler.PREEMPT);
                a.store(8, Compiler.STACK_LIMIT, RAX);
                a.bind(done);
            }
            case "cancelPreemption" -> {
                X64.Label done = new X64.Label();
                a.aluImm(Alu.CMP, true, Compiler.STACK_LIMIT, Compiler.PREEMPT);
                a.jccShort(Cond.NE, done);
                a.load(8, false, RAX, Compiler.STACK_LIMIT_SAVED);
                a.store(8, Compiler.STACK_LIMIT, RAX);
                a.bind(done);
            }
            case "switchStack" -> {
                loadMultiple(args[0], Reg.RDI, args[1], RSI);
                a.push(RBP);
                a.store(8, Mem.at(Reg.RDI), RSP);
                a.mov(RSP, RSI);
                a.pop(RBP);
            }
            case "enterUser" -> emitEnterUser(false, ins);
            case "enterUserWith" -> emitEnterUser(true, ins);
            case "leaveUser" -> {
                loadMultiple(args[0], RCX, args[1], RAX);
                a.mov(RSP, RCX);
                a.pop(RBP);
                a.ret();
            }
            case "setKernelStack" -> {
                Reg top = regOf(args[0], RAX);
                setKernelStack(top);
            }
            case "syscallEntry" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(program.requireSyscallEntry()));
                finishDst(ins.result, d);
            }
            case "copyUserMemory" -> {
                loadMultiple(args[0], Reg.RDI, args[1], RSI, args[2], RCX);
                a.call(program.requireUserAccess(Compiler.USER_COPY));
                storeFrom(RAX, ins.result);
            }
            case "loadUserInt" -> {
                loadTo(args[0], Reg.RDI);
                a.call(program.requireUserAccess(Compiler.USER_LOAD_INT));
                storeFrom(RAX, ins.result);
            }
            case "userAccessFixups" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(program.requireUserAccess(Compiler.USER_FIXUPS)));
                finishDst(ins.result, d);
            }
            case "apEntry" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(program.requireApEntry()));
                finishDst(ins.result, d);
            }
            case "cloneThread" -> {
                X64.Label parent = new X64.Label();
                loadMultiple(args[0], Reg.RDI, args[1], RSI, args[2], RDX, args[3], Reg.R10);
                a.alu(Alu.XOR, false, Reg.R8, Reg.R8);
                a.movImm32(RAX, CLONE);
                a.syscall();
                a.test(true, RAX, RAX);
                a.jccShort(Cond.NE, parent);
                a.jmp(program.requireUserThreadEntry());
                a.bind(parent);
                storeFrom(RAX, ins.result);
            }
            case "threadEntry" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(program.requireThreadEntry()));
                finishDst(ins.result, d);
            }
            case "resumeAt" -> {
                loadMultiple(args[0], RAX, args[1], Reg.R9, args[2], Reg.R8, args[3], RDX);
                a.mov(RBP, Reg.R8);
                a.mov(RSP, Reg.R9);
                a.push(RDX);
                a.jmp(RAX);
            }
            case "framePointer" -> {
                Reg d = dstReg(ins.result, RAX);
                a.mov(d, RBP);
                finishDst(ins.result, d);
            }
            case "gcStaticRoots" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.GC_STATIC_ROOTS));
                finishDst(ins.result, d);
            }
            case "gcImageRoots" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.GC_IMAGE_ROOTS));
                finishDst(ins.result, d);
            }
            case "imageLayout" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.IMAGE_LAYOUT));
                finishDst(ins.result, d);
            }
            case "methodTable" -> {
                Reg d = dstReg(ins.result, RAX);
                a.lea(d, Mem.rip(Compiler.METHOD_TABLE));
                finishDst(ins.result, d);
            }
            case "halt" -> a.hlt();
            case "disableInterrupts" -> a.cli();
            case "enableInterrupts" -> a.sti();
            case "pause" -> a.pause();
            case "memoryFence" -> a.mfence();
            default -> throw new CompileException(method.ownerName() + "." + method.name() + method.descriptor()
                    + ": unknown intrinsic " + MAGIC + "." + name);
        }
    }

    /** Loads pairs of (Value, Reg) safely via stack if any source reg conflicts with an earlier target reg. */
    private void loadMultiple(Object... pairs) {
        int n = pairs.length / 2;
        Value[] vals = new Value[n];
        Reg[] regs = new Reg[n];
        for (int i = 0; i < n; i++) {
            vals[i] = (Value) pairs[2 * i];
            regs[i] = (Reg) pairs[2 * i + 1];
        }
        // Push any register-held values that would be clobbered before being read, or just push all and pop.
        for (int i = 0; i < n; i++) {
            loadTo(vals[i], RAX);
            a.push(RAX);
        }
        for (int i = n - 1; i >= 0; i--) {
            a.pop(regs[i]);
        }
    }

    private void emitEnterUser(boolean withRegisters, Insn ins) {
        if (withRegisters) {
            loadMultiple(ins.args[0], Reg.RDI, ins.args[1], RSI, ins.args[2], Reg.R8);
        } else {
            loadMultiple(ins.args[0], Reg.RDI, ins.args[1], RSI);
        }
        X64.Label resume = new X64.Label();
        a.mov(RDX, RSP);
        a.aluImm(Alu.AND, true, RSP, -16);
        a.push(RDX);
        a.push(RDX);
        a.lea(RAX, resume);
        a.push(RAX);
        a.push(RBP);
        setKernelStack(RSP);
        a.pushImm(Compiler.USER_DATA);
        a.push(RSI);
        a.pushImm(INTERRUPT_FLAG);
        a.pushImm(Compiler.USER_CODE);
        a.push(Reg.RDI);
        a.swapgs();
        if (withRegisters) {
            a.mov(RAX, Reg.R8);
            for (int i = 0; i < FRAME_REGISTERS.length; i++) {
                if (FRAME_REGISTERS[i] != RAX) {
                    a.load(8, false, FRAME_REGISTERS[i], Mem.at(RAX, 8 * i));
                }
            }
            a.load(8, false, RAX, Mem.at(RAX, 8 * (FRAME_REGISTERS.length - 1)));
        } else {
            for (Reg r : Reg.values()) {
                if (r != RSP) {
                    a.alu(Alu.XOR, false, r, r);
                }
            }
        }
        a.iretq();
        a.bind(resume);
        recordSafepoint(alloc.liveAfter().get(ins), ins.handlerRefLocals, null);
        a.load(8, false, RSP, Mem.at(RSP, 8));
        storeFrom(RAX, ins.result);
    }

    private void setKernelStack(Reg top) {
        a.store(8, Compiler.CPU_KERNEL_STACK, top);
        a.load(8, false, RCX, Compiler.CPU_TSS);
        a.store(8, Mem.at(RCX, Compiler.TSS_RSP0), top);
    }

    private void emitCopyMemory(Value[] args) {
        loadMultiple(args[0], Reg.RDI, args[1], RSI, args[2], RCX);
        X64.Label forward = new X64.Label();
        X64.Label bytes = new X64.Label();
        X64.Label done = new X64.Label();
        a.alu(Alu.CMP, true, Reg.RDI, RSI);
        a.jccShort(Cond.E, done);
        a.jccShort(Cond.BE, forward);
        a.mov(RDX, Reg.RDI);
        a.alu(Alu.SUB, true, RDX, RSI);
        a.alu(Alu.CMP, true, RDX, RCX);
        a.jccShort(Cond.AE, forward);

        a.lea(RSI, Mem.at(RSI, RCX, 1, -1));
        a.lea(Reg.RDI, Mem.at(Reg.RDI, RCX, 1, -1));
        a.mov(RDX, RCX);
        a.aluImm(Alu.AND, true, RCX, 7);
        a.std();
        a.repMovsb();
        a.aluImm(Alu.SUB, true, RSI, 7);
        a.aluImm(Alu.SUB, true, Reg.RDI, 7);
        a.mov(RCX, RDX);
        a.shiftImm(Shift.SHR, true, RCX, 3);
        a.repMovsq();
        a.cld();
        a.jmpShort(done);
        a.bind(forward);
        a.aluImm(Alu.CMP, true, RCX, 8);
        a.jccShort(Cond.B, bytes);
        a.mov(RDX, RCX);
        a.shiftImm(Shift.SHR, true, RCX, 3);
        a.repMovsq();
        a.mov(RCX, RDX);
        a.aluImm(Alu.AND, true, RCX, 7);
        a.bind(bytes);
        a.repMovsb();
        a.bind(done);
    }

    private void emitFillMemory(Value[] args) {
        loadMultiple(args[0], Reg.RDI, args[1], RAX, args[2], RCX);
        X64.Label tail = new X64.Label();
        a.aluImm(Alu.CMP, true, RCX, 8);
        a.jccShort(Cond.B, tail);
        a.mov(RDX, RCX);
        a.movzx8(RAX, RAX);
        a.movImm64(Reg.R8, 0x0101_0101_0101_0101L);
        a.imul(true, RAX, Reg.R8);
        a.shiftImm(Shift.SHR, true, RCX, 3);
        a.repStosq();
        a.mov(RCX, RDX);
        a.aluImm(Alu.AND, true, RCX, 7);
        a.bind(tail);
        a.repStosb();
    }

    private void combineEdxEax(Value result) {
        a.mov32(RAX, RAX);
        a.shiftImm(Shift.SHL, true, RDX, 32);
        a.alu(Alu.OR, true, RAX, RDX);
        storeFrom(RAX, result);
    }

    private void portOut(int width, Value[] args) {
        loadTo(args[0], RDX);
        loadTo(args[1], RAX);
        a.out(width);
    }

    private void portIn(int width, Value[] args, Value result) {
        loadTo(args[0], RDX);
        a.in(width);
        if (width == 1) {
            a.movzx8(RAX, RAX);
        } else if (width == 2) {
            a.movzx16(RAX, RAX);
        }
        storeFrom(RAX, result);
    }

    private void peek(int width, Value addr, Value result) {
        Reg aReg = regOf(addr, RAX);
        Reg d = dstReg(result, RAX);
        a.load(width, true, d, Mem.at(aReg));
        finishDst(result, d);
    }

    private void poke(int width, Value addr, Value val) {
        Reg aReg = regOf(addr, RAX);
        Reg vReg = regOf(val, RDX);
        a.store(width, Mem.at(aReg), vReg);
    }

    // ── Runtime checks & class init ───────────────────────────────────────────

    private void ensureInitialized(String type, Insn ins) {
        program.requireClass(type);
        if (!program.needsInit(type) || pool.isSubclass(method.ownerName(), type)) {
            return;
        }
        String initializer = program.requireInitializer(type);
        X64.Label done = new X64.Label();
        a.cmpByte(Mem.rip("initialized:" + type), Compiler.INITIALIZED);
        a.jccShort(Cond.E, done);
        a.call(initializer);
        recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
        a.bind(done);
    }

    private void nullCheck(Reg r, Insn ins) {
        X64.Label ok = new X64.Label();
        a.test(true, r, r);
        a.jccShort(Cond.NE, ok);
        a.call(program.requireMethod(RUNTIME, "nullPointer", "()V"));
        recordSafepoint(alloc.liveBefore().get(ins), ins.handlerRefLocals, null);
        a.bind(ok);
    }

    // ── Low-level value helpers ───────────────────────────────────────────────

    private void loadTo(Value v, Reg dst) {
        if (v.def != null) {
            switch (v.def.op) {
                case CONST_INT, CONST_FLOAT -> {
                    int val = (int) v.def.imm;
                    if (val == 0) {
                        a.alu(Alu.XOR, false, dst, dst);
                    } else {
                        a.movImm32(dst, val);
                    }
                    return;
                }
                case CONST_LONG, CONST_DOUBLE -> {
                    long val = v.def.imm;
                    if (val == 0L) {
                        a.alu(Alu.XOR, false, dst, dst);
                    } else {
                        a.movImm64(dst, val);
                    }
                    return;
                }
                case CONST_NULL -> {
                    a.alu(Alu.XOR, false, dst, dst);
                    return;
                }
                case CONST_STRING, CONST_CLASS -> {
                    a.lea(dst, Mem.rip(v.def.str));
                    return;
                }
                default -> { }
            }
        }
        if (v.type == Type.FLOAT && v.location instanceof SpillLoc(int off)) {
            a.load(4, false, dst, Mem.at(RBP, off));
            return;
        }
        loadLoc(v.location, dst, v.type.wide);
    }

    private void storeFrom(Reg src, Value dst) {
        storeLoc(src, dst.location, dst.type.wide);
    }

    private void loadToXmm(Value v, int dst, Reg gprScratch) {
        if (v.def != null) {
            switch (v.def.op) {
                case CONST_FLOAT -> {
                    int bits = (int) v.def.imm;
                    if (bits == 0) {
                        a.xorXmm(dst, dst);
                    } else {
                        a.movImm32(gprScratch, bits);
                        a.movToXmm(false, dst, gprScratch);
                    }
                    return;
                }
                case CONST_DOUBLE -> {
                    long bits = v.def.imm;
                    if (bits == 0L) {
                        a.xorXmm(dst, dst);
                    } else {
                        a.movImm64(gprScratch, bits);
                        a.movToXmm(true, dst, gprScratch);
                    }
                    return;
                }
                default -> { }
            }
        }
        if (v.location instanceof XmmLoc(int x)) {
            if (x != dst) {
                a.movXmm(dst, x);
            }
        } else if (v.location instanceof SpillLoc(int off)) {
            a.loadXmm(v.type.wide, dst, Mem.at(RBP, off));
        } else {
            throw new IllegalStateException("expected XMM or spill location for " + v + ", got " + v.location);
        }
    }

    private int xmmOf(Value v, int scratch, Reg gprScratch) {
        if (v.location instanceof XmmLoc(int x)) {
            return x;
        }
        loadToXmm(v, scratch, gprScratch);
        return scratch;
    }

    private int dstXmm(Value dst, int scratch) {
        if (dst.location instanceof XmmLoc(int x)) {
            return x;
        }
        return scratch;
    }

    private void finishXmmDst(Value dst, int used) {
        if (dst.location instanceof SpillLoc(int off)) {
            a.storeXmm(dst.type.wide, Mem.at(RBP, off), used);
        }
    }

    private Reg regOf(Value v, Reg scratch) {
        if (v.location instanceof RegLoc(Reg r)) {
            return r;
        }
        loadTo(v, scratch);
        return scratch;
    }

    private Reg dstReg(Value dst, Reg scratch) {
        if (dst.location instanceof RegLoc(Reg r)) {
            return r;
        }
        return scratch;
    }

    private void finishDst(Value dst, Reg used) {
        if (dst.location instanceof SpillLoc(int off)) {
            a.store(8, Mem.at(RBP, off), used);
        }
    }

    private static boolean isImm32(Value v, boolean wide) {
        if (!wide) {
            return v.isConstInt();
        }
        return v.isConstLong() && v.constLong() == (int) v.constLong();
    }

    private static int imm32(Value v, boolean wide) {
        return wide ? (int) v.constLong() : v.constInt();
    }

    private static int arrayWidth(TypeKind kind) {
        return switch (kind) {
            case BYTE, BOOLEAN -> 1;
            case CHAR, SHORT -> 2;
            case INT, FLOAT -> 4;
            case LONG, DOUBLE, REFERENCE -> 8;
            default -> 0;
        };
    }

    private void recordExceptionTable(String symbol) {
        List<Compiler.Handler> handlers = new ArrayList<>();
        for (CatchRange c : fn.catches) {
            X64.Label start = bytecodeLabels.get(c.tryStart());
            X64.Label end = bytecodeLabels.get(c.tryEnd());
            X64.Label handler = bytecodeLabels.get(c.handler());
            if (start == null || !start.isBound() || end == null || !end.isBound()
                    || handler == null || !handler.isBound()) {
                continue;
            }
            handlers.add(new Compiler.Handler(start.position() - methodStart, end.position() - methodStart,
                    handler.position() - methodStart, c.catchType()));
        }
        if (!handlers.isEmpty()) {
            program.recordExceptionTable(symbol, 8 * fn.frameSlots, handlers);
        }
    }
}
