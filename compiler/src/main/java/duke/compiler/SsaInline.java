package duke.compiler;

import duke.compiler.SsaIr.Block;
import duke.compiler.SsaIr.Function;
import duke.compiler.SsaIr.Insn;
import duke.compiler.SsaIr.Op;
import duke.compiler.SsaIr.Phi;
import duke.compiler.SsaIr.Value;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Inlines small, acyclic, non-throwing leaf methods directly into SSA callers.
 *
 * <p>Because only call-free, non-throwing leaf callees are inlined (with receiver null-checks
 * emitted at the call site in the caller), Java exception stack traces, panic backtraces, and GC
 * safepoint semantics stay identical to un-inlined code while eliminating call-boundary register
 * spills, stack pushes/pops, and tiny wrapper methods ({@code Object.<init>}, getters/setters,
 * {@code Tib.*}, {@code Math.min}/{@code max}, {@code Wire.*}, {@code LocalApic.*}, etc.).
 */
final class SsaInline {

    private static final int MAX_BYTECODE_BYTES = 48;
    private static final int MAX_BLOCKS = 4;
    private static final int MAX_NON_CONST_INSNS = 12;
    private static final int MAX_INLINE_DEPTH = 3;
    private static final int MAX_INLINED_INSNS_PER_CALLER = 256;

    private SsaInline() {
    }

    static void run(Compiler program, Function caller) {
        Set<String> active = new HashSet<>();
        active.add(symbolOf(caller.method));
        inlineInto(program, caller, active, 0);
    }

    private static void inlineInto(Compiler program, Function caller, Set<String> active, int depth) {
        if (depth >= MAX_INLINE_DEPTH) {
            return;
        }
        int budget = MAX_INLINED_INSNS_PER_CALLER;
        for (int bi = 0; bi < caller.blocks.size(); bi++) {
            Block b = caller.blocks.get(bi);
            for (int ii = 0; ii < b.insns.size(); ii++) {
                Insn ins = b.insns.get(ii);
                ClassPool.ResolvedMethod target = directTarget(program, caller, ins);
                if (target == null) {
                    continue;
                }
                String sym = symbolOf(target);
                if (active.contains(sym)) {
                    continue;
                }
                Function callee = candidate(program, target, active, depth);
                if (callee == null) {
                    continue;
                }
                int cost = nonConstCount(callee);
                if (cost > 0 && cost > budget) {
                    continue;
                }
                budget -= cost;
                boolean needsNullCheck = ins.op != Op.CALL_STATIC
                        && !(ins.op == Op.CALL_SPECIAL && "<init>".equals(target.name()))
                        && !ins.nonNull;
                if (callee.blocks.size() == 1) {
                    ii = spliceSingleBlock(caller, b, ii, ins, callee, needsNullCheck);
                } else {
                    spliceMultiBlock(caller, bi, b, ii, ins, callee, needsNullCheck);
                    // Remaining instructions of b moved into bCont; continue outer loop at cloned blocks.
                    break;
                }
            }
        }
    }

    private static ClassPool.ResolvedMethod directTarget(Compiler program, Function caller, Insn ins) {
        return switch (ins.op) {
            case CALL_STATIC -> {
                ClassPool.ResolvedMethod m = (ClassPool.ResolvedMethod) ins.extra;
                if (program.needsInit(m.ownerName()) && !program.pool().isSubclass(caller.method.ownerName(), m.ownerName())) {
                    yield null;
                }
                yield m;
            }
            case CALL_SPECIAL -> (ClassPool.ResolvedMethod) ins.extra;
            case CALL_VIRTUAL -> {
                ClassPool.ResolvedMethod m = (ClassPool.ResolvedMethod) ins.extra;
                if (m.owner().flags().has(AccessFlag.INTERFACE)) {
                    yield null;
                }
                boolean exact = m.is(AccessFlag.PRIVATE) || m.is(AccessFlag.FINAL)
                        || m.owner().flags().has(AccessFlag.FINAL) || !program.pool().isOverridden(m);
                yield exact ? m : null;
            }
            case CALL_INTERFACE -> {
                ClassPool.ResolvedMethod m = (ClassPool.ResolvedMethod) ins.extra;
                yield m.is(AccessFlag.PRIVATE) ? m : null;
            }
            default -> null;
        };
    }

