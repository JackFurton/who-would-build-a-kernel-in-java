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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Sound SSA optimization passes: trivial phi elimination, constant folding, algebraic identities,
 * {@code lcmp + if*} and {@code and + ifeq/ifne} branch fusion, dominator-tree GVN (CSE),
 * natural-loop LICM, null/divisor fact propagation, range-based array bounds-check elimination,
 * and dead code elimination.
 */
final class SsaOptimize {

    private SsaOptimize() {
    }

    static void run(Function fn) {
        if (fn.blocks.isEmpty()) {
            return;
        }
        cleanup(fn);
        DomTree dom = DomTree.build(fn);
        if (gvn(fn, dom)) {
            cleanup(fn);
        }
        markDivisorFacts(fn, dom);
        List<Set<Value>> nonNullAfter = markNullFacts(fn, dom);
        if (licm(fn, dom, nonNullAfter)) {
            cleanup(fn);
            if (gvn(fn, dom)) {
                cleanup(fn);
            }
            markDivisorFacts(fn, dom);
            markNullFacts(fn, dom);
        }
        markBoundsFacts(fn, dom);
    }

    private static void cleanup(Function fn) {
        boolean changed = true;
        while (changed) {
            changed = false;
            changed |= eliminateTrivialPhis(fn);
            changed |= foldConstantsAndFuse(fn);
            changed |= eliminateDeadCode(fn);
        }
    }

    // ── Dominator tree (Cooper-Harvey-Kennedy with virtual super-root) ────────

    /**
     * Dominator forest over {@code fn.blocks}, rooted at a virtual super-root {@code root = n}
     * whose children are the entry block and every exception handler block. Giving every handler
     * block a virtual edge from {@code root} guarantees no facts from normal blocks are falsely
     * assumed to dominate an asynchronous exception entry.
     */
    private static final class DomTree {
        final int n;
        final int root;
        final int[] idom;
        final List<List<Block>> children;

        private DomTree(int n, int[] idom, List<List<Block>> children) {
            this.n = n;
            this.root = n;
            this.idom = idom;
            this.children = children;
        }

        static DomTree build(Function fn) {
            int n = fn.blocks.size();
            int root = n;
            int total = n + 1;

            // Iterative DFS postorder from virtual root -> entry (0) and all handler blocks.
            boolean[] visited = new boolean[total];
            List<Integer> postorder = new ArrayList<>(total);
            Deque<Integer> nodeStack = new ArrayDeque<>();
            Deque<Integer> idxStack = new ArrayDeque<>();
            List<Integer> rootSuccs = new ArrayList<>();
            rootSuccs.add(0);
            for (Block b : fn.blocks) {
                if (b.isHandler && b.id != 0) {
                    rootSuccs.add(b.id);
                }
            }
            visited[root] = true;
            nodeStack.push(root);
            idxStack.push(0);
            while (!nodeStack.isEmpty()) {
                int u = nodeStack.peek();
                int idx = idxStack.pop();
                if (u == root) {
                    if (idx < rootSuccs.size()) {
                        idxStack.push(idx + 1);
                        int v = rootSuccs.get(idx);
                        if (!visited[v]) {
                            visited[v] = true;
                            nodeStack.push(v);
                            idxStack.push(0);
                        }
                    } else {
                        nodeStack.pop();
                        postorder.add(u);
                    }
                } else {
                    List<Block> succs = fn.blocks.get(u).succs;
                    if (idx < succs.size()) {
                        idxStack.push(idx + 1);
                        int v = succs.get(idx).id;
                        if (!visited[v]) {
                            visited[v] = true;
                            nodeStack.push(v);
                            idxStack.push(0);
                        }
                    } else {
                        nodeStack.pop();
                        postorder.add(u);
                    }
                }
            }

            int rpoCount = postorder.size();
            int[] rpo = new int[rpoCount];
            int[] rpoIdx = new int[total];
            Arrays.fill(rpoIdx, -1);
            for (int i = 0; i < rpoCount; i++) {
                int node = postorder.get(rpoCount - 1 - i);
                rpo[i] = node;
                rpoIdx[node] = i;
            }

            int[] idom = new int[total];
            Arrays.fill(idom, -1);
            idom[root] = root;
            boolean changed = true;
            while (changed) {
                changed = false;
                for (int i = 1; i < rpoCount; i++) {
                    int bId = rpo[i];
                    Block b = fn.blocks.get(bId);
                    int newIdom = -1;
                    if (bId == 0 || b.isHandler) {
                        newIdom = root;
                    }
                    for (Block p : b.preds) {
                        if (idom[p.id] != -1) {
                            newIdom = (newIdom == -1) ? p.id : intersect(idom, rpoIdx, p.id, newIdom);
                        }
                    }
                    if (newIdom != -1 && idom[bId] != newIdom) {
                        idom[bId] = newIdom;
                        changed = true;
                    }
                }
            }

            List<List<Block>> children = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                children.add(new ArrayList<>());
            }
            for (int i = 1; i < rpoCount; i++) {
                int bId = rpo[i];
                if (idom[bId] != -1) {
                    children.get(idom[bId]).add(fn.blocks.get(bId));
                }
            }
            return new DomTree(n, idom, children);
        }

        private static int intersect(int[] idom, int[] rpoIdx, int a, int b) {
            while (a != b) {
                while (rpoIdx[a] > rpoIdx[b]) {
                    a = idom[a];
                }
                while (rpoIdx[b] > rpoIdx[a]) {
                    b = idom[b];
                }
            }
            return a;
        }

