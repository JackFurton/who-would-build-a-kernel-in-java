package duke.compiler;

import duke.compiler.asm.Cond;
import duke.compiler.asm.Reg;
import java.lang.classfile.Label;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed SSA intermediate representation for one Java method. Every non-void instruction, parameter
 * and phi node defines a single {@link Value} with a fixed {@link Type}; control flow lives in a
 * CFG of {@link Block}s kept in original bytecode order so JVM exception ranges stay contiguous.
 */
final class SsaIr {

    enum Type {
        INT(false, false, 1),
        LONG(true, false, 2),
        FLOAT(false, false, 1),
        DOUBLE(true, false, 2),
        REF(true, true, 1),
        VOID(false, false, 0);

        final boolean wide;
        final boolean ref;
        final int jvmSlots;

        Type(boolean wide, boolean ref, int jvmSlots) {
            this.wide = wide;
            this.ref = ref;
            this.jvmSlots = jvmSlots;
        }

        boolean isFloat() {
            return this == FLOAT || this == DOUBLE;
        }

        static Type from(TypeKind kind) {
            return switch (kind) {
                case BOOLEAN, BYTE, SHORT, CHAR, INT -> INT;
                case LONG -> LONG;
                case FLOAT -> FLOAT;
                case DOUBLE -> DOUBLE;
                case REFERENCE -> REF;
                case VOID -> VOID;
            };
        }

        static Type fromDescriptor(String desc) {
            return switch (desc.charAt(0)) {
                case 'Z', 'B', 'C', 'S', 'I' -> INT;
                case 'J' -> LONG;
                case 'F' -> FLOAT;
                case 'D' -> DOUBLE;
                case 'V' -> VOID;
                default -> REF;
            };
        }
    }

    enum Op {
        // Definitions that live outside regular instructions.
        PARAM,
        PHI,

        // Constants and copies.
        CONST_INT,
        CONST_LONG,
        CONST_FLOAT,
        CONST_DOUBLE,
        CONST_NULL,
        CONST_STRING,
        CONST_CLASS,
        COPY,

        // Handler-live local memory slots (used only when the method has exception handlers).
        LOAD_LOCAL,
        STORE_LOCAL,
        CATCH_EXCEPTION,

        // Integer / long arithmetic and bitwise.
        IADD, ISUB, IMUL, IDIV, IREM, INEG, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
        LADD, LSUB, LMUL, LDIV, LREM, LNEG, LAND, LOR, LXOR, LSHL, LSHR, LUSHR,
        LCMP,

        // Float / double arithmetic and comparisons.
        FADD, FSUB, FMUL, FDIV, FREM, FNEG, FCMPL, FCMPG,
        DADD, DSUB, DMUL, DDIV, DREM, DNEG, DCMPL, DCMPG,

        // Conversions.
        I2L, L2I, I2B, I2C, I2S,
        I2F, I2D, L2F, L2D, F2D, D2F,
        F2I, F2L, D2I, D2L,

        // Objects, fields, arrays, type checks, monitors.
        GETSTATIC, PUTSTATIC, GETFIELD, PUTFIELD,
        ARRAY_LOAD, ARRAY_STORE, ARRAY_LENGTH,
        NEW_OBJECT, NEW_ARRAY, NEW_MULTI_ARRAY,
        INSTANCEOF, CHECKCAST,
        MONITOR_ENTER, MONITOR_EXIT,
        NULL_CHECK,

        // Calls and Magic intrinsics.
        CALL_STATIC, CALL_SPECIAL, CALL_VIRTUAL, CALL_INTERFACE, CALL_DYNAMIC,
        MAGIC,

        // Terminators.
        GOTO,
        IF_ZERO,
        IF_CMP,
        IF_LONG_CMP,
        IF_NULL,
        IF_TEST,
        TABLE_SWITCH,
        LOOKUP_SWITCH,
        RETURN,
        THROW
    }

    /** Storage assigned by linear scan: a GPR, an XMM register, or an rbp-relative stack slot. */
    sealed interface Location permits RegLoc, XmmLoc, SpillLoc {}

