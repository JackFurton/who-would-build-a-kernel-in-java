package duke.compiler;

import duke.compiler.SsaIr.Block;
import duke.compiler.SsaIr.Function;
import duke.compiler.SsaIr.Insn;
import duke.compiler.SsaIr.Op;
import duke.compiler.SsaIr.Phi;
import duke.compiler.SsaIr.Type;
import duke.compiler.SsaIr.Value;
import duke.compiler.asm.Cond;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sound SSA cleanup and optimization passes: trivial phi elimination, constant folding, algebraic
 * identities, {@code lcmp + if*} branch fusion, and dead code elimination.
 */
final class SsaOptimize {

    private SsaOptimize() {
    }

    static void run(Function fn) {
        boolean changed = true;
        while (changed) {
            changed = false;
            changed |= eliminateTrivialPhis(fn);
            changed |= foldConstantsAndFuse(fn);
            changed |= eliminateDeadCode(fn);
        }
        markDivisorFacts(fn);
        markNullFacts(fn);
    }

    /**
     * Propagates proven non-null SSA values ({@code this}, allocations, string/class constants,
     * caught exceptions, dominating {@code != null} checks, and earlier dereferences in the same
     * block) to remove redundant {@code NULL_CHECK}s and mark dereferences {@code nonNull}.
     */
    private static void markNullFacts(Function fn) {
        int n = fn.blocks.size();
        if (n == 0) {
            return;
        }
        Set<Value> alwaysNonNull = new HashSet<>();
        if (!fn.method.is(AccessFlag.STATIC) && !fn.params.isEmpty()) {
            alwaysNonNull.add(fn.params.get(0));
        }
        for (Block b : fn.blocks) {
            for (Insn ins : b.insns) {
                if (ins.result != null && ins.isNonNullProducer()) {
                    alwaysNonNull.add(ins.result);
                }
            }
        }

        List<Set<Value>> nonNull = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            nonNull.add(new HashSet<>());
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Block b : fn.blocks) {
                if (b.preds.size() != 1) {
                    continue;
                }
                Block p = b.preds.get(0);
                if (p == b) {
                    continue;
                }
                changed |= nonNull.get(b.id).addAll(nonNull.get(p.id));
                Insn term = p.terminator();
                if (term == null || term.target == term.fallthrough) {
                    continue;
                }
                Value tested = null;
                Cond cmp = null;
                if (term.op == Op.IF_NULL) {
                    tested = term.args[0];
                    cmp = term.cond;
                } else if (term.op == Op.IF_CMP && term.args[0].type == Type.REF) {
                    if (isNullConst(term.args[1])) {
                        tested = term.args[0];
                        cmp = term.cond;
                    } else if (isNullConst(term.args[0])) {
                        tested = term.args[1];
                        cmp = term.cond;
                    }
                }
                if (tested != null) {
                    Cond effective = (b == term.target) ? cmp : invertCond(cmp);
                    if (effective == Cond.NE) {
                        changed |= nonNull.get(b.id).add(tested);
                    }
                }
            }
        }

        for (Block b : fn.blocks) {
            Set<Value> nn = new HashSet<>(nonNull.get(b.id));
            Iterator<Insn> it = b.insns.iterator();
            while (it.hasNext()) {
                Insn ins = it.next();
                switch (ins.op) {
                    case NULL_CHECK -> {
                        Value ref = ins.args[0];
                        if (alwaysNonNull.contains(ref) || nn.contains(ref)) {
                            it.remove();
                        } else {
                            nn.add(ref);
                        }
                    }
                    case GETFIELD, PUTFIELD, ARRAY_LENGTH, ARRAY_LOAD, ARRAY_STORE,
                            CALL_VIRTUAL, CALL_INTERFACE, MONITOR_ENTER, MONITOR_EXIT, THROW -> {
                        Value ref = ins.args[0];
                        if (alwaysNonNull.contains(ref) || nn.contains(ref)) {
                            ins.nonNull = true;
                        } else {
                            nn.add(ref);
                        }
                    }
                    case CALL_SPECIAL -> {
                        Value ref = ins.args[0];
                        if (alwaysNonNull.contains(ref) || nn.contains(ref)) {
                            ins.nonNull = true;
                        } else {
                            nn.add(ref);
                        }
                    }
                    default -> { }
                }
            }
        }
    }

    private static boolean isNullConst(Value v) {
        return v.def != null && v.def.op == Op.CONST_NULL;
    }

    /**
     * Marks {@code IDIV/IREM/LDIV/LREM} instructions whose divisor is statically known to be
     * non-zero or != -1 (from constants, dominating zero comparisons on single-predecessor paths,
     * or an earlier divide by the same SSA value in the same block).
     */
    private static void markDivisorFacts(Function fn) {
        int n = fn.blocks.size();
        List<Set<Value>> nonZero = new ArrayList<>(n);
        List<Set<Value>> nonNegOne = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            nonZero.add(new HashSet<>());
            nonNegOne.add(new HashSet<>());
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Block b : fn.blocks) {
                if (b.preds.size() != 1) {
                    continue;
                }
                Block p = b.preds.get(0);
                if (p == b) {
                    continue;
                }
                changed |= nonZero.get(b.id).addAll(nonZero.get(p.id));
                changed |= nonNegOne.get(b.id).addAll(nonNegOne.get(p.id));
                Insn term = p.terminator();
                if (term == null || term.target == term.fallthrough) {
                    continue;
                }
                Value tested = null;
                Cond cmp = null;
                if (term.op == Op.IF_ZERO) {
                    tested = term.args[0];
                    cmp = term.cond;
                } else if ((term.op == Op.IF_CMP && term.args[0].type == Type.INT) || term.op == Op.IF_LONG_CMP) {
                    if (isZeroConst(term.args[1])) {
                        tested = term.args[0];
                        cmp = term.cond;
                    } else if (isZeroConst(term.args[0])) {
                        tested = term.args[1];
                        cmp = swapCond(term.cond);
                    }
                }
                if (tested != null) {
                    Cond effective = (b == term.target) ? cmp : invertCond(cmp);
                    if (effective == Cond.G) {
                        changed |= nonZero.get(b.id).add(tested);
                        changed |= nonNegOne.get(b.id).add(tested);
                    } else if (effective == Cond.GE) {
                        changed |= nonNegOne.get(b.id).add(tested);
                    } else if (effective == Cond.NE) {
                        changed |= nonZero.get(b.id).add(tested);
                    }
                }
            }
        }
        for (Block b : fn.blocks) {
            Set<Value> nz = new HashSet<>(nonZero.get(b.id));
            Set<Value> nno = nonNegOne.get(b.id);
            for (Insn ins : b.insns) {
                if (ins.op == Op.IDIV || ins.op == Op.IREM) {
                    Value den = ins.args[1];
                    if (den.isConstInt()) {
                        ins.nonZeroDivisor = den.constInt() != 0;
                        ins.nonNegOneDivisor = den.constInt() != -1;
                    } else {
                        ins.nonZeroDivisor = nz.contains(den);
                        ins.nonNegOneDivisor = nno.contains(den);
                    }
                    nz.add(den);
                } else if (ins.op == Op.LDIV || ins.op == Op.LREM) {
                    Value den = ins.args[1];
                    if (den.isConstLong()) {
                        ins.nonZeroDivisor = den.constLong() != 0L;
                        ins.nonNegOneDivisor = den.constLong() != -1L;
                    } else {
                        ins.nonZeroDivisor = nz.contains(den);
                        ins.nonNegOneDivisor = nno.contains(den);
                    }
                    nz.add(den);
                }
            }
        }
    }

    private static boolean isZeroConst(Value v) {
        return (v.isConstInt() && v.constInt() == 0) || (v.isConstLong() && v.constLong() == 0L);
    }

    private static Cond invertCond(Cond c) {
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

    private static Cond swapCond(Cond c) {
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

    private static boolean eliminateTrivialPhis(Function fn) {
        Map<Value, Value> replacements = new HashMap<>();
        for (Block b : fn.blocks) {
            Iterator<Phi> it = b.phis.iterator();
            while (it.hasNext()) {
                Phi phi = it.next();
                Value same = null;
                boolean trivial = true;
                for (Value in : phi.inputs.values()) {
                    if (in == phi.result || in == same) {
                        continue;
                    }
                    if (same != null) {
                        trivial = false;
                        break;
                    }
                    same = in;
                }
                if (trivial && same != null && same.type.ref == phi.result.type.ref
                        && same.type.isFloat() == phi.result.type.isFloat()) {
                    replacements.put(phi.result, same);
                    it.remove();
                }
            }
        }
        if (replacements.isEmpty()) {
            return false;
        }
        applyReplacements(fn, replacements);
        return true;
    }

    private static boolean foldConstantsAndFuse(Function fn) {
        Map<Value, Value> replacements = new HashMap<>();
        boolean changed = false;
        for (Block b : fn.blocks) {
            for (Insn ins : b.insns) {
                // Propagate COPYs only when both sides share the same GC kind and register class;
                // cross-class bit casts (doubleToRawLongBits / longBitsToDouble / floatToRawIntBits /
                // intBitsToFloat) must remain explicit transfers between GPR and XMM.
                if (ins.op == Op.COPY && ins.result.type.ref == ins.args[0].type.ref
                        && ins.result.type.isFloat() == ins.args[0].type.isFloat()) {
                    replacements.put(ins.result, ins.args[0]);
                    continue;
                }
                // Fuse LCMP followed by IF_ZERO into IF_LONG_CMP.
                if (ins.op == Op.IF_ZERO && ins.args[0].def != null && ins.args[0].def.op == Op.LCMP) {
                    Insn lcmp = ins.args[0].def;
                    ins.op = Op.IF_LONG_CMP;
                    ins.args = new Value[] {lcmp.args[0], lcmp.args[1]};
                    changed = true;
                    continue;
                }
                // Algebraic identities & constant folding.
                Value simplified = simplify(ins);
                if (simplified != null && simplified != ins.result) {
                    replacements.put(ins.result, simplified);
                    continue;
                }
                if (foldInPlace(ins)) {
                    changed = true;
                }
            }
        }
        if (!replacements.isEmpty()) {
            applyReplacements(fn, replacements);
            changed = true;
        }
        return changed;
    }

    private static Value simplify(Insn ins) {
        return switch (ins.op) {
            case IADD, IOR, IXOR -> ins.args[1].isConstInt() && ins.args[1].constInt() == 0 ? ins.args[0]
                    : ins.args[0].isConstInt() && ins.args[0].constInt() == 0 ? ins.args[1] : null;
            case ISUB -> ins.args[1].isConstInt() && ins.args[1].constInt() == 0 ? ins.args[0] : null;
            case IMUL -> ins.args[1].isConstInt() && ins.args[1].constInt() == 1 ? ins.args[0]
                    : ins.args[0].isConstInt() && ins.args[0].constInt() == 1 ? ins.args[1] : null;
            case ISHL, ISHR, IUSHR -> ins.args[1].isConstInt() && (ins.args[1].constInt() & 31) == 0 ? ins.args[0] : null;
            case LADD, LOR, LXOR -> ins.args[1].isConstLong() && ins.args[1].constLong() == 0L ? ins.args[0]
                    : ins.args[0].isConstLong() && ins.args[0].constLong() == 0L ? ins.args[1] : null;
            case LSUB -> ins.args[1].isConstLong() && ins.args[1].constLong() == 0L ? ins.args[0] : null;
            case LMUL -> ins.args[1].isConstLong() && ins.args[1].constLong() == 1L ? ins.args[0]
                    : ins.args[0].isConstLong() && ins.args[0].constLong() == 1L ? ins.args[1] : null;
            case LSHL, LSHR, LUSHR -> ins.args[1].isConstInt() && (ins.args[1].constInt() & 63) == 0 ? ins.args[0] : null;
            default -> null;
        };
    }

    private static boolean foldInPlace(Insn ins) {
        switch (ins.op) {
            case IADD, ISUB, IMUL, IAND, IOR, IXOR, ISHL, ISHR, IUSHR, IDIV, IREM -> {
                if (!ins.args[0].isConstInt() || !ins.args[1].isConstInt()) {
                    return false;
                }
                int a = ins.args[0].constInt();
                int b = ins.args[1].constInt();
                if ((ins.op == Op.IDIV || ins.op == Op.IREM) && b == 0) {
                    return false;
                }
                int v = switch (ins.op) {
                    case IADD -> a + b;
                    case ISUB -> a - b;
                    case IMUL -> a * b;
                    case IAND -> a & b;
                    case IOR -> a | b;
                    case IXOR -> a ^ b;
                    case ISHL -> a << b;
                    case ISHR -> a >> b;
                    case IUSHR -> a >>> b;
                    case IDIV -> a / b;
                    case IREM -> a % b;
                    default -> throw new IllegalStateException();
                };
                makeConstInt(ins, v);
                return true;
            }
            case INEG -> {
                if (!ins.args[0].isConstInt()) {
                    return false;
                }
                makeConstInt(ins, -ins.args[0].constInt());
                return true;
            }
            case LADD, LSUB, LMUL, LAND, LOR, LXOR, LDIV, LREM -> {
                if (!ins.args[0].isConstLong() || !ins.args[1].isConstLong()) {
                    return false;
                }
                long a = ins.args[0].constLong();
                long b = ins.args[1].constLong();
                if ((ins.op == Op.LDIV || ins.op == Op.LREM) && b == 0L) {
                    return false;
                }
                long v = switch (ins.op) {
                    case LADD -> a + b;
                    case LSUB -> a - b;
                    case LMUL -> a * b;
                    case LAND -> a & b;
                    case LOR -> a | b;
                    case LXOR -> a ^ b;
                    case LDIV -> a / b;
                    case LREM -> a % b;
                    default -> throw new IllegalStateException();
                };
                makeConstLong(ins, v);
                return true;
            }
            case LNEG -> {
                if (!ins.args[0].isConstLong()) {
                    return false;
                }
                makeConstLong(ins, -ins.args[0].constLong());
                return true;
            }
            case LSHL, LSHR, LUSHR -> {
                if (!ins.args[0].isConstLong() || !ins.args[1].isConstInt()) {
                    return false;
                }
                long a = ins.args[0].constLong();
                int b = ins.args[1].constInt();
                long v = switch (ins.op) {
                    case LSHL -> a << b;
                    case LSHR -> a >> b;
                    case LUSHR -> a >>> b;
                    default -> throw new IllegalStateException();
                };
                makeConstLong(ins, v);
                return true;
            }
            case LCMP -> {
                if (!ins.args[0].isConstLong() || !ins.args[1].isConstLong()) {
                    return false;
                }
                makeConstInt(ins, Long.compare(ins.args[0].constLong(), ins.args[1].constLong()));
                return true;
            }
            case I2L -> {
                if (!ins.args[0].isConstInt()) {
                    return false;
                }
                makeConstLong(ins, ins.args[0].constInt());
                return true;
            }
            case L2I -> {
                if (!ins.args[0].isConstLong()) {
                    return false;
                }
                makeConstInt(ins, (int) ins.args[0].constLong());
                return true;
            }
            case I2B -> {
                if (!ins.args[0].isConstInt()) {
                    return false;
                }
                makeConstInt(ins, (byte) ins.args[0].constInt());
                return true;
            }
            case I2C -> {
                if (!ins.args[0].isConstInt()) {
                    return false;
                }
                makeConstInt(ins, (char) ins.args[0].constInt());
                return true;
            }
            case I2S -> {
                if (!ins.args[0].isConstInt()) {
                    return false;
                }
                makeConstInt(ins, (short) ins.args[0].constInt());
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private static void makeConstInt(Insn ins, int value) {
        ins.op = Op.CONST_INT;
        ins.args = new Value[0];
        ins.imm = value;
    }

    private static void makeConstLong(Insn ins, long value) {
        ins.op = Op.CONST_LONG;
        ins.args = new Value[0];
        ins.imm = value;
    }

    private static boolean eliminateDeadCode(Function fn) {
        int[] uses = new int[fn.nextValueId];
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                for (Value in : phi.inputs.values()) {
                    if (in != phi.result) {
                        uses[in.id]++;
                    }
                }
            }
            for (Insn ins : b.insns) {
                for (Value a : ins.args) {
                    uses[a.id]++;
                }
            }
        }
        boolean changed = false;
        for (Block b : fn.blocks) {
            Iterator<Phi> pit = b.phis.iterator();
            while (pit.hasNext()) {
                Phi phi = pit.next();
                if (uses[phi.result.id] == 0) {
                    pit.remove();
                    changed = true;
                }
            }
            Iterator<Insn> iit = b.insns.iterator();
            while (iit.hasNext()) {
                Insn ins = iit.next();
                if (ins.result != null && ins.isPure() && uses[ins.result.id] == 0) {
                    iit.remove();
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static void applyReplacements(Function fn, Map<Value, Value> replacements) {
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                for (Map.Entry<Block, Value> e : phi.inputs.entrySet()) {
                    e.setValue(resolve(e.getValue(), replacements));
                }
            }
            for (Insn ins : b.insns) {
                for (int i = 0; i < ins.args.length; i++) {
                    ins.args[i] = resolve(ins.args[i], replacements);
                }
            }
        }
    }

    private static Value resolve(Value v, Map<Value, Value> replacements) {
        Value cur = v;
        int steps = 0;
        while (replacements.containsKey(cur) && steps++ < 64) {
            cur = replacements.get(cur);
        }
        return cur;
    }
}