        boolean dominates(int a, int b) {
            if (b < 0 || idom[b] == -1) {
                return false;
            }
            int cur = b;
            while (cur != a) {
                if (cur == root || cur < 0) {
                    return false;
                }
                cur = idom[cur];
            }
            return true;
        }
    }

    // ── Dominator-tree GVN (CSE) ──────────────────────────────────────────────

    private record ExprKey(Op op, Type type, Object extra, Object a0, Object a1) {}

    private static Set<String> collectWrittenFields(Function fn) {
        Set<String> writtenFields = new HashSet<>();
        for (Block b : fn.blocks) {
            for (Insn ins : b.insns) {
                if (ins.op == Op.PUTFIELD && ins.extra instanceof ClassPool.ResolvedField f) {
                    writtenFields.add(f.ownerName() + "." + f.name());
                }
            }
        }
        return writtenFields;
    }

    private static boolean isImmutableGetField(Insn ins, boolean isInit, Set<String> writtenFields) {
        if (isInit || ins.op != Op.GETFIELD || !(ins.extra instanceof ClassPool.ResolvedField f)) {
            return false;
        }
        if (!f.field().flags().has(AccessFlag.FINAL) || f.field().flags().has(AccessFlag.VOLATILE)) {
            return false;
        }
        return !writtenFields.contains(f.ownerName() + "." + f.name());
    }

    private static boolean gvn(Function fn, DomTree dom) {
        boolean isInit = "<init>".equals(fn.method.name());
        Set<String> writtenFields = collectWrittenFields(fn);
        Map<ExprKey, Value> table = new HashMap<>();
        Map<Value, Value> replacements = new HashMap<>();
        Set<Insn> redundant = new HashSet<>();
        for (Block rootChild : dom.children.get(dom.root)) {
            gvnBlock(fn, dom, rootChild, isInit, writtenFields, table, replacements, redundant);
        }
        if (replacements.isEmpty()) {
            return false;
        }
        applyReplacements(fn, replacements);
        for (Block b : fn.blocks) {
            b.insns.removeIf(redundant::contains);
        }
        return true;
    }

    private static void gvnBlock(Function fn, DomTree dom, Block b, boolean isInit,
            Set<String> writtenFields, Map<ExprKey, Value> table,
            Map<Value, Value> replacements, Set<Insn> redundant) {
        List<ExprKey> added = new ArrayList<>();
        for (Insn ins : b.insns) {
            if (ins.result == null || ins.result.isRematerializable()) {
                continue;
            }
            // Fold ARRAY_LENGTH(NEW_ARRAY(len)) directly to len.
            if (ins.op == Op.ARRAY_LENGTH) {
                Value arr = resolve(ins.args[0], replacements);
                if (arr.def != null && arr.def.op == Op.NEW_ARRAY) {
                    Value len = resolve(arr.def.args[0], replacements);
                    replacements.put(ins.result, len);
                    redundant.add(ins);
                    continue;
                }
            }
            ExprKey key = gvnKey(ins, isInit, writtenFields, replacements);
            if (key == null) {
                continue;
            }
            Value existing = table.get(key);
            if (existing != null) {
                replacements.put(ins.result, existing);
                redundant.add(ins);
            } else {
                table.put(key, ins.result);
                added.add(key);
            }
        }
        for (Block child : dom.children.get(b.id)) {
            gvnBlock(fn, dom, child, isInit, writtenFields, table, replacements, redundant);
        }
        for (int i = added.size() - 1; i >= 0; i--) {
            table.remove(added.get(i));
        }
    }

    private static ExprKey gvnKey(Insn ins, boolean isInit, Set<String> writtenFields,
            Map<Value, Value> replacements) {
        return switch (ins.op) {
            case IADD, IMUL, IAND, IOR, IXOR, LADD, LMUL, LAND, LOR, LXOR,
                    FADD, FMUL, DADD, DMUL -> {
                Object k0 = argKey(resolve(ins.args[0], replacements));
                Object k1 = argKey(resolve(ins.args[1], replacements));
                if (compareArgKey(k0, k1) > 0) {
                    Object tmp = k0;
                    k0 = k1;
                    k1 = tmp;
                }
                yield new ExprKey(ins.op, ins.result.type, null, k0, k1);
            }
            case ISUB, ISHL, ISHR, IUSHR, LSUB, LSHL, LSHR, LUSHR, LCMP,
                    FSUB, FDIV, FREM, FCMPL, FCMPG, DSUB, DDIV, DREM, DCMPL, DCMPG,
                    IDIV, IREM, LDIV, LREM ->
                    new ExprKey(ins.op, ins.result.type, null,
                            argKey(resolve(ins.args[0], replacements)),
                            argKey(resolve(ins.args[1], replacements)));
            case INEG, LNEG, FNEG, DNEG,
                    I2L, L2I, I2B, I2C, I2S,
                    I2F, I2D, L2F, L2D, F2D, D2F, F2I, F2L, D2I, D2L,
                    COPY, ARRAY_LENGTH ->
                    new ExprKey(ins.op, ins.result.type, null,
                            argKey(resolve(ins.args[0], replacements)), null);
            case MAGIC -> "sqrt".equals(ins.name)
                    ? new ExprKey(ins.op, ins.result.type, "sqrt",
                            argKey(resolve(ins.args[0], replacements)), null)
                    : null;
            case GETFIELD -> {
                if (!isImmutableGetField(ins, isInit, writtenFields)) {
                    yield null;
                }
                ClassPool.ResolvedField f = (ClassPool.ResolvedField) ins.extra;
                String fieldKey = f.ownerName() + "." + f.name();
                yield new ExprKey(ins.op, ins.result.type, fieldKey,
                        argKey(resolve(ins.args[0], replacements)), null);
            }
            default -> null;
        };
    }

    private record ConstKey(Op op, long bits) {}

    private static Object argKey(Value v) {
        if (v.def != null) {
            return switch (v.def.op) {
                case CONST_INT, CONST_FLOAT -> new ConstKey(v.def.op, (int) v.def.imm);
                case CONST_LONG, CONST_DOUBLE -> new ConstKey(v.def.op, v.def.imm);
                case CONST_NULL -> Op.CONST_NULL;
                default -> v.id;
            };
        }
        return v.id;
    }

    private static int compareArgKey(Object a, Object b) {
        if (Objects.equals(a, b)) {
            return 0;
        }
        if (a instanceof Integer ia && b instanceof Integer ib) {
            return Integer.compare(ia, ib);
        }
        if (a instanceof Integer) {
            return -1;
        }
        if (b instanceof Integer) {
            return 1;
        }
        return a.toString().compareTo(b.toString());
    }

    // ── Natural-loop LICM ─────────────────────────────────────────────────────

    private record NaturalLoop(Block header, Block preheader, boolean[] inLoop,
            List<Block> blocks, List<Block> latches) {}

    /**
     * Hoists loop-invariant instructions into each natural loop's unique fallthrough preheader.
     * Processes loops innermost-first so invariants cascade out of nested loops.
     */
    private static boolean licm(Function fn, DomTree dom, List<Set<Value>> nonNullAfter) {
        int nBlocks = fn.blocks.size();
        Map<Integer, List<Block>> headerLatches = new LinkedHashMap<>();
        for (Block latch : fn.blocks) {
            if (dom.idom[latch.id] == -1) {
                continue;
            }
            for (Block succ : latch.succs) {
                if (succ.id != 0 && !succ.isHandler && dom.dominates(succ.id, latch.id)) {
                    headerLatches.computeIfAbsent(succ.id, k -> new ArrayList<>()).add(latch);
                }
            }
        }
        if (headerLatches.isEmpty()) {
            return false;
        }

        List<NaturalLoop> loops = new ArrayList<>();
        for (Map.Entry<Integer, List<Block>> e : headerLatches.entrySet()) {
            int headerId = e.getKey();
            Block header = fn.blocks.get(headerId);
            List<Block> latches = e.getValue();

            boolean[] inLoop = new boolean[nBlocks];
            List<Block> loopBlocks = new ArrayList<>();
            inLoop[headerId] = true;
            loopBlocks.add(header);
            Deque<Block> work = new ArrayDeque<>();
            for (Block latch : latches) {
                if (!inLoop[latch.id]) {
                    inLoop[latch.id] = true;
                    loopBlocks.add(latch);
                    work.push(latch);
                }
            }
            while (!work.isEmpty()) {
                Block u = work.pop();
                for (Block p : u.preds) {
                    if (dom.idom[p.id] != -1 && !inLoop[p.id]) {
                        inLoop[p.id] = true;
                        loopBlocks.add(p);
                        work.push(p);
                    }
                }
            }

            // Require a single-entry natural loop.
            boolean reducible = true;
            for (Block b : loopBlocks) {
                if (!dom.dominates(headerId, b.id)) {
                    reducible = false;
                    break;
                }
            }
            if (!reducible) {
                continue;
            }

            // Require a unique unconditional fallthrough preheader dominating header.
            Block preheader = null;
            int outsidePreds = 0;
            for (Block p : header.preds) {
                if (dom.idom[p.id] != -1 && !inLoop[p.id]) {
                    preheader = p;
                    outsidePreds++;
                }
            }
            if (outsidePreds != 1 || !dom.dominates(preheader.id, headerId)) {
                continue;
            }
            Insn preTerm = preheader.terminator();
            if (preTerm == null || preTerm.op != Op.GOTO || preTerm.target != header || preheader.succs.size() != 1) {
                continue;
            }
            // Keep blocks in bytecode order so chains inside the loop hoist cleanly.
            loopBlocks.sort(Comparator.comparingInt(b -> b.id));
            loops.add(new NaturalLoop(header, preheader, inLoop, loopBlocks, latches));
        }
        if (loops.isEmpty()) {
            return false;
        }

        // Innermost loops first so hoisted values can continue up through enclosing loops.
        loops.sort(Comparator.comparingInt(l -> l.blocks().size()));

        int[] defBlock = new int[fn.nextValueId];
        Arrays.fill(defBlock, -1);
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                defBlock[phi.result.id] = b.id;
            }
            for (Insn ins : b.insns) {
                if (ins.result != null) {
                    defBlock[ins.result.id] = b.id;
                }
            }
        }

        boolean isInit = "<init>".equals(fn.method.name());
        Set<String> writtenFields = collectWrittenFields(fn);
        boolean anyMoved = false;

        for (NaturalLoop loop : loops) {
            Block header = loop.header();
            Block preheader = loop.preheader();
            boolean[] inLoop = loop.inLoop();
            Set<Value> preNonNull = new HashSet<>(nonNullAfter.get(preheader.id));

            List<Block> spineBlocks = new ArrayList<>();
            for (Block b : loop.blocks()) {
                if (b == header) {
                    continue;
                }
                boolean domAllLatches = true;
                for (Block latch : loop.latches()) {
                    if (!dom.dominates(b.id, latch.id)) {
                        domAllLatches = false;
                        break;
                    }
                }
                if (domAllLatches) {
                    spineBlocks.add(b);
                }
            }

            boolean hoisted = true;
            while (hoisted) {
                hoisted = false;

                // 1. Header: executes unconditionally on loop entry.
                boolean prefixSafe = fn.catches.isEmpty();
                Iterator<Insn> hit = header.insns.iterator();
                while (hit.hasNext()) {
                    Insn ins = hit.next();
                    if (ins.isTerminator()) {
                        break;
                    }
                    if (ins.result != null && ins.result.isRematerializable()) {
                        continue;
                    }
                    if (isHoistablePure(ins)) {
                        if (isLoopInvariant(ins, inLoop, defBlock, dom, preheader.id)) {
                            hit.remove();
                            insertBeforeTerminator(preheader, ins);
                            defBlock[ins.result.id] = preheader.id;
                            hoisted = true;
                            anyMoved = true;
                        }
                        continue;
                    }
                    if (ins.op == Op.NULL_CHECK) {
                        if (isLoopInvariant(ins, inLoop, defBlock, dom, preheader.id)) {
                            if (preNonNull.contains(ins.args[0])) {
                                hit.remove();
                                hoisted = true;
                                anyMoved = true;
                                continue;
                            }
                            if (prefixSafe) {
                                hit.remove();
                                insertBeforeTerminator(preheader, ins);
                                preNonNull.add(ins.args[0]);
                                hoisted = true;
                                anyMoved = true;
                                continue;
                            }
                        }
                        prefixSafe = false;
                        continue;
                    }
                    if (ins.op == Op.ARRAY_LENGTH || isImmutableGetField(ins, isInit, writtenFields)) {
                        if (isLoopInvariant(ins, inLoop, defBlock, dom, preheader.id)) {
                            boolean knownNonNull = preNonNull.contains(ins.args[0]);
                            if (knownNonNull || prefixSafe) {
                                ins.nonNull = knownNonNull;
                                hit.remove();
                                insertBeforeTerminator(preheader, ins);
                                defBlock[ins.result.id] = preheader.id;
                                preNonNull.add(ins.args[0]);
                                hoisted = true;
                                anyMoved = true;
                                continue;
                            }
                        }
                        if (!ins.nonNull) {
                            prefixSafe = false;
                        }
                        continue;
                    }
                    prefixSafe = false;
                }

                // 2. Non-header spine blocks (dominating all latches): only non-throwing invariants.
                for (Block b : spineBlocks) {
                    Iterator<Insn> bit = b.insns.iterator();
                    while (bit.hasNext()) {
                        Insn ins = bit.next();
                        if (ins.isTerminator()) {
                            break;
                        }
                        if (ins.result != null && ins.result.isRematerializable()) {
                            continue;
                        }
                        if (isHoistablePure(ins)) {
                            if (isLoopInvariant(ins, inLoop, defBlock, dom, preheader.id)) {
                                bit.remove();
                                insertBeforeTerminator(preheader, ins);
                                defBlock[ins.result.id] = preheader.id;
                                hoisted = true;
                                anyMoved = true;
                            }
                        } else if ((ins.op == Op.ARRAY_LENGTH || isImmutableGetField(ins, isInit, writtenFields))
                                && isLoopInvariant(ins, inLoop, defBlock, dom, preheader.id)
                                && preNonNull.contains(ins.args[0])) {
                            ins.nonNull = true;
                            bit.remove();
                            insertBeforeTerminator(preheader, ins);
                            defBlock[ins.result.id] = preheader.id;
                            hoisted = true;
                            anyMoved = true;
                        }
                    }
                }
            }

            nonNullAfter.set(preheader.id, preNonNull);
        }
        return anyMoved;
    }

    private static void insertBeforeTerminator(Block block, Insn ins) {
        int pos = block.insns.size();
        if (pos > 0 && block.insns.get(pos - 1).isTerminator()) {
            pos--;
        }
        block.insns.add(pos, ins);
    }

    private static boolean isLoopInvariant(Insn ins, boolean[] inLoop, int[] defBlock, DomTree dom, int preheaderId) {
        for (Value a : ins.args) {
            if (a.isRematerializable()) {
                continue;
            }
            int db = defBlock[a.id];
            if (db == -1) {
                continue;
            }
            if (inLoop[db] || !dom.dominates(db, preheaderId)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Unconditionally pure, non-throwing instructions safe to hoist without relying on loop-internal
     * divisor facts.
     */
    private static boolean isHoistablePure(Insn ins) {
        if (ins.result == null || ins.result.isRematerializable()) {
            return false;
        }
        return switch (ins.op) {
            case IADD, ISUB, IMUL, INEG, IAND, IOR, IXOR, ISHL, ISHR, IUSHR,
                    LADD, LSUB, LMUL, LNEG, LAND, LOR, LXOR, LSHL, LSHR, LUSHR, LCMP,
                    FADD, FSUB, FMUL, FDIV, FREM, FNEG, FCMPL, FCMPG,
                    DADD, DSUB, DMUL, DDIV, DREM, DNEG, DCMPL, DCMPG,
                    I2L, L2I, I2B, I2C, I2S,
                    I2F, I2D, L2F, L2D, F2D, D2F, F2I, F2L, D2I, D2L -> true;
            case IDIV, IREM -> ins.args[1].isConstInt() && ins.args[1].constInt() != 0;
            case LDIV, LREM -> ins.args[1].isConstLong() && ins.args[1].constLong() != 0L;
            case MAGIC -> "sqrt".equals(ins.name);
            default -> false;
        };
    }

    // ── Dominator-tree null-fact propagation ──────────────────────────────────

    /**
     * Propagates proven non-null SSA values ({@code this}, allocations, string/class constants,
     * caught exceptions, dominating {@code != null} checks, and dominating dereferences) down the
     * dominator tree to remove redundant {@code NULL_CHECK}s and mark dereferences {@code nonNull}.
     * Returns the set of values proven non-null at the end of each block.
     */
    private static List<Set<Value>> markNullFacts(Function fn, DomTree dom) {
        List<Set<Value>> nonNullAfter = new ArrayList<>(fn.blocks.size());
        for (int i = 0; i < fn.blocks.size(); i++) {
            nonNullAfter.add(Set.of());
        }
        Set<Value> nonNull = new HashSet<>();
        if (!fn.method.is(AccessFlag.STATIC) && !fn.params.isEmpty()) {
            nonNull.add(fn.params.get(0));
        }
        for (Block b : fn.blocks) {
            for (Insn ins : b.insns) {
                if (ins.result != null && ins.isNonNullProducer()) {
                    nonNull.add(ins.result);
                }
            }
        }
        for (Block rootChild : dom.children.get(dom.root)) {
            markNullBlock(dom, rootChild, dom.root, nonNull, nonNullAfter);
        }
        return nonNullAfter;
    }

    private static void markNullBlock(DomTree dom, Block b, int parentId,
            Set<Value> nonNull, List<Set<Value>> nonNullAfter) {
        List<Value> added = new ArrayList<>();
        if (parentId != dom.root && b.preds.size() == 1 && b.preds.get(0).id == parentId) {
            Insn term = b.preds.get(0).terminator();
            if (term != null && term.target != term.fallthrough) {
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
                    if (effective == Cond.NE && nonNull.add(tested)) {
                        added.add(tested);
                    }
                }
            }
        }

        Iterator<Insn> it = b.insns.iterator();
        while (it.hasNext()) {
            Insn ins = it.next();
            switch (ins.op) {
                case NULL_CHECK -> {
                    Value ref = ins.args[0];
                    if (nonNull.contains(ref)) {
                        it.remove();
                    } else if (nonNull.add(ref)) {
                        added.add(ref);
                    }
                }
                case GETFIELD, PUTFIELD, ARRAY_LENGTH, ARRAY_LOAD, ARRAY_STORE,
                        CALL_VIRTUAL, CALL_INTERFACE, CALL_SPECIAL,
                        MONITOR_ENTER, MONITOR_EXIT, THROW -> {
                    Value ref = ins.args[0];
                    if (nonNull.contains(ref)) {
                        ins.nonNull = true;
                    } else {
                        ins.nonNull = false;
                        if (nonNull.add(ref)) {
                            added.add(ref);
                        }
                    }
                }
                default -> { }
            }
        }

        nonNullAfter.set(b.id, Set.copyOf(nonNull));
        for (Block child : dom.children.get(b.id)) {
            markNullBlock(dom, child, b.id, nonNull, nonNullAfter);
        }
        for (Value v : added) {
            nonNull.remove(v);
        }
    }

    private static boolean isNullConst(Value v) {
        return v.def != null && v.def.op == Op.CONST_NULL;
    }

    // ── Dominator-tree divisor-fact propagation ───────────────────────────────

    /**
     * Marks {@code IDIV/IREM/LDIV/LREM} instructions whose divisor is statically known to be
     * non-zero or != -1 (from constants, dominating comparisons, or an earlier divide by the same
     * SSA value in a dominating block).
     */
    private static void markDivisorFacts(Function fn, DomTree dom) {
        Set<Value> nonZero = new HashSet<>();
        Set<Value> nonNegOne = new HashSet<>();
        for (Block rootChild : dom.children.get(dom.root)) {
            markDivisorBlock(dom, rootChild, dom.root, nonZero, nonNegOne);
        }
    }

    private static void markDivisorBlock(DomTree dom, Block b, int parentId,
            Set<Value> nonZero, Set<Value> nonNegOne) {
        List<Value> addedNz = new ArrayList<>();
        List<Value> addedNno = new ArrayList<>();
        if (parentId != dom.root && b.preds.size() == 1 && b.preds.get(0).id == parentId) {
            Insn term = b.preds.get(0).terminator();
            if (term != null && term.target != term.fallthrough) {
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
                        if (nonZero.add(tested)) {
                            addedNz.add(tested);
                        }
                        if (nonNegOne.add(tested)) {
                            addedNno.add(tested);
                        }
                    } else if (effective == Cond.GE) {
                        if (nonNegOne.add(tested)) {
                            addedNno.add(tested);
                        }
                    } else if (effective == Cond.NE) {
                        if (nonZero.add(tested)) {
                            addedNz.add(tested);
                        }
                    }
                }
            }
        }

        for (Insn ins : b.insns) {
            if (ins.op == Op.IDIV || ins.op == Op.IREM) {
                Value den = ins.args[1];
                if (den.isConstInt()) {
                    ins.nonZeroDivisor = den.constInt() != 0;
                    ins.nonNegOneDivisor = den.constInt() != -1;
                } else {
                    ins.nonZeroDivisor = nonZero.contains(den);
                    ins.nonNegOneDivisor = nonNegOne.contains(den);
                }
                if (nonZero.add(den)) {
                    addedNz.add(den);
                }
            } else if (ins.op == Op.LDIV || ins.op == Op.LREM) {
                Value den = ins.args[1];
                if (den.isConstLong()) {
                    ins.nonZeroDivisor = den.constLong() != 0L;
                    ins.nonNegOneDivisor = den.constLong() != -1L;
                } else {
                    ins.nonZeroDivisor = nonZero.contains(den);
                    ins.nonNegOneDivisor = nonNegOne.contains(den);
                }
                if (nonZero.add(den)) {
                    addedNz.add(den);
                }
            }
        }

        for (Block child : dom.children.get(b.id)) {
            markDivisorBlock(dom, child, b.id, nonZero, nonNegOne);
        }
        for (Value v : addedNz) {
            nonZero.remove(v);
        }
        for (Value v : addedNno) {
            nonNegOne.remove(v);
        }
    }

    // ── Dominator-tree range analysis & array bounds-check elimination ────────

    private record ArrayAccess(Value arr, Value idx) {}

    private static final class BoundsScope {
        final Set<Value> nonNeg = new HashSet<>();
        final Map<Value, Set<Value>> lt = new HashMap<>();
        final Map<Value, Set<Value>> le = new HashMap<>();
        final Map<Value, Integer> minConst = new HashMap<>();
        final Map<Value, List<Value>> arrayLens = new HashMap<>();
        final Set<ArrayAccess> checkedAccesses = new HashSet<>();
        final Map<Value, Integer> maxCheckedConst = new HashMap<>();

        boolean isNonNeg(Value v) {
            if (v.isConstInt()) {
                return v.constInt() >= 0;
            }
            if (nonNeg.contains(v)) {
                return true;
            }
            Integer min = minConst.get(v);
            return min != null && min >= 0;
        }

        int minOf(Value v) {
            if (v.isConstInt()) {
                return v.constInt();
            }
            Integer min = minConst.get(v);
            if (min != null) {
                return min;
            }
            return nonNeg.contains(v) ? 0 : Integer.MIN_VALUE;
        }

        boolean isProvenLt(Value a, Value target) {
            if (a == target) {
                return false;
            }
            if (a.isConstInt() && target.isConstInt()) {
                return a.constInt() < target.constInt();
            }
            if (a.isConstInt() && a.constInt() < minOf(target)) {
                return true;
            }
            // Short BFS over lt / le edges: need at least one strict lt step.
            Set<Value> visitedStrict = new HashSet<>();
            Set<Value> visitedWeak = new HashSet<>();
            Deque<Value> qNode = new ArrayDeque<>();
            Deque<Boolean> qStrict = new ArrayDeque<>();
            Deque<Integer> qDepth = new ArrayDeque<>();
            qNode.add(a);
            qStrict.add(false);
            qDepth.add(0);
            visitedWeak.add(a);
            while (!qNode.isEmpty()) {
                Value cur = qNode.removeFirst();
                boolean strict = qStrict.removeFirst();
                int depth = qDepth.removeFirst();
                if (depth >= 4) {
                    continue;
                }
                Set<Value> strictNext = lt.get(cur);
                if (strictNext != null) {
                    for (Value nxt : strictNext) {
                        if (nxt == target
                                || (nxt.isConstInt() && target.isConstInt() && nxt.constInt() <= target.constInt())) {
                            return true;
                        }
                        if (visitedStrict.add(nxt)) {
                            qNode.addLast(nxt);
                            qStrict.addLast(true);
                            qDepth.addLast(depth + 1);
                        }
                    }
                }
                Set<Value> weakNext = le.get(cur);
                if (weakNext != null) {
                    for (Value nxt : weakNext) {
                        if ((nxt == target && strict)
                                || (nxt.isConstInt() && target.isConstInt()
                                        && (strict ? nxt.constInt() <= target.constInt()
                                                   : nxt.constInt() < target.constInt()))) {
                            return true;
                        }
                        Set<Value> seen = strict ? visitedStrict : visitedWeak;
                        if (seen.add(nxt)) {
                            qNode.addLast(nxt);
                            qStrict.addLast(strict);
                            qDepth.addLast(depth + 1);
                        }
                    }
                }
            }
            return false;
        }

        boolean isProvenInBounds(Value arr, Value idx) {
            if (checkedAccesses.contains(new ArrayAccess(arr, idx))) {
                return true;
            }
            if (idx.isConstInt()) {
                int c = idx.constInt();
                if (c < 0) {
                    return false;
                }
                Integer maxChecked = maxCheckedConst.get(arr);
                if (maxChecked != null && c <= maxChecked) {
                    return true;
                }
            }
            if (!isNonNeg(idx)) {
                return false;
            }
            List<Value> lens = arrayLens.get(arr);
            if (lens != null) {
                for (Value len : lens) {
                    if (isProvenLt(idx, len)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static void markBoundsFacts(Function fn, DomTree dom) {
        BoundsScope scope = new BoundsScope();
        for (Block rootChild : dom.children.get(dom.root)) {
            markBoundsBlock(fn, dom, rootChild, dom.root, scope);
        }
    }

    private static void markBoundsBlock(Function fn, DomTree dom, Block b, int parentId, BoundsScope scope) {
        List<Runnable> undo = new ArrayList<>();

        // 1. Incoming dominating branch condition on edge parentId -> b.
        if (parentId != dom.root && b.preds.size() == 1 && b.preds.get(0).id == parentId) {
            Insn term = b.preds.get(0).terminator();
            if (term != null && term.target != term.fallthrough) {
                applyIntBranchFact(term, b, scope, undo);
            }
        }

        // 2. Loop induction-variable phi facts (ascending non-negative and descending upper-bounded).
        for (Phi phi : b.phis) {
            if (phi.result.type != Type.INT) {
                continue;
            }
            analyzeIntPhi(fn, dom, b, phi, scope, undo);
        }

        // 3. Instructions in block b.
        for (Insn ins : b.insns) {
            switch (ins.op) {
                case NEW_ARRAY -> {
                    Value len = ins.args[0];
                    addNonNeg(scope, len, undo);
                    addArrayLen(scope, ins.result, len, undo);
                }
                case ARRAY_LENGTH -> {
                    addNonNeg(scope, ins.result, undo);
                    addArrayLen(scope, ins.args[0], ins.result, undo);
                }
                case I2C -> addNonNeg(scope, ins.result, undo);
                case IAND -> {
                    Value a0 = ins.args[0];
                    Value a1 = ins.args[1];
                    if (scope.isNonNeg(a0)) {
                        addNonNeg(scope, ins.result, undo);
                        addLe(scope, ins.result, a0, undo);
                    }
                    if (scope.isNonNeg(a1)) {
                        addNonNeg(scope, ins.result, undo);
                        addLe(scope, ins.result, a1, undo);
                    }
                }
                case IUSHR -> {
                    Value a0 = ins.args[0];
                    Value a1 = ins.args[1];
                    if (a1.isConstInt() && (a1.constInt() & 31) > 0) {
                        addNonNeg(scope, ins.result, undo);
                    }
                    if (scope.isNonNeg(a0)) {
                        addNonNeg(scope, ins.result, undo);
                        addLe(scope, ins.result, a0, undo);
                    }
                }
                case ISHR -> {
                    Value a0 = ins.args[0];
                    if (scope.isNonNeg(a0)) {
                        addNonNeg(scope, ins.result, undo);
                        addLe(scope, ins.result, a0, undo);
                    }
                }
                case IREM -> {
                    Value a0 = ins.args[0];
                    Value a1 = ins.args[1];
                    // If IREM completes without throwing, a1 != 0; with a0 >= 0 and a1 >= 0, 0 <= a0 % a1 < a1.
                    if (scope.isNonNeg(a0) && scope.isNonNeg(a1)) {
                        addNonNeg(scope, ins.result, undo);
                        addLt(scope, ins.result, a1, undo);
                    }
                }
                case ISUB -> {
                    Value a0 = ins.args[0];
                    Value a1 = ins.args[1];
                    if (a1.isConstInt() && a1.constInt() > 0 && scope.isNonNeg(a0)) {
                        int k = a1.constInt();
                        // a0 >= 0 and k > 0 => a0 - k cannot underflow MIN_VALUE and is strictly < a0.
                        addLt(scope, ins.result, a0, undo);
                        int minA0 = scope.minOf(a0);
                        if (minA0 >= k) {
                            addMinConst(scope, ins.result, minA0 - k, undo);
                        }
                    }
                }
                case IADD -> {
                    Value a0 = ins.args[0];
                    Value a1 = ins.args[1];
                    int c = 0;
                    Value base = null;
                    if (a1.isConstInt()) {
                        base = a0;
                        c = a1.constInt();
                    } else if (a0.isConstInt()) {
                        base = a1;
                        c = a0.constInt();
                    }
                    if (base != null && c < 0 && c != Integer.MIN_VALUE && scope.isNonNeg(base)) {
                        int k = -c;
                        addLt(scope, ins.result, base, undo);
                        int minBase = scope.minOf(base);
                        if (minBase >= k) {
                            addMinConst(scope, ins.result, minBase - k, undo);
                        }
                    } else if (base != null && c == 1 && scope.isNonNeg(base)) {
                        // If base < u (so base <= MAX_VALUE - 1), base + 1 cannot overflow.
                        Set<Value> uppers = scope.lt.get(base);
                        if (uppers != null && !uppers.isEmpty()) {
                            addNonNeg(scope, ins.result, undo);
                            for (Value u : new ArrayList<>(uppers)) {
                                addLe(scope, ins.result, u, undo);
                                // If u = w - 1 with w >= 0, then base < w - 1 => base + 1 < w.
                                Value w = minusOneBase(u);
                                if (w != null && scope.isNonNeg(w)) {
                                    addLt(scope, ins.result, w, undo);
                                }
                            }
                        }
                    }
                }
                case ARRAY_LOAD, ARRAY_STORE -> {
                    Value arr = ins.args[0];
                    Value idx = ins.args[1];
                    if (scope.isProvenInBounds(arr, idx)) {
                        ins.inBounds = true;
                    } else {
                        ins.inBounds = false;
                        ArrayAccess acc = new ArrayAccess(arr, idx);
                        if (scope.checkedAccesses.add(acc)) {
                            undo.add(() -> scope.checkedAccesses.remove(acc));
                        }
                        addNonNeg(scope, idx, undo);
                        List<Value> lens = scope.arrayLens.get(arr);
                        if (lens != null) {
                            for (Value len : lens) {
                                addLt(scope, idx, len, undo);
                            }
                        }
                        if (idx.isConstInt() && idx.constInt() >= 0) {
                            int c = idx.constInt();
                            Integer prev = scope.maxCheckedConst.get(arr);
                            if (prev == null || c > prev) {
                                scope.maxCheckedConst.put(arr, c);
                                undo.add(() -> {
                                    if (prev == null) {
                                        scope.maxCheckedConst.remove(arr);
                                    } else {
                                        scope.maxCheckedConst.put(arr, prev);
                                    }
                                });
                            }
                            if (lens != null && c < Integer.MAX_VALUE) {
                                for (Value len : lens) {
                                    addMinConst(scope, len, c + 1, undo);
                                }
                            }
                        }
                    }
                }
                default -> { }
            }
        }

        for (Block child : dom.children.get(b.id)) {
            markBoundsBlock(fn, dom, child, b.id, scope);
        }
        for (int i = undo.size() - 1; i >= 0; i--) {
            undo.get(i).run();
        }
    }

    private static Value minusOneBase(Value v) {
        if (v.def == null) {
            return null;
        }
        if (v.def.op == Op.ISUB && v.def.args[1].isConstInt() && v.def.args[1].constInt() == 1) {
            return v.def.args[0];
        }
        if (v.def.op == Op.IADD) {
            if (v.def.args[1].isConstInt() && v.def.args[1].constInt() == -1) {
                return v.def.args[0];
            }
            if (v.def.args[0].isConstInt() && v.def.args[0].constInt() == -1) {
                return v.def.args[1];
            }
        }
        return null;
    }

    private static boolean isPlusOneOf(Value candidate, Value target) {
        if (candidate.def == null || candidate.def.op != Op.IADD) {
            return false;
        }
        Value a0 = candidate.def.args[0];
        Value a1 = candidate.def.args[1];
        return (a0 == target && a1.isConstInt() && a1.constInt() == 1)
                || (a1 == target && a0.isConstInt() && a0.constInt() == 1);
    }

    private static boolean isMinusOneOf(Value candidate, Value target) {
        return minusOneBase(candidate) == target;
    }

    private static void analyzeIntPhi(Function fn, DomTree dom, Block header, Phi phi,
            BoundsScope scope, List<Runnable> undo) {
        Value phiVal = phi.result;
        if (phi.inputs.isEmpty()) {
            return;
        }
        boolean hasBackEdge = false;
        boolean allEntryNonNeg = true;
        boolean allBackIncGuarded = true;
        boolean allBackDecGuarded = true;
        List<Value> entryVals = new ArrayList<>();

        for (Map.Entry<Block, Value> e : phi.inputs.entrySet()) {
            Block pred = e.getKey();
            Value inVal = e.getValue();
            if (inVal == phiVal) {
                continue;
            }
            if (dom.dominates(header.id, pred.id)) {
                hasBackEdge = true;
                if (!isPlusOneOf(inVal, phiVal) || !hasDominatingUpperBound(fn, dom, header, pred, phiVal, scope)) {
                    allBackIncGuarded = false;
                }
                if (!isMinusOneOf(inVal, phiVal) || !hasDominatingNonNegGuard(fn, dom, header, pred, phiVal)) {
                    allBackDecGuarded = false;
                }
            } else {
                entryVals.add(inVal);
                if (!scope.isNonNeg(inVal)) {
                    allEntryNonNeg = false;
                }
            }
        }
        if (entryVals.isEmpty()) {
            return;
        }
        // Ascending non-negative IV (or non-loop merge of non-negative values).
        if (allEntryNonNeg && (!hasBackEdge || allBackIncGuarded)) {
            addNonNeg(scope, phiVal, undo);
        }
        // Descending upper-bounded IV: every entry value is < bound and every back-edge decrements
        // by 1 while guarded by phi >= 0 (so no underflow past MIN_VALUE).
        if (hasBackEdge && allBackDecGuarded) {
            Set<Value> commonUppers = null;
            for (Value ev : entryVals) {
                Set<Value> uppers = scope.lt.get(ev);
                if (uppers == null || uppers.isEmpty()) {
                    commonUppers = null;
                    break;
                }
                if (commonUppers == null) {
                    commonUppers = new HashSet<>(uppers);
                } else {
                    commonUppers.retainAll(uppers);
                }
            }
            if (commonUppers != null) {
                for (Value bound : commonUppers) {
                    addLt(scope, phiVal, bound, undo);
                }
            }
        }
    }

    /**
     * Checks whether some dominating branch edge along the dominator chain from {@code header}
     * to {@code latch} proves {@code v < something} (or {@code v <= u} with {@code u < something}
     * or {@code u < MAX_VALUE}), guaranteeing {@code v + 1} cannot overflow signed 32-bit int.
     */
    private static boolean hasDominatingUpperBound(Function fn, DomTree dom, Block header,
            Block latch, Value v, BoundsScope scope) {
        int cur = latch.id;
        while (cur != header.id && cur >= 0 && cur != dom.root) {
            int pId = dom.idom[cur];
            Block cb = fn.blocks.get(cur);
            if (pId != dom.root && cb.preds.size() == 1 && cb.preds.get(0).id == pId) {
                Insn term = fn.blocks.get(pId).terminator();
                if (term != null && term.target != term.fallthrough) {
                    if (branchProvesLtMax(term, cb, v, scope)) {
                        return true;
                    }
                }
            }
            cur = pId;
        }
        return false;
    }

    /**
     * Checks whether some dominating branch edge along {@code header -> ... -> latch} proves
     * {@code v >= 0}, guaranteeing {@code v - 1} cannot underflow {@code Integer.MIN_VALUE}.
     */
    private static boolean hasDominatingNonNegGuard(Function fn, DomTree dom, Block header,
            Block latch, Value v) {
        int cur = latch.id;
        while (cur != header.id && cur >= 0 && cur != dom.root) {
            int pId = dom.idom[cur];
            Block cb = fn.blocks.get(cur);
            if (pId != dom.root && cb.preds.size() == 1 && cb.preds.get(0).id == pId) {
                Insn term = fn.blocks.get(pId).terminator();
                if (term != null && term.target != term.fallthrough) {
                    if (branchProvesNonNeg(term, cb, v)) {
                        return true;
                    }
                }
            }
            cur = pId;
        }
        return false;
    }

    private static boolean branchProvesLtMax(Insn term, Block child, Value v, BoundsScope scope) {
        if (term.cond == null) {
            return false;
        }
        Cond eff = (child == term.target) ? term.cond : invertCond(term.cond);
        if (term.op == Op.IF_ZERO && term.args[0] == v) {
            return eff == Cond.L || eff == Cond.LE;
        }
        if (term.op == Op.IF_CMP && term.args[0].type == Type.INT) {
            Value a = term.args[0];
            Value b = term.args[1];
            Cond c = eff;
            if (c == Cond.G || c == Cond.GE) {
                Value tmp = a;
                a = b;
                b = tmp;
                c = swapCond(c);
            }
            if (a != v) {
                return false;
            }
            if (c == Cond.L) {
                return true;
            }
            if (c == Cond.LE) {
                if (b.isConstInt() && b.constInt() < Integer.MAX_VALUE) {
                    return true;
                }
                Set<Value> bUppers = scope.lt.get(b);
                return bUppers != null && !bUppers.isEmpty();
            }
        }
        return false;
    }

    private static boolean branchProvesNonNeg(Insn term, Block child, Value v) {
        if (term.cond == null) {
            return false;
        }
        Cond eff = (child == term.target) ? term.cond : invertCond(term.cond);
        if (term.op == Op.IF_ZERO && term.args[0] == v) {
            return eff == Cond.GE || eff == Cond.G;
        }
        if (term.op == Op.IF_CMP && term.args[0].type == Type.INT) {
            Value a = term.args[0];
            Value b = term.args[1];
            Cond c = eff;
            if (c == Cond.L || c == Cond.LE) {
                Value tmp = a;
                a = b;
                b = tmp;
                c = swapCond(c);
            }
            if (a != v) {
                return false;
            }
            if (c == Cond.GE && b.isConstInt() && b.constInt() >= 0) {
                return true;
            }
            if (c == Cond.G && b.isConstInt() && b.constInt() >= -1) {
                return true;
            }
        }
        return false;
    }

    private static void applyIntBranchFact(Insn term, Block child, BoundsScope scope, List<Runnable> undo) {
        if (term.cond == null) {
            return;
        }
        Cond eff = (child == term.target) ? term.cond : invertCond(term.cond);
        if (term.op == Op.IF_ZERO) {
            Value x = term.args[0];
            if (eff == Cond.GE) {
                addNonNeg(scope, x, undo);
            } else if (eff == Cond.G) {
                addMinConst(scope, x, 1, undo);
            }
            return;
        }
        if (term.op != Op.IF_CMP || term.args[0].type != Type.INT) {
            return;
        }
        Value a = term.args[0];
        Value b = term.args[1];
        if (eff == Cond.G || eff == Cond.GE) {
            Value tmp = a;
            a = b;
            b = tmp;
            eff = swapCond(eff);
        }
        if (eff == Cond.L) {
            addLt(scope, a, b, undo);
            if (a.isConstInt() && a.constInt() < Integer.MAX_VALUE) {
                addMinConst(scope, b, a.constInt() + 1, undo);
            } else if (scope.isNonNeg(a)) {
                addMinConst(scope, b, 1, undo);
            }
        } else if (eff == Cond.LE) {
            addLe(scope, a, b, undo);
            if (a.isConstInt()) {
                addMinConst(scope, b, a.constInt(), undo);
            } else if (scope.isNonNeg(a)) {
                addNonNeg(scope, b, undo);
            }
        }
    }

    private static void addNonNeg(BoundsScope scope, Value v, List<Runnable> undo) {
        if (!v.isConstInt() && scope.nonNeg.add(v)) {
            undo.add(() -> scope.nonNeg.remove(v));
        }
    }

    private static void addMinConst(BoundsScope scope, Value v, int min, List<Runnable> undo) {
        if (v.isConstInt()) {
            return;
        }
        if (min >= 0) {
            addNonNeg(scope, v, undo);
        }
        Integer prev = scope.minConst.get(v);
        if (prev == null || min > prev) {
            scope.minConst.put(v, min);
            undo.add(() -> {
                if (prev == null) {
                    scope.minConst.remove(v);
                } else {
                    scope.minConst.put(v, prev);
                }
            });
        }
    }

    private static void addLt(BoundsScope scope, Value a, Value b, List<Runnable> undo) {
        if (a == b) {
            return;
        }
        Set<Value> set = scope.lt.computeIfAbsent(a, k -> new HashSet<>());
        if (set.add(b)) {
            undo.add(() -> set.remove(b));
        }
    }

    private static void addLe(BoundsScope scope, Value a, Value b, List<Runnable> undo) {
        if (a == b) {
            return;
        }
        Set<Value> set = scope.le.computeIfAbsent(a, k -> new HashSet<>());
        if (set.add(b)) {
            undo.add(() -> set.remove(b));
        }
    }

    private static void addArrayLen(BoundsScope scope, Value arr, Value len, List<Runnable> undo) {
        List<Value> list = scope.arrayLens.computeIfAbsent(arr, k -> new ArrayList<>());
        if (!list.contains(len)) {
            list.add(len);
            undo.add(() -> list.remove(len));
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
        int[] uses = countUses(fn);
        Map<Value, Value> replacements = new HashMap<>();
        boolean changed = false;
        for (Block b : fn.blocks) {
            for (int i = 0; i < b.insns.size(); i++) {
                Insn ins = b.insns.get(i);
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
                // Fuse single-use (a & b) ==/!= 0 into IF_TEST so codegen emits a single test instruction.
                if (ins.op == Op.IF_ZERO && (ins.cond == Cond.E || ins.cond == Cond.NE)
                        && !replacements.containsKey(ins.args[0])
                        && ins.args[0].def != null && ins.args[0].def.op == Op.IAND
                        && uses[ins.args[0].id] == 1) {
                    Insn and = ins.args[0].def;
                    ins.op = Op.IF_TEST;
                    ins.args = new Value[] {and.args[0], and.args[1]};
                    changed = true;
                    continue;
                }
                if (ins.op == Op.IF_CMP && ins.args[0].type == Type.INT
                        && (ins.cond == Cond.E || ins.cond == Cond.NE)) {
                    Insn and = singleUseAndComparedToZero(ins.args[0], ins.args[1], Op.IAND, uses);
                    if (and != null && !replacements.containsKey(and.result)) {
                        ins.op = Op.IF_TEST;
                        ins.args = new Value[] {and.args[0], and.args[1]};
                        changed = true;
                        continue;
                    }
                }
                if (ins.op == Op.IF_LONG_CMP && (ins.cond == Cond.E || ins.cond == Cond.NE)) {
                    Insn and = singleUseAndComparedToZero(ins.args[0], ins.args[1], Op.LAND, uses);
                    if (and != null && !replacements.containsKey(and.result)) {
                        ins.op = Op.IF_TEST;
                        ins.args = new Value[] {and.args[0], and.args[1]};
                        changed = true;
                        continue;
                    }
                }
                // Algebraic identities & constant folding.
                Value simplified = simplify(ins);
                if (simplified != null && simplified != ins.result) {
                    replacements.put(ins.result, simplified);
                    continue;
                }
                if (foldInPlace(fn, b, i, ins)) {
                    changed = true;
                    if (b.insns.get(i) != ins) {
                        i++;
                    }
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
            case IADD, IXOR -> isConstInt(ins.args[1], 0) ? ins.args[0]
                    : isConstInt(ins.args[0], 0) ? ins.args[1] : null;
            case ISUB -> isConstInt(ins.args[1], 0) ? ins.args[0] : null;
            case IMUL -> isConstInt(ins.args[1], 1) ? ins.args[0]
                    : isConstInt(ins.args[0], 1) ? ins.args[1]
                    : isConstInt(ins.args[1], 0) ? ins.args[1]
                    : isConstInt(ins.args[0], 0) ? ins.args[0] : null;
            case IAND -> isConstInt(ins.args[1], -1) || ins.args[0] == ins.args[1] ? ins.args[0]
                    : isConstInt(ins.args[0], -1) ? ins.args[1]
                    : isConstInt(ins.args[1], 0) ? ins.args[1]
                    : isConstInt(ins.args[0], 0) ? ins.args[0] : null;
            case IOR -> isConstInt(ins.args[1], 0) || ins.args[0] == ins.args[1] ? ins.args[0]
                    : isConstInt(ins.args[0], 0) ? ins.args[1]
                    : isConstInt(ins.args[1], -1) ? ins.args[1]
                    : isConstInt(ins.args[0], -1) ? ins.args[0] : null;
            case ISHL, ISHR, IUSHR -> ins.args[1].isConstInt() && (ins.args[1].constInt() & 31) == 0 ? ins.args[0] : null;
            case LADD, LXOR -> isConstLong(ins.args[1], 0L) ? ins.args[0]
                    : isConstLong(ins.args[0], 0L) ? ins.args[1] : null;
            case LSUB -> isConstLong(ins.args[1], 0L) ? ins.args[0] : null;
            case LMUL -> isConstLong(ins.args[1], 1L) ? ins.args[0]
                    : isConstLong(ins.args[0], 1L) ? ins.args[1]
                    : isConstLong(ins.args[1], 0L) ? ins.args[1]
                    : isConstLong(ins.args[0], 0L) ? ins.args[0] : null;
            case LAND -> isConstLong(ins.args[1], -1L) || ins.args[0] == ins.args[1] ? ins.args[0]
                    : isConstLong(ins.args[0], -1L) ? ins.args[1]
                    : isConstLong(ins.args[1], 0L) ? ins.args[1]
                    : isConstLong(ins.args[0], 0L) ? ins.args[0] : null;
            case LOR -> isConstLong(ins.args[1], 0L) || ins.args[0] == ins.args[1] ? ins.args[0]
                    : isConstLong(ins.args[0], 0L) ? ins.args[1]
                    : isConstLong(ins.args[1], -1L) ? ins.args[1]
                    : isConstLong(ins.args[0], -1L) ? ins.args[0] : null;
            case LSHL, LSHR, LUSHR -> ins.args[1].isConstInt() && (ins.args[1].constInt() & 63) == 0 ? ins.args[0] : null;
            default -> null;
        };
    }

    private static boolean foldInPlace(Function fn, Block block, int index, Insn ins) {
        switch (ins.op) {
            case IADD, ISUB, IMUL, IAND, IOR, IXOR, ISHL, ISHR, IUSHR, IDIV, IREM -> {
                if (!ins.args[0].isConstInt() || !ins.args[1].isConstInt()) {
                    if ((ins.op == Op.ISUB || ins.op == Op.IXOR) && ins.args[0] == ins.args[1]) {
                        makeConstInt(ins, 0);
                        return true;
                    }
                    if (ins.op == Op.IMUL) {
                        return strengthReduceIntMul(fn, block, index, ins);
                    }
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
                    if ((ins.op == Op.LSUB || ins.op == Op.LXOR) && ins.args[0] == ins.args[1]) {
                        makeConstLong(ins, 0L);
                        return true;
                    }
                    if (ins.op == Op.LMUL) {
                        return strengthReduceLongMul(fn, block, index, ins);
                    }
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

    private static boolean strengthReduceIntMul(Function fn, Block block, int index, Insn ins) {
        Value a = ins.args[0];
        Value b = ins.args[1];
        if (isConstInt(b, -1)) {
            ins.op = Op.INEG;
            ins.args = new Value[] {a};
            return true;
        }
        if (isConstInt(a, -1)) {
            ins.op = Op.INEG;
            ins.args = new Value[] {b};
            return true;
        }
        if (b.isConstInt() && isPosPow2(b.constInt())) {
            rewriteMulToShift(fn, block, index, ins, a, Op.ISHL, Integer.numberOfTrailingZeros(b.constInt()));
            return true;
        }
        if (a.isConstInt() && isPosPow2(a.constInt())) {
            rewriteMulToShift(fn, block, index, ins, b, Op.ISHL, Integer.numberOfTrailingZeros(a.constInt()));
            return true;
        }
        return false;
    }

    private static boolean strengthReduceLongMul(Function fn, Block block, int index, Insn ins) {
        Value a = ins.args[0];
        Value b = ins.args[1];
        if (isConstLong(b, -1L)) {
            ins.op = Op.LNEG;
            ins.args = new Value[] {a};
            return true;
        }
        if (isConstLong(a, -1L)) {
            ins.op = Op.LNEG;
            ins.args = new Value[] {b};
            return true;
        }
        if (b.isConstLong() && isPosPow2(b.constLong())) {
            rewriteMulToShift(fn, block, index, ins, a, Op.LSHL, Long.numberOfTrailingZeros(b.constLong()));
            return true;
        }
        if (a.isConstLong() && isPosPow2(a.constLong())) {
            rewriteMulToShift(fn, block, index, ins, b, Op.LSHL, Long.numberOfTrailingZeros(a.constLong()));
            return true;
        }
        return false;
    }

    private static void rewriteMulToShift(Function fn, Block block, int index, Insn ins,
            Value lhs, Op shiftOp, int shift) {
        Insn c = new Insn(Op.CONST_INT, new Value[0], ins.line);
        c.imm = shift;
        Value shiftVal = fn.newValue(Type.INT, c);
        block.insns.add(index, c);
        ins.op = shiftOp;
        ins.args = new Value[] {lhs, shiftVal};
    }

    private static boolean isConstInt(Value v, int k) {
        return v.isConstInt() && v.constInt() == k;
    }

    private static boolean isConstLong(Value v, long k) {
        return v.isConstLong() && v.constLong() == k;
    }

    private static boolean isPosPow2(int c) {
        return c > 0 && (c & (c - 1)) == 0;
    }

    private static boolean isPosPow2(long c) {
        return c > 0L && (c & (c - 1L)) == 0L;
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

    private static Insn singleUseAndComparedToZero(Value a, Value b, Op andOp, int[] uses) {
        if (isZeroConst(b) && a.def != null && a.def.op == andOp && uses[a.id] == 1) {
            return a.def;
        }
        if (isZeroConst(a) && b.def != null && b.def.op == andOp && uses[b.id] == 1) {
            return b.def;
        }
        return null;
    }

    private static int[] countUses(Function fn) {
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
        return uses;
    }

    private static boolean eliminateDeadCode(Function fn) {
        int[] uses = countUses(fn);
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
