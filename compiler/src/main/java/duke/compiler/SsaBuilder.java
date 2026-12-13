package duke.compiler;

import duke.compiler.SsaIr.Block;
import duke.compiler.SsaIr.CatchRange;
import duke.compiler.SsaIr.Function;
import duke.compiler.SsaIr.HandlerLocal;
import duke.compiler.SsaIr.Insn;
import duke.compiler.SsaIr.Op;
import duke.compiler.SsaIr.Phi;
import duke.compiler.SsaIr.Type;
import duke.compiler.SsaIr.Value;
import java.lang.classfile.Attributes;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.StackMapFrameInfo;
import java.lang.classfile.instruction.ArrayLoadInstruction;
import java.lang.classfile.instruction.ArrayStoreInstruction;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ConvertInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.NopInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Translates a JVM method's bytecode into typed SSA form ({@link SsaIr.Function}).
 *
 * <p>Basic blocks stay in original bytecode order so JVM exception catch ranges remain contiguous.
 * Locals live at any reachable exception handler are kept in dedicated frame slots so
 * {@code Exceptions.raise} always sees up-to-date values; all other locals and operand-stack values
 * become pure SSA values with phi nodes at control-flow merges.
 */
final class SsaBuilder {

    private static final String MAGIC = "duke/rt/Magic";
    /** Sentinel pushed above a category-2 (long/double) value on the abstract JVM operand stack. */
    private static final Value SECOND_HALF = new Value(-1, Type.VOID, null, null, -1);

    private final Compiler program;
    private final ClassPool pool;
    private final ClassPool.ResolvedMethod method;
    private final CodeAttribute code;
    private final List<CodeElement> elements;
    private final FrameTypes.State[] frameStates;
    private final Map<Label, StackMapFrameInfo> stackMaps = new IdentityHashMap<>();
    private final Map<Integer, Label> labelsByBci = new HashMap<>();
    private final int maxLocals;
    private final int argSlots;
    private final Function fn;

    private int currentLine = -1;

    private SsaBuilder(Compiler program, ClassPool.ResolvedMethod method) {
        this.program = program;
        this.pool = program.pool();
        this.method = method;
        this.code = (CodeAttribute) method.method().code().orElseThrow();
        this.elements = code.elementList();
        this.maxLocals = code.maxLocals();
        this.argSlots = argSlots(method.method().methodTypeSymbol()) + (method.is(AccessFlag.STATIC) ? 0 : 1);
        this.frameStates = FrameTypes.analyze(code, elements, method.method().methodTypeSymbol(),
                method.is(AccessFlag.STATIC));
        code.findAttribute(Attributes.stackMapTable())
                .ifPresent(t -> t.entries().forEach(f -> stackMaps.put(f.target(), f)));
        for (CodeElement e : elements) {
            if (e instanceof LabelTarget t) {
                labelsByBci.put(code.labelToBci(t.label()), t.label());
            }
        }
        this.fn = new Function(method, argSlots, method.is(AccessFlag.SYNCHRONIZED));
    }

    static Function build(Compiler program, ClassPool.ResolvedMethod method) {
        if (method.is(AccessFlag.NATIVE)) {
            throw new CompileException(method.ownerName() + "." + method.name() + method.descriptor()
                    + ": native methods are only allowed in " + MAGIC);
        }
        if (method.is(AccessFlag.ABSTRACT)) {
            throw new CompileException(method.ownerName() + "." + method.name() + method.descriptor()
                    + ": abstract method reached without virtual dispatch support");
        }
        return new SsaBuilder(program, method).run();
    }

    private static final class RawBlock {
        final int index;
        final int firstElem;
        int endElem;
        final int firstInsnElem;
        int startLine;
        final List<Label> labels = new ArrayList<>();
        final List<RawBlock> normalSuccs = new ArrayList<>();
        final List<RawBlock> normalPreds = new ArrayList<>();
        final List<RawBlock> exceptionSuccs = new ArrayList<>();
        boolean isHandler;
        boolean reachable;
        Block irBlock;
        Type[] entryLocals;
        Type[] entryStack;
        Phi[] localPhis;
        Phi[] stackPhis;
        Value[] exitLocals;
        Value[] exitStack;

        RawBlock(int index, int firstElem, int firstInsnElem, int startLine) {
            this.index = index;
            this.firstElem = firstElem;
            this.firstInsnElem = firstInsnElem;
            this.startLine = startLine;
        }
    }