    private static Function candidate(Compiler program, ClassPool.ResolvedMethod m, Set<String> active, int depth) {
        String sym = symbolOf(m);
        Optional<Function> cached = program.inlineCache().get(sym);
        if (cached != null) {
            return cached.orElse(null);
        }
        if (m.is(AccessFlag.NATIVE) || m.is(AccessFlag.ABSTRACT) || m.is(AccessFlag.SYNCHRONIZED)) {
            program.inlineCache().put(sym, Optional.empty());
            return null;
        }
        CodeAttribute code = (CodeAttribute) m.method().code().orElse(null);
        if (code == null || code.codeArray().length > MAX_BYTECODE_BYTES || !code.exceptionHandlers().isEmpty()) {
            program.inlineCache().put(sym, Optional.empty());
            return null;
        }

        Function callee = SsaBuilder.build(program, m);
        SsaOptimize.run(callee);
        // Allow bottom-up inlining inside tiny wrapper callees (e.g. Tib.isArray -> Tib.flags,
        // or small constructors calling Object.<init>).
        if (depth + 1 < MAX_INLINE_DEPTH && active.add(sym)) {
            try {
                inlineInto(program, callee, active, depth + 1);
                SsaOptimize.run(callee);
            } finally {
                active.remove(sym);
            }
        }

        if (!isInlineableLeaf(program, callee)) {
            program.inlineCache().put(sym, Optional.empty());
            return null;
        }
        program.inlineCache().put(sym, Optional.of(callee));
        return callee;
    }

    private static boolean isInlineableLeaf(Compiler program, Function callee) {
        if (!callee.catches.isEmpty() || callee.blocks.isEmpty() || callee.blocks.size() > MAX_BLOCKS) {
            return false;
        }
        int nonConst = 0;
        int returns = 0;
        for (Block b : callee.blocks) {
            for (Insn ins : b.insns) {
                if (ins.backEdge) {
                    return false;
                }
                switch (ins.op) {
                    case CONST_INT, CONST_LONG, CONST_FLOAT, CONST_DOUBLE, CONST_NULL, CONST_STRING, CONST_CLASS -> { }
                    case COPY,
                            IADD, ISUB, IMUL, INEG, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
                            LADD, LSUB, LMUL, LNEG, LAND, LOR, LXOR, LSHL, LSHR, LUSHR, LCMP,
                            FADD, FSUB, FMUL, FDIV, FREM, FNEG, FCMPL, FCMPG,
                            DADD, DSUB, DMUL, DDIV, DREM, DNEG, DCMPL, DCMPG,
                            I2L, L2I, I2B, I2C, I2S,
                            I2F, I2D, L2F, L2D, F2D, D2F, F2I, F2L, D2I, D2L -> nonConst++;
                    case IDIV, IREM, LDIV, LREM -> {
                        if (!ins.nonZeroDivisor) {
                            return false;
                        }
                        nonConst++;
                    }
                    case GETFIELD, PUTFIELD -> {
                        if (!ins.nonNull) {
                            return false;
                        }
                        nonConst++;
                    }
                    case GETSTATIC, PUTSTATIC -> {
                        ClassPool.ResolvedField field = (ClassPool.ResolvedField) ins.extra;
                        if (program.needsInit(field.ownerName())) {
                            return false;
                        }
                        nonConst++;
                    }
                    case MAGIC -> {
                        if (!isSafeLeafMagic(ins.name)) {
                            return false;
                        }
                        nonConst++;
                    }
                    case GOTO -> { }
                    case IF_ZERO, IF_CMP, IF_LONG_CMP, IF_NULL, IF_TEST -> nonConst++;
                    case RETURN -> returns++;
                    default -> {
                        return false;
                    }
                }
            }
        }
        return returns > 0 && nonConst <= MAX_NON_CONST_INSNS;
    }

    private static boolean isSafeLeafMagic(String name) {
        return switch (name) {
            case "peekByte", "peekShort", "peekInt", "peekLong",
                    "pokeByte", "pokeShort", "pokeInt", "pokeLong",
                    "inb", "inw", "inl", "outb", "outw", "outl",
                    "sqrt", "cpuBlock", "cpuIndex",
                    "stackLimit", "setStackLimit", "stackBase", "setStackBase",
                    "heapArenaStart", "heapArenaEnd",
                    "readTimestamp", "flags", "pause", "memoryFence",
                    "disableInterrupts", "enableInterrupts",
                    "readCr0", "readCr2", "readCr3", "readCr4",
                    "writeCr0", "writeCr3", "writeCr4",
                    "invalidatePage", "exchangeInt", "compareAndExchangeLong",
                    "readMsr", "writeMsr" -> true;
            default -> false;
        };
    }

    private static int nonConstCount(Function callee) {
        int count = 0;
        for (Block b : callee.blocks) {
            for (Insn ins : b.insns) {
                switch (ins.op) {
                    case CONST_INT, CONST_LONG, CONST_FLOAT, CONST_DOUBLE,
                            CONST_NULL, CONST_STRING, CONST_CLASS, GOTO, RETURN -> { }
                    default -> count++;
                }
            }
        }
        return count;
    }