    record RegLoc(Reg reg) implements Location {
        @Override
        public String toString() {
            return reg.name();
        }
    }

    record XmmLoc(int xmm) implements Location {
        @Override
        public String toString() {
            return "xmm" + xmm;
        }
    }

    /** Offset from rbp in bytes (positive for incoming parameters, negative for frame slots). */
    record SpillLoc(int rbpOffset) implements Location {
        @Override
        public String toString() {
            return rbpOffset >= 0 ? "[rbp+" + rbpOffset + "]" : "[rbp" + rbpOffset + "]";
        }
    }

    /** An SSA value: produced by one parameter, phi or instruction. */
    static final class Value {
        final int id;
        final Type type;
        final Insn def;
        Phi phi;
        /** Incoming JVM parameter slot (0..argSlots-1), or -1 if not a parameter. */
        final int paramSlot;
        Location location;
        /** Preferred register hint (for phi coalescing). */
        Reg hint;
        /** Preferred XMM register hint (for float/double phi coalescing), or -1 if none. */
        int xmmHint = -1;

        Value(int id, Type type, Insn def, Phi phi, int paramSlot) {
            this.id = id;
            this.type = type;
            this.def = def;
            this.phi = phi;
            this.paramSlot = paramSlot;
        }

        boolean isConstInt() {
            return def != null && def.op == Op.CONST_INT;
        }

        int constInt() {
            return (int) def.imm;
        }

        boolean isConstLong() {
            return def != null && def.op == Op.CONST_LONG;
        }

        long constLong() {
            return def.imm;
        }

        boolean isRematerializable() {
            if (def == null) {
                return false;
            }
            return switch (def.op) {
                case CONST_INT, CONST_LONG, CONST_FLOAT, CONST_DOUBLE,
                        CONST_NULL, CONST_STRING, CONST_CLASS -> true;
                default -> false;
            };
        }

        @Override
        public String toString() {
            return "v" + id + ":" + type;
        }
    }

    static final class Phi {
        final Block block;
        final Value result;
        /** Map from predecessor block to incoming value. */
        final Map<Block, Value> inputs = new LinkedHashMap<>();

        Phi(Block block, Value result) {
            this.block = block;
            this.result = result;
        }

        void addInput(Block pred, Value value) {
            inputs.put(pred, value);
        }
    }

    static final class Insn {
        Op op;
        Value result;
        Value[] args;
        int line;
        /** Instruction position assigned by linear scan. */
        int pos;

        // Op-specific payload.
        long imm;
        String str;
        String owner;
        String name;
        String descriptor;
        MethodTypeDesc methodType;
        TypeKind typeKind;
        Cond cond;
        Block target;
        Block fallthrough;
        Block[] switchTargets;
        int[] switchKeys;
        int switchLow;
        int localSlot;
        boolean localIsRef;
        boolean backEdge;
        boolean nonZeroDivisor;
        boolean nonNegOneDivisor;
        boolean nonNull;
        boolean inBounds;
        Object extra;
        /** Live REF handler-local slots from FrameTypes at this instruction (only when method has catches). */
        int[] handlerRefLocals;

        Insn(Op op, Value[] args, int line) {
            this.op = op;
            this.args = args;
            this.line = line;
        }

        boolean isNonNullProducer() {
            return switch (op) {
                case NEW_OBJECT, NEW_ARRAY, NEW_MULTI_ARRAY, CONST_STRING, CONST_CLASS, CATCH_EXCEPTION -> true;
                default -> false;
            };
        }

        boolean isTerminator() {
            return switch (op) {
                case GOTO, IF_ZERO, IF_CMP, IF_LONG_CMP, IF_NULL, IF_TEST,
                        TABLE_SWITCH, LOOKUP_SWITCH, RETURN, THROW -> true;
                default -> false;
            };
        }