    private Function run() {
        // 1. Collect exception catches and map labels to instruction element indices.
        List<ExceptionCatch> catches = new ArrayList<>();
        int[] elemBci = new int[elements.size()];
        int[] nextInsn = new int[elements.size() + 1];
        int[] elemLine = new int[elements.size()];
        int bci = 0;
        int line = -1;
        for (int i = 0; i < elements.size(); i++) {
            elemBci[i] = bci;
            CodeElement e = elements.get(i);
            if (e instanceof LineNumber ln) {
                line = ln.line();
            } else if (e instanceof ExceptionCatch c) {
                catches.add(c);
                String catchType = c.catchType().map(t -> program.requireTib(t.asInternalName())).orElse(null);
                fn.catches.add(new CatchRange(c.tryStart(), c.tryEnd(), c.handler(), catchType));
            } else if (e instanceof Instruction ins) {
                bci += ins.sizeInBytes();
            }
            elemLine[i] = line;
        }
        nextInsn[elements.size()] = -1;
        for (int i = elements.size() - 1; i >= 0; i--) {
            nextInsn[i] = elements.get(i) instanceof Instruction ? i : nextInsn[i + 1];
        }

        Map<Label, Integer> labelToInsn = new IdentityHashMap<>();
        for (int i = 0; i < elements.size(); i++) {
            if (elements.get(i) instanceof LabelTarget t) {
                int target = nextInsn[i];
                if (target < 0) {
                    fn.endLabels.add(t.label());
                } else {
                    labelToInsn.put(t.label(), target);
                }
            }
        }

        // 2. Identify basic block leaders (instruction element indices).
        BitSet leaders = new BitSet(elements.size());
        if (nextInsn[0] >= 0) {
            leaders.set(nextInsn[0]);
        }
        for (ExceptionCatch c : catches) {
            markLeader(leaders, labelToInsn.get(c.tryStart()));
            markLeader(leaders, labelToInsn.get(c.tryEnd()));
            markLeader(leaders, labelToInsn.get(c.handler()));
        }
        for (int i = 0; i < elements.size(); i++) {
            CodeElement e = elements.get(i);
            switch (e) {
                case BranchInstruction b -> {
                    markLeader(leaders, labelToInsn.get(b.target()));
                    markLeader(leaders, nextInsn[i + 1]);
                }
                case TableSwitchInstruction t -> {
                    markLeader(leaders, labelToInsn.get(t.defaultTarget()));
                    for (Label target : tableTargets(t, elemBci[i])) {
                        markLeader(leaders, labelToInsn.get(target));
                    }
                    markLeader(leaders, nextInsn[i + 1]);
                }
                case LookupSwitchInstruction l -> {
                    markLeader(leaders, labelToInsn.get(l.defaultTarget()));
                    for (SwitchCase sc : l.cases()) {
                        markLeader(leaders, labelToInsn.get(sc.target()));
                    }
                    markLeader(leaders, nextInsn[i + 1]);
                }
                case ReturnInstruction r -> markLeader(leaders, nextInsn[i + 1]);
                case ThrowInstruction t -> markLeader(leaders, nextInsn[i + 1]);
                default -> { }
            }
        }

        // 3. Build RawBlocks in bytecode order.
        List<RawBlock> rawBlocks = new ArrayList<>();
        Map<Integer, RawBlock> insnToBlock = new HashMap<>();
        int prevLeader = -1;
        for (int insnIdx = leaders.nextSetBit(0); insnIdx >= 0; insnIdx = leaders.nextSetBit(insnIdx + 1)) {
            int firstElem = insnIdx;
            if (prevLeader >= 0) {
                rawBlocks.getLast().endElem = firstElem;
            }
            RawBlock rb = new RawBlock(rawBlocks.size(), firstElem, insnIdx, elemLine[insnIdx]);
            rawBlocks.add(rb);
            insnToBlock.put(insnIdx, rb);
            prevLeader = insnIdx;
        }
        if (!rawBlocks.isEmpty()) {
            rawBlocks.getLast().endElem = elements.size();
        }
        // Attach labels to the RawBlock whose firstInsnElem they point to.
        Map<Label, RawBlock> labelToBlock = new IdentityHashMap<>();
        for (Map.Entry<Label, Integer> entry : labelToInsn.entrySet()) {
            RawBlock rb = insnToBlock.get(entry.getValue());
            if (rb != null) {
                rb.labels.add(entry.getKey());
                labelToBlock.put(entry.getKey(), rb);
            }
        }

        // 4. Wire CFG edges (normal + exception).
        for (int bi = 0; bi < rawBlocks.size(); bi++) {
            RawBlock rb = rawBlocks.get(bi);
            Instruction last = null;
            int lastIdx = -1;
            for (int i = rb.firstElem; i < rb.endElem; i++) {
                if (elements.get(i) instanceof Instruction ins) {
                    last = ins;
                    lastIdx = i;
                }
            }
            if (last == null) {
                continue;
            }
            switch (last) {
                case BranchInstruction b -> {
                    addNormalEdge(rb, labelToBlock.get(b.target()));
                    if (b.opcode() != Opcode.GOTO && b.opcode() != Opcode.GOTO_W && bi + 1 < rawBlocks.size()) {
                        addNormalEdge(rb, rawBlocks.get(bi + 1));
                    }
                }
                case TableSwitchInstruction t -> {
                    addNormalEdge(rb, labelToBlock.get(t.defaultTarget()));
                    for (Label target : tableTargets(t, elemBci[lastIdx])) {
                        addNormalEdge(rb, labelToBlock.get(target));
                    }
                }
                case LookupSwitchInstruction l -> {
                    addNormalEdge(rb, labelToBlock.get(l.defaultTarget()));
                    for (SwitchCase sc : l.cases()) {
                        addNormalEdge(rb, labelToBlock.get(sc.target()));
                    }
                }
                case ReturnInstruction r -> { }
                case ThrowInstruction t -> { }
                default -> {
                    if (bi + 1 < rawBlocks.size()) {
                        addNormalEdge(rb, rawBlocks.get(bi + 1));
                    }
                }
            }
        }
        for (ExceptionCatch c : catches) {
            RawBlock startB = labelToBlock.get(c.tryStart());
            RawBlock endB = labelToBlock.get(c.tryEnd());
            RawBlock handlerB = labelToBlock.get(c.handler());
            if (startB == null || handlerB == null) {
                continue;
            }
            handlerB.isHandler = true;
            int endIdx = endB != null ? endB.index : rawBlocks.size();
            for (int bi = startB.index; bi < endIdx; bi++) {
                RawBlock tb = rawBlocks.get(bi);
                if (!tb.exceptionSuccs.contains(handlerB)) {
                    tb.exceptionSuccs.add(handlerB);
                }
            }
        }

        // 5. Mark reachable blocks from entry (following both normal and exception edges).
        if (!rawBlocks.isEmpty()) {
            Deque<RawBlock> q = new ArrayDeque<>();
            rawBlocks.get(0).reachable = true;
            q.add(rawBlocks.get(0));
            while (!q.isEmpty()) {
                RawBlock cur = q.removeFirst();
                for (RawBlock s : cur.normalSuccs) {
                    if (!s.reachable) {
                        s.reachable = true;
                        q.add(s);
                    }
                }
                for (RawBlock s : cur.exceptionSuccs) {
                    if (!s.reachable) {
                        s.reachable = true;
                        q.add(s);
                    }
                }
            }
        }

        // Prune unreachable predecessors so phi wiring only considers reachable edges.
        for (RawBlock rb : rawBlocks) {
            rb.normalPreds.removeIf(p -> !p.reachable);
        }

        // 6. Determine handler-live local slots (locals non-TOP at any reachable catch handler).
        Set<Integer> handlerLiveLocals = new HashSet<>();
        for (RawBlock rb : rawBlocks) {
            if (!rb.reachable || !rb.isHandler) {
                continue;
            }
            FrameTypes.State hs = frameStates[rb.firstInsnElem];
            if (hs != null) {
                for (int s = 0; s < hs.locals().length; s++) {
                    if (hs.locals()[s] != FrameTypes.TOP) {
                        handlerLiveLocals.add(s);
                    }
                }
            } else {
                // Fallback if no StackMapTable: keep all locals backed.
                for (int s = 0; s < maxLocals; s++) {
                    handlerLiveLocals.add(s);
                }
            }
        }

        // 7. Create IR blocks for reachable blocks in original bytecode order.
        //    If bci 0 is itself a branch target (e.g. `while (...)` at method start), prepend a
        //    dedicated entry block so bci 0 becomes a normal loop-header block with phis.
        boolean entryIsLoopHeader = !rawBlocks.isEmpty() && !rawBlocks.get(0).normalPreds.isEmpty();
        Block entryBlock = null;
        if (entryIsLoopHeader) {
            entryBlock = new Block(fn.blocks.size(), false);
            fn.blocks.add(entryBlock);
        }
        List<RawBlock> reachableBlocks = new ArrayList<>();
        for (RawBlock rb : rawBlocks) {
            if (!rb.reachable) {
                // Preserve labels that might be tryEnd of a catch range: attach to next reachable block or endLabels.
                continue;
            }
            Block ir = new Block(fn.blocks.size(), false);
            ir.isHandler = rb.isHandler;
            ir.labels.addAll(rb.labels);
            rb.irBlock = ir;
            fn.blocks.add(ir);
            reachableBlocks.add(rb);
        }
        // Attach labels from any unreachable block (e.g., tryEnd pointing to dead code) to the next reachable block.
        for (int i = 0; i < rawBlocks.size(); i++) {
            RawBlock rb = rawBlocks.get(i);
            if (rb.reachable || rb.labels.isEmpty()) {
                continue;
            }
            Block nextReachable = null;
            for (int j = i + 1; j < rawBlocks.size(); j++) {
                if (rawBlocks.get(j).reachable) {
                    nextReachable = rawBlocks.get(j).irBlock;
                    break;
                }
            }
            if (nextReachable != null) {
                nextReachable.labels.addAll(rb.labels);
            } else {
                fn.endLabels.addAll(rb.labels);
            }
        }

        // 8. Create parameters and compute entry types for each reachable block.
        Value[] entryParamValues = new Value[maxLocals];
        Type[] entryLocalTypes = new Type[maxLocals];
        int slot = 0;
        if (!method.is(AccessFlag.STATIC)) {
            entryLocalTypes[slot] = Type.REF;
            entryParamValues[slot] = fn.newParam(Type.REF, slot);
            slot++;
        }
        for (ClassDesc p : method.method().methodTypeSymbol().parameterList()) {
            Type t = Type.from(TypeKind.from(p));
            entryLocalTypes[slot] = t;
            entryParamValues[slot] = fn.newParam(t, slot);
            slot += t.jvmSlots;
        }

        computeEntryTypes(reachableBlocks, entryLocalTypes);

        // 9. Allocate Phis at merge / loop-header blocks.
        for (RawBlock rb : reachableBlocks) {
            if ((rb.index == 0 && !entryIsLoopHeader) || rb.isHandler) {
                continue;
            }
            boolean needsPhis = (rb.index == 0 && entryIsLoopHeader) || rb.normalPreds.size() > 1;
            if (!needsPhis && rb.normalPreds.size() == 1 && rb.normalPreds.get(0).irBlock.id >= rb.irBlock.id) {
                needsPhis = true;
            }
            if (!needsPhis) {
                continue;
            }
            rb.localPhis = new Phi[maxLocals];
            for (int s = 0; s < maxLocals; s++) {
                Type t = rb.entryLocals[s];
                if (t != null && !handlerLiveLocals.contains(s)) {
                    rb.localPhis[s] = fn.newPhi(rb.irBlock, t);
                }
            }
            rb.stackPhis = new Phi[rb.entryStack.length];
            for (int i = 0; i < rb.entryStack.length; i++) {
                Type t = rb.entryStack[i];
                if (t != null && t != Type.VOID) {
                    rb.stackPhis[i] = fn.newPhi(rb.irBlock, t);
                }
            }
        }

        // If bci 0 is a loop header, populate the pre-entry block to hand parameters into bci 0's phis.
        if (entryIsLoopHeader && !reachableBlocks.isEmpty()) {
            RawBlock b0 = reachableBlocks.get(0);
            for (int s = 0; s < argSlots; s++) {
                if (entryParamValues[s] != null && handlerLiveLocals.contains(s)) {
                    Insn store = fn.emit(entryBlock, Op.STORE_LOCAL, Type.VOID, b0.startLine, entryParamValues[s]);
                    store.localSlot = s;
                    store.localIsRef = entryParamValues[s].type.ref;
                }
            }
            Insn jmp = fn.emit(entryBlock, Op.GOTO, Type.VOID, b0.startLine);
            jmp.target = b0.irBlock;
            jmp.backEdge = false;
            entryBlock.succs.add(b0.irBlock);
            b0.irBlock.preds.add(entryBlock);
        }

        // 10. Translate each reachable block in bytecode order.
        for (int bi = 0; bi < reachableBlocks.size(); bi++) {
            RawBlock rb = reachableBlocks.get(bi);
            Value[] locals = new Value[maxLocals];
            List<Value> stack = new ArrayList<>();

            if (rb.index == 0 && !entryIsLoopHeader) {
                System.arraycopy(entryParamValues, 0, locals, 0, maxLocals);
                // Initialize handler-live parameter slots at entry of B0.
                for (int s = 0; s < argSlots; s++) {
                    if (entryParamValues[s] != null && handlerLiveLocals.contains(s)) {
                        Insn store = fn.emit(rb.irBlock, Op.STORE_LOCAL, Type.VOID, rb.startLine, entryParamValues[s]);
                        store.localSlot = s;
                        store.localIsRef = entryParamValues[s].type.ref;
                    }
                }
            } else if (rb.isHandler) {
                Insn caught = fn.emit(rb.irBlock, Op.CATCH_EXCEPTION, Type.REF, rb.startLine);
                stack.add(caught.result);
                // Handler blocks read handler-live locals via LOAD_LOCAL on demand; other locals are dead.
            } else if (rb.localPhis != null) {
                for (int s = 0; s < maxLocals; s++) {
                    if (rb.localPhis[s] != null) {
                        locals[s] = rb.localPhis[s].result;
                    }
                }
                for (int i = 0; i < rb.stackPhis.length; i++) {
                    if (rb.stackPhis[i] != null) {
                        Value v = rb.stackPhis[i].result;
                        stack.add(v);
                        if (v.type.jvmSlots == 2) {
                            stack.add(SECOND_HALF);
                        }
                    }
                }
            } else {
                // Single non-back-edge predecessor: inherit its exit state directly.
                RawBlock pred = rb.normalPreds.get(0);
                System.arraycopy(pred.exitLocals, 0, locals, 0, maxLocals);
                stack.addAll(Arrays.asList(pred.exitStack));
            }

            currentLine = rb.startLine;
            for (int i = rb.firstElem; i < rb.endElem; i++) {
                CodeElement e = elements.get(i);
                if (e instanceof LineNumber ln) {
                    currentLine = ln.line();
                } else if (e instanceof Instruction ins) {
                    int[] hrefs = handlerRefLocals(frameStates[i], handlerLiveLocals);
                    translateInstruction(rb, ins, elemBci[i], locals, stack, handlerLiveLocals, hrefs, labelToBlock);
                }
            }

            // If block didn't end with an explicit terminator, fall through to next reachable block.
            if (rb.irBlock.terminator() == null && !rb.normalSuccs.isEmpty()) {
                RawBlock fall = rb.normalSuccs.get(0);
                Insn jmp = fn.emit(rb.irBlock, Op.GOTO, Type.VOID, currentLine);
                jmp.target = fall.irBlock;
                jmp.backEdge = fall.irBlock.id <= rb.irBlock.id;
                jmp.handlerRefLocals = handlerRefLocals(frameStates[rb.endElem - 1], handlerLiveLocals);
            }

            rb.exitLocals = locals;
            rb.exitStack = stack.toArray(Value[]::new);

            // Populate IR succs/preds.
            for (RawBlock s : rb.normalSuccs) {
                if (!rb.irBlock.succs.contains(s.irBlock)) {
                    rb.irBlock.succs.add(s.irBlock);
                    s.irBlock.preds.add(rb.irBlock);
                }
            }
        }

        // 11. Wire phi inputs from every reachable predecessor.
        for (RawBlock rb : reachableBlocks) {
            if (rb.localPhis == null) {
                continue;
            }
            if (rb.index == 0 && entryIsLoopHeader) {
                for (int s = 0; s < maxLocals; s++) {
                    if (rb.localPhis[s] != null) {
                        Value v = entryParamValues[s];
                        if (v == null) {
                            throw error("missing entry phi input for local " + s + " at " + rb.irBlock);
                        }
                        rb.localPhis[s].addInput(entryBlock, v);
                    }
                }
            }
            for (RawBlock pred : rb.normalPreds) {
                for (int s = 0; s < maxLocals; s++) {
                    if (rb.localPhis[s] != null) {
                        Value v = pred.exitLocals[s];
                        if (v == null) {
                            throw error("missing phi input for local " + s + " from " + pred.irBlock + " to " + rb.irBlock);
                        }
                        rb.localPhis[s].addInput(pred.irBlock, v);
                    }
                }
                for (int i = 0; i < rb.stackPhis.length; i++) {
                    if (rb.stackPhis[i] != null) {
                        Value v = pred.exitStack[i];
                        if (v == null || v == SECOND_HALF) {
                            throw error("missing phi input for stack " + i + " from " + pred.irBlock + " to " + rb.irBlock);
                        }
                        rb.stackPhis[i].addInput(pred.irBlock, v);
                    }
                }
            }
        }

        return fn;
    }