    /**
     * Splices a single-block callee directly in place of {@code callInsn} in {@code b}. Returns the
     * updated loop index pointing at the last inserted instruction (or {@code callIdx - 1} if empty).
     */
    private static int spliceSingleBlock(Function caller, Block b, int callIdx, Insn callInsn,
            Function callee, boolean needsNullCheck) {
        Map<Value, Value> valMap = new IdentityHashMap<>();
        for (int i = 0; i < callee.params.size(); i++) {
            valMap.put(callee.params.get(i), callInsn.args[i]);
        }

        List<Insn> inserted = new ArrayList<>();
        if (needsNullCheck) {
            Insn check = new Insn(Op.NULL_CHECK, new Value[] {callInsn.args[0]}, callInsn.line);
            check.handlerRefLocals = callInsn.handlerRefLocals;
            inserted.add(check);
        }

        Block cb = callee.blocks.get(0);
        Value returned = null;
        for (Insn orig : cb.insns) {
            if (orig.op == Op.RETURN) {
                if (orig.args.length > 0) {
                    returned = valMap.get(orig.args[0]);
                }
                continue;
            }
            Insn cloned = cloneInsn(caller, orig, valMap, callInsn.line, callInsn.handlerRefLocals);
            inserted.add(cloned);
        }

        b.insns.remove(callIdx);
        b.insns.addAll(callIdx, inserted);

        if (callInsn.result != null && returned != null) {
            replaceValue(caller, callInsn.result, returned);
        }
        return callIdx + inserted.size() - 1;
    }

    /**
     * Splits {@code b} at {@code callInsn} into {@code b} and {@code bCont}, splices the cloned
     * multi-block callee immediately between them (preserving contiguous exception catch ranges),
     * and wires return values into {@code bCont}.
     */
    private static void spliceMultiBlock(Function caller, int blockIndex, Block b, int callIdx, Insn callInsn,
            Function callee, boolean needsNullCheck) {
        Block bCont = new Block(-1, false);
        // Move instructions after callInsn into bCont.
        List<Insn> tail = new ArrayList<>(b.insns.subList(callIdx + 1, b.insns.size()));
        b.insns.subList(callIdx, b.insns.size()).clear();
        bCont.insns.addAll(tail);

        // Transfer b's original outgoing edges to bCont and rewire successors' preds & phis.
        List<Block> oldSuccs = new ArrayList<>(b.succs);
        b.succs.clear();
        for (Block succ : oldSuccs) {
            bCont.succs.add(succ);
            int pidx = succ.preds.indexOf(b);
            if (pidx >= 0) {
                succ.preds.set(pidx, bCont);
            }
            for (Phi phi : succ.phis) {
                Value v = phi.inputs.remove(b);
                if (v != null) {
                    phi.inputs.put(bCont, v);
                }
            }
        }

        // Pass 1: allocate cloned blocks, phis, and instruction skeletons so all values exist in valMap.
        Map<Block, Block> blockMap = new IdentityHashMap<>();
        Map<Value, Value> valMap = new IdentityHashMap<>();
        for (int i = 0; i < callee.params.size(); i++) {
            valMap.put(callee.params.get(i), callInsn.args[i]);
        }

        List<Block> clonedBlocks = new ArrayList<>(callee.blocks.size());
        Map<Insn, Insn> insnMap = new IdentityHashMap<>();
        for (Block cb : callee.blocks) {
            Block nb = new Block(-1, false);
            blockMap.put(cb, nb);
            clonedBlocks.add(nb);
            for (Phi origPhi : cb.phis) {
                Phi newPhi = caller.newPhi(nb, origPhi.result.type);
                valMap.put(origPhi.result, newPhi.result);
            }
            for (Insn orig : cb.insns) {
                if (orig.op == Op.RETURN) {
                    continue;
                }
                Insn skel = cloneSkeleton(caller, orig, callInsn.line, callInsn.handlerRefLocals);
                if (orig.result != null) {
                    valMap.put(orig.result, skel.result);
                }
                insnMap.put(orig, skel);
                nb.insns.add(skel);
            }
        }

        // Pass 2: remap phi inputs, instruction operands, branch targets, and RETURN -> GOTO bCont.
        record ReturnEdge(Block from, Value value) {}
        List<ReturnEdge> returns = new ArrayList<>();
        for (Block cb : callee.blocks) {
            Block nb = blockMap.get(cb);
            for (int pi = 0; pi < cb.phis.size(); pi++) {
                Phi origPhi = cb.phis.get(pi);
                Phi newPhi = nb.phis.get(pi);
                for (Map.Entry<Block, Value> e : origPhi.inputs.entrySet()) {
                    newPhi.addInput(blockMap.get(e.getKey()), valMap.get(e.getValue()));
                }
            }
            for (Insn orig : cb.insns) {
                if (orig.op == Op.RETURN) {
                    Insn jmp = new Insn(Op.GOTO, new Value[0], callInsn.line);
                    jmp.target = bCont;
                    jmp.backEdge = false;
                    jmp.handlerRefLocals = callInsn.handlerRefLocals;
                    nb.insns.add(jmp);
                    nb.succs.add(bCont);
                    bCont.preds.add(nb);
                    returns.add(new ReturnEdge(nb, orig.args.length > 0 ? valMap.get(orig.args[0]) : null));
                    continue;
                }
                Insn skel = insnMap.get(orig);
                for (int i = 0; i < orig.args.length; i++) {
                    skel.args[i] = valMap.get(orig.args[i]);
                }
                if (orig.target != null) {
                    skel.target = blockMap.get(orig.target);
                }
                if (orig.fallthrough != null) {
                    skel.fallthrough = blockMap.get(orig.fallthrough);
                }
            }
            for (Block origSucc : cb.succs) {
                Block ns = blockMap.get(origSucc);
                if (!nb.succs.contains(ns)) {
                    nb.succs.add(ns);
                    ns.preds.add(nb);
                }
            }
        }

        // Connect b -> clonedEntry (preceded by receiver NULL_CHECK if needed).
        if (needsNullCheck) {
            Insn check = new Insn(Op.NULL_CHECK, new Value[] {callInsn.args[0]}, callInsn.line);
            check.handlerRefLocals = callInsn.handlerRefLocals;
            b.insns.add(check);
        }
        Block clonedEntry = clonedBlocks.get(0);
        Insn toCallee = new Insn(Op.GOTO, new Value[0], callInsn.line);
        toCallee.target = clonedEntry;
        toCallee.backEdge = false;
        toCallee.handlerRefLocals = callInsn.handlerRefLocals;
        b.insns.add(toCallee);
        b.succs.add(clonedEntry);
        clonedEntry.preds.add(b);

        // Insert cloned callee blocks and bCont right after b so surrounding catch ranges stay intact,
        // and BEFORE replaceValue so uses in bCont are rewritten too.
        List<Block> inserted = new ArrayList<>(clonedBlocks.size() + 1);
        inserted.addAll(clonedBlocks);
        inserted.add(bCont);
        caller.blocks.addAll(blockIndex + 1, inserted);
        for (int i = 0; i < caller.blocks.size(); i++) {
            caller.blocks.get(i).id = i;
        }

        // Wire return value(s) into caller.
        if (callInsn.result != null && !returns.isEmpty()) {
            Value inlinedResult;
            if (returns.size() == 1) {
                inlinedResult = returns.get(0).value();
            } else {
                Phi retPhi = caller.newPhi(bCont, callInsn.result.type);
                for (ReturnEdge re : returns) {
                    retPhi.addInput(re.from(), re.value());
                }
                inlinedResult = retPhi.result;
            }
            replaceValue(caller, callInsn.result, inlinedResult);
        }
    }