        boolean isPure() {
            return switch (op) {
                case CONST_INT, CONST_LONG, CONST_FLOAT, CONST_DOUBLE, CONST_NULL, CONST_STRING, CONST_CLASS, COPY,
                        IADD, ISUB, IMUL, INEG, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
                        LADD, LSUB, LMUL, LNEG, LAND, LOR, LXOR, LSHL, LSHR, LUSHR, LCMP,
                        FADD, FSUB, FMUL, FDIV, FREM, FNEG, FCMPL, FCMPG,
                        DADD, DSUB, DMUL, DDIV, DREM, DNEG, DCMPL, DCMPG,
                        I2L, L2I, I2B, I2C, I2S,
                        I2F, I2D, L2F, L2D, F2D, D2F, F2I, F2L, D2I, D2L -> true;
                case IDIV, IREM -> nonZeroDivisor || (args[1].isConstInt() && args[1].constInt() != 0);
                case LDIV, LREM -> nonZeroDivisor || (args[1].isConstLong() && args[1].constLong() != 0L);
                default -> false;
            };
        }
    }

    static final class Block {
        int id;
        final boolean synthetic;
        final List<Block> preds = new ArrayList<>();
        final List<Block> succs = new ArrayList<>();
        final List<Phi> phis = new ArrayList<>();
        final List<Insn> insns = new ArrayList<>();
        boolean isHandler;
        /** Bytecode labels that bind at the start of this block (for exception catch boundaries). */
        final List<Label> labels = new ArrayList<>();
        /** Linear-scan position range [from, to). */
        int from;
        int to;

        Block(int id, boolean synthetic) {
            this.id = id;
            this.synthetic = synthetic;
        }

        Insn terminator() {
            if (insns.isEmpty()) {
                return null;
            }
            Insn last = insns.getLast();
            return last.isTerminator() ? last : null;
        }

        @Override
        public String toString() {
            return (synthetic ? "S" : "B") + id;
        }
    }

    record CatchRange(Label tryStart, Label tryEnd, Label handler, String catchType) {}

    /** Key for a handler-live local slot: (jvmSlot, isRef). */
    record HandlerLocal(int slot, boolean isRef) {}

    static final class Function {
        final ClassPool.ResolvedMethod method;
        final int argSlots;
        final boolean synchronizedMethod;
        final List<Value> params = new ArrayList<>();
        final List<Block> blocks = new ArrayList<>();
        final List<CatchRange> catches = new ArrayList<>();
        /** Labels bound after the very last bytecode instruction (e.g. tryEnd at method end). */
        final List<Label> endLabels = new ArrayList<>();
        final Map<HandlerLocal, Integer> handlerLocalOffsets = new LinkedHashMap<>();
        int nextValueId;
        int frameSlots;

        Function(ClassPool.ResolvedMethod method, int argSlots, boolean synchronizedMethod) {
            this.method = method;
            this.argSlots = argSlots;
            this.synchronizedMethod = synchronizedMethod;
        }

        Value newParam(Type type, int slot) {
            Value v = new Value(nextValueId++, type, null, null, slot);
            params.add(v);
            return v;
        }

        Phi newPhi(Block block, Type type) {
            Value v = new Value(nextValueId++, type, null, null, -1);
            Phi phi = new Phi(block, v);
            v.phi = phi;
            block.phis.add(phi);
            return phi;
        }

        Value newValue(Type type, Insn def) {
            Value v = new Value(nextValueId++, type, def, null, -1);
            def.result = v;
            return v;
        }

        Insn emit(Block block, Op op, Type resultType, int line, Value... args) {
            Insn ins = new Insn(op, args, line);
            if (resultType != Type.VOID) {
                newValue(resultType, ins);
            }
            block.insns.add(ins);
            return ins;
        }

        static Cond branchCond(Opcode op) {
            return switch (op) {
                case IFEQ, IF_ICMPEQ, IF_ACMPEQ -> Cond.E;
                case IFNE, IF_ICMPNE, IF_ACMPNE -> Cond.NE;
                case IFLT, IF_ICMPLT -> Cond.L;
                case IFGE, IF_ICMPGE -> Cond.GE;
                case IFGT, IF_ICMPGT -> Cond.G;
                case IFLE, IF_ICMPLE -> Cond.LE;
                default -> throw new IllegalArgumentException(op.name());
            };
        }
    }
}