    private void computeEntryTypes(List<RawBlock> reachableBlocks, Type[] entryLocals) {
        if (reachableBlocks.isEmpty()) {
            return;
        }
        RawBlock entry = reachableBlocks.get(0);
        entry.entryLocals = entryLocals.clone();
        entry.entryStack = new Type[0];

        // Seed from StackMapTable wherever available.
        for (RawBlock rb : reachableBlocks) {
            for (Label l : rb.labels) {
                StackMapFrameInfo sm = stackMaps.get(l);
                if (sm != null) {
                    rb.entryLocals = decodeLocals(sm);
                    rb.entryStack = decodeStack(sm);
                    break;
                }
            }
        }

        // Forward-propagate types to any block lacking a StackMapFrameInfo.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (RawBlock rb : reachableBlocks) {
                if (rb.entryLocals == null) {
                    continue;
                }
                Type[] locals = rb.entryLocals.clone();
                List<Type> stack = new ArrayList<>(Arrays.asList(rb.entryStack));
                for (int i = rb.firstElem; i < rb.endElem; i++) {
                    if (elements.get(i) instanceof Instruction ins) {
                        stepTypes(ins, locals, stack);
                    }
                }
                Type[] outStack = stack.toArray(Type[]::new);
                for (RawBlock succ : rb.normalSuccs) {
                    if (succ.entryLocals == null) {
                        succ.entryLocals = locals.clone();
                        succ.entryStack = outStack.clone();
                        changed = true;
                    }
                }
            }
        }
    }

    private Type[] decodeLocals(StackMapFrameInfo sm) {
        Type[] res = new Type[maxLocals];
        int slot = 0;
        for (StackMapFrameInfo.VerificationTypeInfo v : sm.locals()) {
            Type t = verificationType(v);
            if (t == null) {
                slot++;
            } else {
                res[slot] = t;
                slot += t.jvmSlots;
            }
        }
        return res;
    }

    private Type[] decodeStack(StackMapFrameInfo sm) {
        List<Type> res = new ArrayList<>();
        for (StackMapFrameInfo.VerificationTypeInfo v : sm.stack()) {
            Type t = verificationType(v);
            if (t == null) {
                res.add(Type.VOID);
            } else {
                res.add(t);
                if (t.jvmSlots == 2) {
                    res.add(Type.VOID);
                }
            }
        }
        return res.toArray(Type[]::new);
    }

    private static Type verificationType(StackMapFrameInfo.VerificationTypeInfo v) {
        return switch (v.tag()) {
            case StackMapFrameInfo.VerificationTypeInfo.ITEM_TOP -> null;
            case StackMapFrameInfo.VerificationTypeInfo.ITEM_INTEGER -> Type.INT;
            case StackMapFrameInfo.VerificationTypeInfo.ITEM_FLOAT -> Type.FLOAT;
            case StackMapFrameInfo.VerificationTypeInfo.ITEM_LONG -> Type.LONG;
            case StackMapFrameInfo.VerificationTypeInfo.ITEM_DOUBLE -> Type.DOUBLE;
            default -> Type.REF;
        };
    }

    private void stepTypes(Instruction i, Type[] locals, List<Type> stack) {
        switch (i) {
            case LoadInstruction l -> pushType(stack, Type.from(l.typeKind()));
            case StoreInstruction s -> {
                Type t = Type.from(s.typeKind());
                popType(stack, t.jvmSlots);
                locals[s.slot()] = t;
                if (t.jvmSlots == 2 && s.slot() + 1 < locals.length) {
                    locals[s.slot() + 1] = null;
                }
            }
            case IncrementInstruction inc -> { }
            case ConstantInstruction c -> pushType(stack,
                    c.opcode() == Opcode.ACONST_NULL ? Type.REF : Type.from(c.typeKind()));
            case OperatorInstruction op -> {
                switch (op.opcode()) {
                    case ARRAYLENGTH -> {
                        popType(stack, 1);
                        pushType(stack, Type.INT);
                    }
                    case INEG, FNEG, LNEG, DNEG -> { }
                    case LCMP, DCMPL, DCMPG -> {
                        popType(stack, 4);
                        pushType(stack, Type.INT);
                    }
                    case FCMPL, FCMPG -> {
                        popType(stack, 2);
                        pushType(stack, Type.INT);
                    }
                    case LSHL, LSHR, LUSHR -> popType(stack, 1);
                    default -> popType(stack, op.typeKind().slotSize());
                }
            }
            case ConvertInstruction c -> {
                popType(stack, c.fromType().slotSize());
                pushType(stack, Type.from(c.toType()));
            }
            case BranchInstruction b -> {
                switch (b.opcode()) {
                    case GOTO, GOTO_W -> { }
                    case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL -> popType(stack, 1);
                    default -> popType(stack, 2);
                }
            }
            case TableSwitchInstruction t -> popType(stack, 1);
            case LookupSwitchInstruction l -> popType(stack, 1);
            case StackInstruction s -> shuffleTypes(stack, s.opcode());
            case FieldInstruction f -> {
                Type t = Type.from(TypeKind.from(f.typeSymbol()));
                switch (f.opcode()) {
                    case GETSTATIC -> pushType(stack, t);
                    case PUTSTATIC -> popType(stack, t.jvmSlots);
                    case GETFIELD -> {
                        popType(stack, 1);
                        pushType(stack, t);
                    }
                    case PUTFIELD -> popType(stack, 1 + t.jvmSlots);
                    default -> { }
                }
            }
            case InvokeInstruction inv -> {
                popType(stack, argSlots(inv.typeSymbol()) + (inv.opcode() == Opcode.INVOKESTATIC ? 0 : 1));
                pushType(stack, Type.from(TypeKind.from(inv.typeSymbol().returnType())));
            }
            case InvokeDynamicInstruction indy -> {
                popType(stack, argSlots(indy.typeSymbol()));
                pushType(stack, Type.from(TypeKind.from(indy.typeSymbol().returnType())));
            }
            case NewObjectInstruction n -> pushType(stack, Type.REF);
            case NewPrimitiveArrayInstruction n -> {
                popType(stack, 1);
                pushType(stack, Type.REF);
            }
            case NewReferenceArrayInstruction n -> {
                popType(stack, 1);
                pushType(stack, Type.REF);
            }
            case NewMultiArrayInstruction n -> {
                popType(stack, n.dimensions());
                pushType(stack, Type.REF);
            }
            case ArrayLoadInstruction l -> {
                popType(stack, 2);
                pushType(stack, Type.from(l.typeKind()));
            }
            case ArrayStoreInstruction s -> popType(stack, 2 + s.typeKind().slotSize());
            case TypeCheckInstruction t -> {
                popType(stack, 1);
                pushType(stack, t.opcode() == Opcode.CHECKCAST ? Type.REF : Type.INT);
            }
            case MonitorInstruction m -> popType(stack, 1);
            case ReturnInstruction r -> stack.clear();
            case ThrowInstruction t -> stack.clear();
            default -> { }
        }
    }

    private static void pushType(List<Type> stack, Type t) {
        if (t == Type.VOID) {
            return;
        }
        stack.add(t);
        if (t.jvmSlots == 2) {
            stack.add(Type.VOID);
        }
    }

    private static void popType(List<Type> stack, int n) {
        for (int i = 0; i < n; i++) {
            stack.removeLast();
        }
    }

    private static void shuffleTypes(List<Type> s, Opcode op) {
        int n = s.size();
        Type v1 = n > 0 ? s.get(n - 1) : Type.VOID;
        Type v2 = n > 1 ? s.get(n - 2) : Type.VOID;
        Type v3 = n > 2 ? s.get(n - 3) : Type.VOID;
        Type v4 = n > 3 ? s.get(n - 4) : Type.VOID;
        switch (op) {
            case POP -> popType(s, 1);
            case POP2 -> popType(s, 2);
            case DUP -> s.add(v1);
            case DUP2 -> {
                s.add(v2);
                s.add(v1);
            }
            case SWAP -> {
                s.set(n - 1, v2);
                s.set(n - 2, v1);
            }
            case DUP_X1 -> replaceTop(s, 2, v1, v2, v1);
            case DUP_X2 -> replaceTop(s, 3, v1, v3, v2, v1);
            case DUP2_X1 -> replaceTop(s, 3, v2, v1, v3, v2, v1);
            case DUP2_X2 -> replaceTop(s, 4, v2, v1, v4, v3, v2, v1);
            default -> { }
        }
    }

    @SafeVarargs
    private static <T> void replaceTop(List<T> s, int popped, T... pushed) {
        for (int i = 0; i < popped; i++) {
            s.removeLast();
        }
        for (T item : pushed) {
            s.add(item);
        }
    }

    private void translateInstruction(RawBlock rb, Instruction ins, int bci, Value[] locals, List<Value> stack,
            Set<Integer> handlerLiveLocals, int[] hrefs, Map<Label, RawBlock> labelToBlock) {
        Block block = rb.irBlock;
        switch (ins) {
            case LoadInstruction l -> {
                Type t = Type.from(l.typeKind());
                Value v;
                if (handlerLiveLocals.contains(l.slot())) {
                    Insn load = fn.emit(block, Op.LOAD_LOCAL, t, currentLine);
                    load.localSlot = l.slot();
                    load.localIsRef = t.ref;
                    v = load.result;
                } else {
                    v = locals[l.slot()];
                }
                pushVal(stack, v);
            }
            case StoreInstruction s -> {
                Type t = Type.from(s.typeKind());
                Value v = popVal(stack, t);
                if (handlerLiveLocals.contains(s.slot())) {
                    Insn store = fn.emit(block, Op.STORE_LOCAL, Type.VOID, currentLine, v);
                    store.localSlot = s.slot();
                    store.localIsRef = t.ref;
                } else {
                    locals[s.slot()] = v;
                    if (t.jvmSlots == 2 && s.slot() + 1 < locals.length) {
                        locals[s.slot() + 1] = null;
                    }
                }
            }
            case IncrementInstruction inc -> {
                Value cur;
                if (handlerLiveLocals.contains(inc.slot())) {
                    Insn load = fn.emit(block, Op.LOAD_LOCAL, Type.INT, currentLine);
                    load.localSlot = inc.slot();
                    load.localIsRef = false;
                    cur = load.result;
                } else {
                    cur = locals[inc.slot()];
                }
                Value c = emitConstInt(block, inc.constant());
                Insn add = fn.emit(block, Op.IADD, Type.INT, currentLine, cur, c);
                if (handlerLiveLocals.contains(inc.slot())) {
                    Insn store = fn.emit(block, Op.STORE_LOCAL, Type.VOID, currentLine, add.result);
                    store.localSlot = inc.slot();
                    store.localIsRef = false;
                } else {
                    locals[inc.slot()] = add.result;
                }
            }
            case ConstantInstruction c -> pushVal(stack, emitConstant(block, c));
            case OperatorInstruction op -> translateOperator(block, op.opcode(), stack, hrefs);
            case ConvertInstruction c -> translateConvert(block, c.opcode(), stack);
            case BranchInstruction b -> translateBranch(rb, b, stack, hrefs, labelToBlock);
            case TableSwitchInstruction t -> {
                Value key = popVal(stack, Type.INT);
                List<Label> targets = tableTargets(t, bci);
                Insn sw = fn.emit(block, Op.TABLE_SWITCH, Type.VOID, currentLine, key);
                sw.switchLow = t.lowValue();
                sw.target = labelToBlock.get(t.defaultTarget()).irBlock;
                sw.backEdge = sw.target.id <= block.id;
                sw.switchTargets = new Block[targets.size()];
                for (int i = 0; i < targets.size(); i++) {
                    sw.switchTargets[i] = labelToBlock.get(targets.get(i)).irBlock;
                    if (sw.switchTargets[i].id <= block.id) {
                        sw.backEdge = true;
                    }
                }
                sw.handlerRefLocals = hrefs;
            }
            case LookupSwitchInstruction l -> {
                Value key = popVal(stack, Type.INT);
                Insn sw = fn.emit(block, Op.LOOKUP_SWITCH, Type.VOID, currentLine, key);
                sw.target = labelToBlock.get(l.defaultTarget()).irBlock;
                sw.backEdge = sw.target.id <= block.id;
                List<SwitchCase> cases = l.cases();
                sw.switchKeys = new int[cases.size()];
                sw.switchTargets = new Block[cases.size()];
                for (int i = 0; i < cases.size(); i++) {
                    sw.switchKeys[i] = cases.get(i).caseValue();
                    sw.switchTargets[i] = labelToBlock.get(cases.get(i).target()).irBlock;
                    if (sw.switchTargets[i].id <= block.id) {
                        sw.backEdge = true;
                    }
                }
                sw.handlerRefLocals = hrefs;
            }
            case StackInstruction s -> shuffleValues(stack, s.opcode());
            case FieldInstruction f -> translateField(block, f, stack, hrefs);
            case InvokeInstruction inv -> translateInvoke(block, inv, stack, hrefs);
            case InvokeDynamicInstruction indy -> translateInvokeDynamic(block, indy, stack, hrefs);
            case ReturnInstruction r -> {
                Type t = Type.from(r.typeKind());
                Insn ret = t == Type.VOID
                        ? fn.emit(block, Op.RETURN, Type.VOID, currentLine)
                        : fn.emit(block, Op.RETURN, Type.VOID, currentLine, popVal(stack, t));
                ret.handlerRefLocals = hrefs;
            }
            case ArrayLoadInstruction l -> {
                Value idx = popVal(stack, Type.INT);
                Value arr = popVal(stack, Type.REF);
                Insn load = fn.emit(block, Op.ARRAY_LOAD, Type.from(l.typeKind()), currentLine, arr, idx);
                load.typeKind = l.typeKind();
                load.handlerRefLocals = hrefs;
                pushVal(stack, load.result);
            }
            case ArrayStoreInstruction s -> {
                Type t = Type.from(s.typeKind());
                Value val = popVal(stack, t);
                Value idx = popVal(stack, Type.INT);
                Value arr = popVal(stack, Type.REF);
                Insn store = fn.emit(block, Op.ARRAY_STORE, Type.VOID, currentLine, arr, idx, val);
                store.typeKind = s.typeKind();
                store.handlerRefLocals = hrefs;
            }
            case ThrowInstruction t -> {
                Value ex = popVal(stack, Type.REF);
                Insn thr = fn.emit(block, Op.THROW, Type.VOID, currentLine, ex);
                thr.handlerRefLocals = hrefs;
            }
            case NewObjectInstruction n -> {
                String className = n.className().asInternalName();
                if (pool.get(className).flags().has(AccessFlag.ABSTRACT)) {
                    throw error("cannot instantiate abstract class or interface " + className);
                }
                Insn nw = fn.emit(block, Op.NEW_OBJECT, Type.REF, currentLine);
                nw.owner = className;
                nw.handlerRefLocals = hrefs;
                pushVal(stack, nw.result);
            }
            case NewPrimitiveArrayInstruction n -> {
                Value len = popVal(stack, Type.INT);
                Insn nw = fn.emit(block, Op.NEW_ARRAY, Type.REF, currentLine, len);
                nw.descriptor = "[" + n.typeKind().upperBound().descriptorString();
                nw.handlerRefLocals = hrefs;
                pushVal(stack, nw.result);
            }
            case NewReferenceArrayInstruction n -> {
                Value len = popVal(stack, Type.INT);
                Insn nw = fn.emit(block, Op.NEW_ARRAY, Type.REF, currentLine, len);
                nw.descriptor = "[" + descriptorOf(n.componentType().asInternalName());
                nw.handlerRefLocals = hrefs;
                pushVal(stack, nw.result);
            }
            case NewMultiArrayInstruction n -> {
                int dims = n.dimensions();
                Value[] counts = new Value[dims];
                for (int i = dims - 1; i >= 0; i--) {
                    counts[i] = popVal(stack, Type.INT);
                }
                Insn nw = fn.emit(block, Op.NEW_MULTI_ARRAY, Type.REF, currentLine, counts);
                nw.descriptor = n.arrayType().asInternalName();
                nw.imm = dims;
                nw.handlerRefLocals = hrefs;
                pushVal(stack, nw.result);
            }
            case TypeCheckInstruction t -> {
                Value obj = popVal(stack, Type.REF);
                String tib = program.requireTib(t.type().asInternalName());
                Op op = t.opcode() == Opcode.CHECKCAST ? Op.CHECKCAST : Op.INSTANCEOF;
                Insn tc = fn.emit(block, op, op == Op.CHECKCAST ? Type.REF : Type.INT, currentLine, obj);
                tc.str = tib;
                tc.handlerRefLocals = hrefs;
                pushVal(stack, tc.result);
            }
            case MonitorInstruction m -> {
                Value obj = popVal(stack, Type.REF);
                Op op = m.opcode() == Opcode.MONITORENTER ? Op.MONITOR_ENTER : Op.MONITOR_EXIT;
                Insn mon = fn.emit(block, op, Type.VOID, currentLine, obj);
                mon.handlerRefLocals = hrefs;
            }
            case NopInstruction n -> { }
            default -> throw error("unsupported bytecode " + ins.opcode().name().toLowerCase());
        }
    }

    private Value emitConstInt(Block block, int value) {
        Insn c = fn.emit(block, Op.CONST_INT, Type.INT, currentLine);
        c.imm = value;
        return c.result;
    }

    private Value emitConstant(Block block, ConstantInstruction c) {
        if (c.opcode() == Opcode.ACONST_NULL) {
            return fn.emit(block, Op.CONST_NULL, Type.REF, currentLine).result;
        }
        return switch (c.constantValue()) {
            case Integer v -> emitConstInt(block, v);
            case Long v -> {
                Insn ins = fn.emit(block, Op.CONST_LONG, Type.LONG, currentLine);
                ins.imm = v;
                yield ins.result;
            }
            case Float v -> {
                Insn ins = fn.emit(block, Op.CONST_FLOAT, Type.FLOAT, currentLine);
                ins.imm = Float.floatToRawIntBits(v);
                yield ins.result;
            }
            case Double v -> {
                Insn ins = fn.emit(block, Op.CONST_DOUBLE, Type.DOUBLE, currentLine);
                ins.imm = Double.doubleToRawLongBits(v);
                yield ins.result;
            }
            case String s -> {
                Insn ins = fn.emit(block, Op.CONST_STRING, Type.REF, currentLine);
                ins.str = program.requireString(s);
                yield ins.result;
            }
            case ClassDesc type when !type.isPrimitive() -> {
                String name = type.isArray() ? type.descriptorString()
                        : type.descriptorString().substring(1, type.descriptorString().length() - 1);
                Insn ins = fn.emit(block, Op.CONST_CLASS, Type.REF, currentLine);
                ins.str = program.requireTib(name);
                yield ins.result;
            }
            default -> throw error("unsupported constant " + c.constantValue());
        };
    }

    private void translateOperator(Block block, Opcode opcode, List<Value> stack, int[] hrefs) {
        switch (opcode) {
            case IADD -> binary(block, Op.IADD, Type.INT, stack, hrefs);
            case ISUB -> binary(block, Op.ISUB, Type.INT, stack, hrefs);
            case IMUL -> binary(block, Op.IMUL, Type.INT, stack, hrefs);
            case IDIV -> binary(block, Op.IDIV, Type.INT, stack, hrefs);
            case IREM -> binary(block, Op.IREM, Type.INT, stack, hrefs);
            case IAND -> binary(block, Op.IAND, Type.INT, stack, hrefs);
            case IOR -> binary(block, Op.IOR, Type.INT, stack, hrefs);
            case IXOR -> binary(block, Op.IXOR, Type.INT, stack, hrefs);
            case ISHL -> binary(block, Op.ISHL, Type.INT, stack, hrefs);
            case ISHR -> binary(block, Op.ISHR, Type.INT, stack, hrefs);
            case IUSHR -> binary(block, Op.IUSHR, Type.INT, stack, hrefs);
            case INEG -> unary(block, Op.INEG, Type.INT, stack);
            case LADD -> binary(block, Op.LADD, Type.LONG, stack, hrefs);
            case LSUB -> binary(block, Op.LSUB, Type.LONG, stack, hrefs);
            case LMUL -> binary(block, Op.LMUL, Type.LONG, stack, hrefs);
            case LDIV -> binary(block, Op.LDIV, Type.LONG, stack, hrefs);
            case LREM -> binary(block, Op.LREM, Type.LONG, stack, hrefs);
            case LAND -> binary(block, Op.LAND, Type.LONG, stack, hrefs);
            case LOR -> binary(block, Op.LOR, Type.LONG, stack, hrefs);
            case LXOR -> binary(block, Op.LXOR, Type.LONG, stack, hrefs);
            case LNEG -> unary(block, Op.LNEG, Type.LONG, stack);
            case LSHL, LSHR, LUSHR -> {
                Value shift = popVal(stack, Type.INT);
                Value val = popVal(stack, Type.LONG);
                Op op = opcode == Opcode.LSHL ? Op.LSHL : opcode == Opcode.LSHR ? Op.LSHR : Op.LUSHR;
                pushVal(stack, fn.emit(block, op, Type.LONG, currentLine, val, shift).result);
            }
            case LCMP -> {
                Value b = popVal(stack, Type.LONG);
                Value a = popVal(stack, Type.LONG);
                pushVal(stack, fn.emit(block, Op.LCMP, Type.INT, currentLine, a, b).result);
            }
            case FADD -> binary(block, Op.FADD, Type.FLOAT, stack, hrefs);
            case FSUB -> binary(block, Op.FSUB, Type.FLOAT, stack, hrefs);
            case FMUL -> binary(block, Op.FMUL, Type.FLOAT, stack, hrefs);
            case FDIV -> binary(block, Op.FDIV, Type.FLOAT, stack, hrefs);
            case FREM -> binary(block, Op.FREM, Type.FLOAT, stack, hrefs);
            case FNEG -> unary(block, Op.FNEG, Type.FLOAT, stack);
            case FCMPL, FCMPG -> {
                Value b = popVal(stack, Type.FLOAT);
                Value a = popVal(stack, Type.FLOAT);
                pushVal(stack, fn.emit(block, opcode == Opcode.FCMPL ? Op.FCMPL : Op.FCMPG, Type.INT, currentLine, a, b).result);
            }
            case DADD -> binary(block, Op.DADD, Type.DOUBLE, stack, hrefs);
            case DSUB -> binary(block, Op.DSUB, Type.DOUBLE, stack, hrefs);
            case DMUL -> binary(block, Op.DMUL, Type.DOUBLE, stack, hrefs);
            case DDIV -> binary(block, Op.DDIV, Type.DOUBLE, stack, hrefs);
            case DREM -> binary(block, Op.DREM, Type.DOUBLE, stack, hrefs);
            case DNEG -> unary(block, Op.DNEG, Type.DOUBLE, stack);
            case DCMPL, DCMPG -> {
                Value b = popVal(stack, Type.DOUBLE);
                Value a = popVal(stack, Type.DOUBLE);
                pushVal(stack, fn.emit(block, opcode == Opcode.DCMPL ? Op.DCMPL : Op.DCMPG, Type.INT, currentLine, a, b).result);
            }
            case ARRAYLENGTH -> {
                Value arr = popVal(stack, Type.REF);
                Insn len = fn.emit(block, Op.ARRAY_LENGTH, Type.INT, currentLine, arr);
                len.handlerRefLocals = hrefs;
                pushVal(stack, len.result);
            }
            default -> throw error("unsupported operator " + opcode.name().toLowerCase());
        }
    }

    private void binary(Block block, Op op, Type type, List<Value> stack, int[] hrefs) {
        Value b = popVal(stack, type);
        Value a = popVal(stack, type);
        Insn ins = fn.emit(block, op, type, currentLine, a, b);
        ins.handlerRefLocals = hrefs;
        pushVal(stack, ins.result);
    }

    private void unary(Block block, Op op, Type type, List<Value> stack) {
        Value a = popVal(stack, type);
        pushVal(stack, fn.emit(block, op, type, currentLine, a).result);
    }

    private void translateConvert(Block block, Opcode opcode, List<Value> stack) {
        switch (opcode) {
            case I2L -> convert(block, Op.I2L, Type.INT, Type.LONG, stack);
            case L2I -> convert(block, Op.L2I, Type.LONG, Type.INT, stack);
            case I2B -> convert(block, Op.I2B, Type.INT, Type.INT, stack);
            case I2C -> convert(block, Op.I2C, Type.INT, Type.INT, stack);
            case I2S -> convert(block, Op.I2S, Type.INT, Type.INT, stack);
            case I2F -> convert(block, Op.I2F, Type.INT, Type.FLOAT, stack);
            case I2D -> convert(block, Op.I2D, Type.INT, Type.DOUBLE, stack);
            case L2F -> convert(block, Op.L2F, Type.LONG, Type.FLOAT, stack);
            case L2D -> convert(block, Op.L2D, Type.LONG, Type.DOUBLE, stack);
            case F2D -> convert(block, Op.F2D, Type.FLOAT, Type.DOUBLE, stack);
            case D2F -> convert(block, Op.D2F, Type.DOUBLE, Type.FLOAT, stack);
            case F2I -> convert(block, Op.F2I, Type.FLOAT, Type.INT, stack);
            case F2L -> convert(block, Op.F2L, Type.FLOAT, Type.LONG, stack);
            case D2I -> convert(block, Op.D2I, Type.DOUBLE, Type.INT, stack);
            case D2L -> convert(block, Op.D2L, Type.DOUBLE, Type.LONG, stack);
            default -> throw error("unsupported conversion " + opcode.name().toLowerCase());
        }
    }

    private void convert(Block block, Op op, Type from, Type to, List<Value> stack) {
        Value v = popVal(stack, from);
        pushVal(stack, fn.emit(block, op, to, currentLine, v).result);
    }

    private void translateBranch(RawBlock rb, BranchInstruction b, List<Value> stack, int[] hrefs,
            Map<Label, RawBlock> labelToBlock) {
        Block block = rb.irBlock;
        Block target = labelToBlock.get(b.target()).irBlock;
        Block fall = rb.normalSuccs.size() > 1 ? rb.normalSuccs.get(1).irBlock
                : (rb.normalSuccs.size() == 1 ? rb.normalSuccs.get(0).irBlock : null);
        Insn br;
        switch (b.opcode()) {
            case GOTO, GOTO_W -> {
                br = fn.emit(block, Op.GOTO, Type.VOID, currentLine);
                br.target = target;
            }
            case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE -> {
                Value v = popVal(stack, Type.INT);
                br = fn.emit(block, Op.IF_ZERO, Type.VOID, currentLine, v);
                br.cond = Function.branchCond(b.opcode());
                br.target = target;
                br.fallthrough = fall;
            }
            case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE -> {
                Value r = popVal(stack, Type.INT);
                Value l = popVal(stack, Type.INT);
                br = fn.emit(block, Op.IF_CMP, Type.VOID, currentLine, l, r);
                br.cond = Function.branchCond(b.opcode());
                br.target = target;
                br.fallthrough = fall;
            }
            case IF_ACMPEQ, IF_ACMPNE -> {
                Value r = popVal(stack, Type.REF);
                Value l = popVal(stack, Type.REF);
                br = fn.emit(block, Op.IF_CMP, Type.VOID, currentLine, l, r);
                br.cond = Function.branchCond(b.opcode());
                br.target = target;
                br.fallthrough = fall;
            }
            case IFNULL, IFNONNULL -> {
                Value v = popVal(stack, Type.REF);
                br = fn.emit(block, Op.IF_NULL, Type.VOID, currentLine, v);
                br.cond = b.opcode() == Opcode.IFNULL ? duke.compiler.asm.Cond.E : duke.compiler.asm.Cond.NE;
                br.target = target;
                br.fallthrough = fall;
            }
            default -> throw error("unsupported branch " + b.opcode().name().toLowerCase());
        }
        br.backEdge = br.target.id <= block.id || (br.fallthrough != null && br.fallthrough.id <= block.id);
        br.handlerRefLocals = hrefs;
    }

    private void translateField(Block block, FieldInstruction f, List<Value> stack, int[] hrefs) {
        String descriptor = f.type().stringValue();
        ClassPool.ResolvedField field = pool.resolveField(f.owner().asInternalName(), f.name().stringValue(), descriptor);
        boolean isStatic = field.field().flags().has(AccessFlag.STATIC);
        boolean wantStatic = f.opcode() == Opcode.GETSTATIC || f.opcode() == Opcode.PUTSTATIC;
        if (isStatic != wantStatic) {
            throw error("field " + field.ownerName() + "." + field.name() + (isStatic ? " is" : " is not") + " static");
        }
        Type t = Type.fromDescriptor(descriptor);
        switch (f.opcode()) {
            case GETSTATIC -> {
                Insn ins = fn.emit(block, Op.GETSTATIC, t, currentLine);
                ins.extra = field;
                ins.descriptor = descriptor;
                ins.handlerRefLocals = hrefs;
                pushVal(stack, ins.result);
            }
            case PUTSTATIC -> {
                Value val = popVal(stack, t);
                Insn ins = fn.emit(block, Op.PUTSTATIC, Type.VOID, currentLine, val);
                ins.extra = field;
                ins.descriptor = descriptor;
                ins.handlerRefLocals = hrefs;
            }
            case GETFIELD -> {
                Value obj = popVal(stack, Type.REF);
                Insn ins = fn.emit(block, Op.GETFIELD, t, currentLine, obj);
                ins.extra = field;
                ins.descriptor = descriptor;
                ins.handlerRefLocals = hrefs;
                pushVal(stack, ins.result);
            }
            case PUTFIELD -> {
                Value val = popVal(stack, t);
                Value obj = popVal(stack, Type.REF);
                Insn ins = fn.emit(block, Op.PUTFIELD, Type.VOID, currentLine, obj, val);
                ins.extra = field;
                ins.descriptor = descriptor;
                ins.handlerRefLocals = hrefs;
            }
            default -> throw new IllegalStateException(f.opcode().name());
        }
    }

    private void translateInvoke(Block block, InvokeInstruction inv, List<Value> stack, int[] hrefs) {
        String owner = inv.owner().asInternalName();
        String name = inv.name().stringValue();
        String descriptor = inv.type().stringValue();
        MethodTypeDesc type = inv.typeSymbol();
        boolean isStatic = inv.opcode() == Opcode.INVOKESTATIC;
        List<ClassDesc> params = type.parameterList();
        Value[] args = new Value[params.size() + (isStatic ? 0 : 1)];
        for (int i = params.size() - 1; i >= 0; i--) {
            args[i + (isStatic ? 0 : 1)] = popVal(stack, Type.from(TypeKind.from(params.get(i))));
        }
        if (!isStatic) {
            args[0] = popVal(stack, Type.REF);
        }
        Type ret = Type.from(TypeKind.from(type.returnType()));

        if (isStatic && owner.equals(MAGIC)) {
            translateMagic(block, name, ret, args, stack, hrefs);
            return;
        }

        Op op = switch (inv.opcode()) {
            case INVOKESTATIC -> Op.CALL_STATIC;
            case INVOKESPECIAL -> Op.CALL_SPECIAL;
            case INVOKEVIRTUAL -> Op.CALL_VIRTUAL;
            case INVOKEINTERFACE -> Op.CALL_INTERFACE;
            default -> throw error("unsupported call " + inv.opcode().name().toLowerCase() + " to " + owner + "." + name);
        };
        ClassPool.ResolvedMethod m = pool.resolveMethod(owner, name, descriptor);
        if (op == Op.CALL_STATIC && !m.is(AccessFlag.STATIC)) {
            throw error(m.ownerName() + "." + name + " is not static");
        }
        if (op == Op.CALL_VIRTUAL && m.is(AccessFlag.STATIC)) {
            throw error(m.ownerName() + "." + name + " is static");
        }
        if (m.is(AccessFlag.NATIVE)) {
            throw error("call to native method " + m.ownerName() + "." + m.name() + "; only " + MAGIC + " intrinsics may be native");
        }
        Insn call = fn.emit(block, op, ret, currentLine, args);
        call.owner = owner;
        call.name = name;
        call.descriptor = descriptor;
        call.methodType = type;
        call.extra = m;
        call.handlerRefLocals = hrefs;
        if (ret != Type.VOID) {
            pushVal(stack, call.result);
        }
    }

    private void translateMagic(Block block, String name, Type ret, Value[] args, List<Value> stack, int[] hrefs) {
        switch (name) {
            case "doubleToRawLongBits", "longBitsToDouble", "floatToRawIntBits", "intBitsToFloat",
                    "addressOf", "toObject" -> {
                Insn copy = fn.emit(block, Op.COPY, ret, currentLine, args[0]);
                pushVal(stack, copy.result);
            }
            default -> {
                Insn m = fn.emit(block, Op.MAGIC, ret, currentLine, args);
                m.name = name;
                m.handlerRefLocals = hrefs;
                if (ret != Type.VOID) {
                    pushVal(stack, m.result);
                }
            }
        }
    }

    private void translateInvokeDynamic(Block block, InvokeDynamicInstruction indy, List<Value> stack, int[] hrefs) {
        if (indy.bootstrapMethod().owner().displayName().equals("StringConcatFactory")) {
            throw error("string concatenation compiled to invokedynamic; compile the kernel with javac -XDstringConcat=inline");
        }
        boolean lambda = LambdaCompiler.isLambda(indy);
        if (!lambda && !ObjectMethodsCompiler.isObjectMethods(indy)) {
            throw error("unsupported invokedynamic bootstrap " + indy.bootstrapMethod().owner().displayName());
        }
        ClassPool.ResolvedMethod factory;
        try {
            factory = lambda
                    ? program.lambdas().proxyFor(indy, method.ownerName())
                    : program.objectMethods().methodFor(indy, method.ownerName());
        } catch (CompileException e) {
            throw error(e.getMessage());
        }
        MethodTypeDesc type = indy.typeSymbol();
        List<ClassDesc> params = type.parameterList();
        Value[] args = new Value[params.size()];
        for (int i = params.size() - 1; i >= 0; i--) {
            args[i] = popVal(stack, Type.from(TypeKind.from(params.get(i))));
        }
        Type ret = Type.from(TypeKind.from(type.returnType()));
        Insn call = fn.emit(block, Op.CALL_DYNAMIC, ret, currentLine, args);
        call.owner = factory.ownerName();
        call.name = factory.name();
        call.descriptor = factory.descriptor();
        call.methodType = type;
        call.extra = factory;
        call.handlerRefLocals = hrefs;
        if (ret != Type.VOID) {
            pushVal(stack, call.result);
        }
    }

    private static void pushVal(List<Value> stack, Value v) {
        if (v.type == Type.VOID) {
            return;
        }
        stack.add(v);
        if (v.type.jvmSlots == 2) {
            stack.add(SECOND_HALF);
        }
    }

    private static Value popVal(List<Value> stack, Type expected) {
        if (expected.jvmSlots == 2) {
            Value hi = stack.removeLast();
            if (hi != SECOND_HALF) {
                throw new IllegalStateException("expected category-2 second half, got " + hi);
            }
        }
        Value v = stack.removeLast();
        if (v == SECOND_HALF) {
            throw new IllegalStateException("unexpected category-2 second half");
        }
        return v;
    }

    private static void shuffleValues(List<Value> s, Opcode op) {
        int n = s.size();
        Value v1 = n > 0 ? s.get(n - 1) : null;
        Value v2 = n > 1 ? s.get(n - 2) : null;
        Value v3 = n > 2 ? s.get(n - 3) : null;
        Value v4 = n > 3 ? s.get(n - 4) : null;
        switch (op) {
            case POP -> s.removeLast();
            case POP2 -> {
                s.removeLast();
                s.removeLast();
            }
            case DUP -> s.add(v1);
            case DUP2 -> {
                s.add(v2);
                s.add(v1);
            }
            case SWAP -> {
                s.set(n - 1, v2);
                s.set(n - 2, v1);
            }
            case DUP_X1 -> replaceTop(s, 2, v1, v2, v1);
            case DUP_X2 -> replaceTop(s, 3, v1, v3, v2, v1);
            case DUP2_X1 -> replaceTop(s, 3, v2, v1, v3, v2, v1);
            case DUP2_X2 -> replaceTop(s, 4, v2, v1, v4, v3, v2, v1);
            default -> throw new IllegalStateException(op.name());
        }
    }

    private static int[] handlerRefLocals(FrameTypes.State state, Set<Integer> handlerLiveLocals) {
        if (handlerLiveLocals.isEmpty() || state == null) {
            return null;
        }
        int count = 0;
        for (int s : handlerLiveLocals) {
            if (s < state.locals().length && state.locals()[s] == FrameTypes.REF) {
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        int[] refs = new int[count];
        int i = 0;
        for (int s : handlerLiveLocals) {
            if (s < state.locals().length && state.locals()[s] == FrameTypes.REF) {
                refs[i++] = s;
            }
        }
        return refs;
    }

    private List<Label> tableTargets(TableSwitchInstruction t, int bci) {
        int entries = ((bci + 4) & ~3) + 12;
        ByteBuffer bytes = ByteBuffer.wrap(code.codeArray());
        List<Label> targets = new ArrayList<>();
        for (int i = 0; i <= t.highValue() - t.lowValue(); i++) {
            targets.add(Objects.requireNonNull(labelsByBci.get(bci + bytes.getInt(entries + 4 * i))));
        }
        return targets;
    }

    private static void markLeader(BitSet leaders, Integer idx) {
        if (idx != null && idx >= 0) {
            leaders.set(idx);
        }
    }

    private static void addNormalEdge(RawBlock from, RawBlock to) {
        if (to == null) {
            return;
        }
        if (!from.normalSuccs.contains(to)) {
            from.normalSuccs.add(to);
            to.normalPreds.add(from);
        }
    }

    private static String descriptorOf(String classEntryName) {
        return classEntryName.startsWith("[") ? classEntryName : "L" + classEntryName + ";";
    }

    static int argSlots(MethodTypeDesc type) {
        int slots = 0;
        for (ClassDesc p : type.parameterList()) {
            slots += TypeKind.from(p).slotSize();
        }
        return slots;
    }

    private CompileException error(String message) {
        String where = method.ownerName() + "." + method.name() + method.descriptor();
        if (currentLine >= 0) {
            where += " (line " + currentLine + ")";
        }
        return new CompileException(where + ": " + message);
    }

    /**
     * Splits critical edges (conditional/switch edges targeting a block with phis) by appending a
     * synthetic trampoline block at the end of {@code fn.blocks}, outside all bytecode try ranges.
     */
    static void splitCriticalEdges(Function fn) {
        int originalCount = fn.blocks.size();
        for (int bi = 0; bi < originalCount; bi++) {
            Block b = fn.blocks.get(bi);
            Insn term = b.terminator();
            if (term == null) {
                continue;
            }
            if (b.succs.size() <= 1 && term.op != Op.TABLE_SWITCH && term.op != Op.LOOKUP_SWITCH) {
                continue;
            }
            Map<Block, Block> trampolines = new LinkedHashMap<>();
            for (Block succ : new ArrayList<>(b.succs)) {
                if (succ.phis.isEmpty()) {
                    continue;
                }
                Block tramp = new Block(fn.blocks.size(), true);
                fn.blocks.add(tramp);
                Insn jmp = fn.emit(tramp, Op.GOTO, Type.VOID, term.line);
                jmp.target = succ;
                jmp.backEdge = succ.id <= b.id;
                jmp.handlerRefLocals = term.handlerRefLocals;
                tramp.preds.add(b);
                tramp.succs.add(succ);

                int idx = b.succs.indexOf(succ);
                b.succs.set(idx, tramp);
                int pidx = succ.preds.indexOf(b);
                if (pidx >= 0) {
                    succ.preds.set(pidx, tramp);
                }
                for (Phi phi : succ.phis) {
                    Value v = phi.inputs.remove(b);
                    if (v != null) {
                        phi.inputs.put(tramp, v);
                    }
                }
                trampolines.put(succ, tramp);
            }
            if (!trampolines.isEmpty()) {
                if (term.target != null && trampolines.containsKey(term.target)) {
                    term.target = trampolines.get(term.target);
                }
                if (term.fallthrough != null && trampolines.containsKey(term.fallthrough)) {
                    term.fallthrough = trampolines.get(term.fallthrough);
                }
                if (term.switchTargets != null) {
                    for (int i = 0; i < term.switchTargets.length; i++) {
                        if (trampolines.containsKey(term.switchTargets[i])) {
                            term.switchTargets[i] = trampolines.get(term.switchTargets[i]);
                        }
                    }
                }
                // Recompute term.backEdge from remaining direct (non-trampoline) targets.
                boolean stillBack = (!term.target.synthetic && term.target.id <= b.id)
                        || (term.fallthrough != null && !term.fallthrough.synthetic && term.fallthrough.id <= b.id);
                if (term.switchTargets != null) {
                    for (Block st : term.switchTargets) {
                        if (!st.synthetic && st.id <= b.id) {
                            stillBack = true;
                        }
                    }
                }
                term.backEdge = stillBack;
            }
        }
    }
}