    private static Insn cloneInsn(Function caller, Insn orig, Map<Value, Value> valMap,
            int line, int[] handlerRefLocals) {
        Insn cloned = cloneSkeleton(caller, orig, line, handlerRefLocals);
        for (int i = 0; i < orig.args.length; i++) {
            cloned.args[i] = valMap.get(orig.args[i]);
        }
        if (orig.result != null) {
            valMap.put(orig.result, cloned.result);
        }
        return cloned;
    }

    private static Insn cloneSkeleton(Function caller, Insn orig, int line, int[] handlerRefLocals) {
        Insn cloned = new Insn(orig.op, new Value[orig.args.length], line);
        if (orig.result != null) {
            caller.newValue(orig.result.type, cloned);
        }
        cloned.imm = orig.imm;
        cloned.str = orig.str;
        cloned.owner = orig.owner;
        cloned.name = orig.name;
        cloned.descriptor = orig.descriptor;
        cloned.methodType = orig.methodType;
        cloned.typeKind = orig.typeKind;
        cloned.cond = orig.cond;
        cloned.nonZeroDivisor = orig.nonZeroDivisor;
        cloned.nonNegOneDivisor = orig.nonNegOneDivisor;
        cloned.nonNull = orig.nonNull;
        cloned.extra = orig.extra;
        cloned.handlerRefLocals = handlerRefLocals;
        return cloned;
    }

    private static void replaceValue(Function fn, Value oldVal, Value newVal) {
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                for (Map.Entry<Block, Value> e : phi.inputs.entrySet()) {
                    if (e.getValue() == oldVal) {
                        e.setValue(newVal);
                    }
                }
            }
            for (Insn ins : b.insns) {
                for (int i = 0; i < ins.args.length; i++) {
                    if (ins.args[i] == oldVal) {
                        ins.args[i] = newVal;
                    }
                }
            }
        }
    }

    private static String symbolOf(ClassPool.ResolvedMethod m) {
        return Compiler.methodSymbol(m.ownerName(), m.name(), m.descriptor());
    }
}
