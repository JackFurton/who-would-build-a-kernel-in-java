package duke.compiler;

import duke.compiler.SsaIr.Block;
import duke.compiler.SsaIr.Function;
import duke.compiler.SsaIr.HandlerLocal;
import duke.compiler.SsaIr.Insn;
import duke.compiler.SsaIr.Op;
import duke.compiler.SsaIr.Phi;
import duke.compiler.SsaIr.RegLoc;
import duke.compiler.SsaIr.SpillLoc;
import duke.compiler.SsaIr.Value;
import duke.compiler.SsaIr.XmmLoc;
import duke.compiler.asm.Reg;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Backward liveness analysis and linear-scan register allocation over the SSA CFG.
 *
 * <p>RAX, RCX and RDX stay reserved as fixed/scratch GPRs (for idiv, shifts, call returns and
 * parallel-move cycle breaking); the other 11 GPRs (RBX, RSI, RDI, R8..R15) are allocatable. For
 * FLOAT and DOUBLE values, XMM0 and XMM1 stay reserved as scratch and XMM2..XMM15 (14 registers)
 * are allocatable. Because Duke's runtime treats all GPRs and XMM registers as caller-saved and
 * scans only rbp-relative stack slots at GC safepoints, values live across a call/clobber are
 * assigned spill slots (reusing incoming parameter slots above rbp for parameters, and separating
 * REF and VALUE spill slots for GC safety). Values live across a loop back-edge preemption poll
 * stay in registers on the fast path and are saved on the cold path.
 */
final class LinearScan {

    static final Reg[] ALLOCATABLE = {
            Reg.RBX, Reg.RSI, Reg.RDI,
            Reg.R8, Reg.R9, Reg.R10, Reg.R11, Reg.R12, Reg.R13, Reg.R14, Reg.R15
    };

    static final int[] ALLOCATABLE_XMM = {
            2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15
    };

    record Allocation(
            int frameSlots,
            Map<Insn, List<Value>> liveBefore,
            Map<Insn, List<Value>> liveAfter) {}

    private static final class Interval {
        final Value value;
        int start;
        int end;
        boolean mustSpill;
        Reg reg;
        int xmm = -1;
        int spillSlot = -1;

        Interval(Value value, int start, int end) {
            this.value = value;
            this.start = start;
            this.end = end;
        }
    }

    private static final String HEAP = "duke/rt/Heap";
    private static final String TYPES = "duke/rt/Types";
    private static final String EXCEPTIONS = "duke/rt/Exceptions";

    private LinearScan() {
    }

    static Allocation allocate(Compiler program, Function fn) {
        int nVals = fn.nextValueId;
        Value[] byId = new Value[nVals];
        for (Value p : fn.params) {
            byId[p.id] = p;
        }
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                byId[phi.result.id] = phi.result;
            }
            for (Insn ins : b.insns) {
                if (ins.result != null) {
                    byId[ins.result.id] = ins.result;
                }
            }
        }

        // 1. Reserve handler-live local slots below rbp (after MONITOR_SLOT if synchronized).
        int nextFrameSlot = fn.synchronizedMethod ? 2 : 1;
        for (Block b : fn.blocks) {
            for (Insn ins : b.insns) {
                if (ins.op == Op.LOAD_LOCAL || ins.op == Op.STORE_LOCAL) {
                    HandlerLocal key = new HandlerLocal(ins.localSlot, ins.localIsRef);
                    if (!fn.handlerLocalOffsets.containsKey(key)) {
                        fn.handlerLocalOffsets.put(key, -8 * nextFrameSlot++);
                    }
                }
            }
        }

        // 2. Number instructions (even positions; odd positions represent pre-instruction safepoints).
        int pos = 2;
        for (Block b : fn.blocks) {
            b.from = pos;
            pos += 2; // phi entry point
            for (Insn ins : b.insns) {
                ins.pos = pos;
                pos += 2;
            }
            b.to = pos;
        }

        // 3. Backward dataflow liveness analysis on SSA values.
        int nBlocks = fn.blocks.size();
        BitSet[] liveIn = new BitSet[nBlocks];
        BitSet[] liveOut = new BitSet[nBlocks];
        for (int i = 0; i < nBlocks; i++) {
            liveIn[i] = new BitSet(nVals);
            liveOut[i] = new BitSet(nVals);
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int bi = nBlocks - 1; bi >= 0; bi--) {
                Block b = fn.blocks.get(bi);
                BitSet out = new BitSet(nVals);
                for (Block s : b.succs) {
                    BitSet sIn = (BitSet) liveIn[s.id].clone();
                    for (Phi phi : s.phis) {
                        sIn.clear(phi.result.id);
                    }
                    out.or(sIn);
                    for (Phi phi : s.phis) {
                        Value inVal = phi.inputs.get(b);
                        if (inVal != null && !inVal.isRematerializable()) {
                            out.set(inVal.id);
                        }
                    }
                }
                BitSet in = (BitSet) out.clone();
                for (int i = b.insns.size() - 1; i >= 0; i--) {
                    Insn ins = b.insns.get(i);
                    if (ins.result != null) {
                        in.clear(ins.result.id);
                    }
                    for (Value a : ins.args) {
                        if (!a.isRematerializable()) {
                            in.set(a.id);
                        }
                    }
                }
                for (Phi phi : b.phis) {
                    in.set(phi.result.id);
                }
                if (!out.equals(liveOut[bi]) || !in.equals(liveIn[bi])) {
                    liveOut[bi] = out;
                    liveIn[bi] = in;
                    changed = true;
                }
            }
        }

        // 4. Record exact per-instruction liveBefore / liveAfter sets for safepoints & back-edges,
        //    and build [start, end] live intervals plus call/clobber crossings.
        Interval[] intervals = new Interval[nVals];
        for (Value p : fn.params) {
            intervals[p.id] = new Interval(p, 0, 0);
        }
        for (Block b : fn.blocks) {
            for (Phi phi : b.phis) {
                intervals[phi.result.id] = new Interval(phi.result, b.from, b.from);
            }
            for (Insn ins : b.insns) {
                if (ins.result != null && !ins.result.isRematerializable()) {
                    intervals[ins.result.id] = new Interval(ins.result, ins.pos, ins.pos);
                }
            }
        }

        Map<Insn, List<Value>> liveBeforeMap = new HashMap<>();
        Map<Insn, List<Value>> liveAfterMap = new HashMap<>();

        for (int bi = 0; bi < nBlocks; bi++) {
            Block b = fn.blocks.get(bi);
            BitSet live = (BitSet) liveOut[bi].clone();
            // Any value live out of block b must stay alive through the end of block b (phi copies).
            for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                extend(intervals[id], b.from, b.to);
            }
            for (int i = b.insns.size() - 1; i >= 0; i--) {
                Insn ins = b.insns.get(i);
                if (ins.result != null) {
                    live.clear(ins.result.id);
                    extend(intervals[ins.result.id], ins.pos, ins.pos);
                }
                boolean backEdge = ins.backEdge;
                boolean safepoint = isSafepoint(program, fn, ins);
                boolean preSafepoint = hasPreSafepoint(program, fn, ins);
                if (safepoint || backEdge) {
                    liveAfterMap.put(ins, toValueList(live, byId));
                }
                // Any value live AFTER a clobbering instruction must spill across it.
                if (clobbersRegs(program, fn, ins)) {
                    for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                        intervals[id].mustSpill = true;
                    }
                }
                // Any REF live after a safepoint must be in a stack slot for GC.
                if (safepoint) {
                    for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                        if (byId[id].type.ref) {
                            intervals[id].mustSpill = true;
                        }
                    }
                }

                for (Value a : ins.args) {
                    if (!a.isRematerializable()) {
                        live.set(a.id);
                        extend(intervals[a.id], ins.pos, ins.pos);
                    }
                }
                if (preSafepoint || backEdge) {
                    liveBeforeMap.put(ins, toValueList(live, byId));
                }
                // Pre-instruction clobbers (e.g. ensureInitialized before PUTSTATIC / CALL_STATIC)
                // clobber registers BEFORE this instruction's own inputs are consumed.
                if (hasPreClobber(program, fn, ins)) {
                    for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                        intervals[id].mustSpill = true;
                    }
                } else if (preSafepoint) {
                    for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                        if (byId[id].type.ref) {
                            intervals[id].mustSpill = true;
                        }
                    }
                }
            }
            // Values live into block b cover from b.from.
            for (int id = live.nextSetBit(0); id >= 0; id = live.nextSetBit(id + 1)) {
                extend(intervals[id], b.from, b.from);
            }
        }

        // Any value that can be folded directly as an immediate doesn't need a register if it has
        // no non-foldable uses — still, giving constants normal short intervals is simple and clean.
        // Force unused params to keep their incoming parameter slot (zero prologue copy).
        List<Interval> all = new ArrayList<>();
        for (Interval iv : intervals) {
            if (iv != null) {
                if (iv.value.paramSlot >= 0 && iv.end == 0) {
                    iv.mustSpill = true;
                }
                all.add(iv);
            }
        }
        all.sort(Comparator.comparingInt((Interval iv) -> iv.start).thenComparingInt(iv -> iv.value.id));

        // 5. Linear scan over sorted intervals.
        List<Interval> activeReg = new ArrayList<>();
        List<Interval> activeXmm = new ArrayList<>();
        List<Interval> activeSpillRef = new ArrayList<>();
        List<Interval> activeSpillVal = new ArrayList<>();
        Deque<Reg> freeRegs = new ArrayDeque<>(List.of(ALLOCATABLE));
        Deque<Integer> freeXmms = new ArrayDeque<>();
        for (int x : ALLOCATABLE_XMM) {
            freeXmms.addLast(x);
        }
        Deque<Integer> freeRefSlots = new ArrayDeque<>();
        Deque<Integer> freeValSlots = new ArrayDeque<>();

        for (Interval cur : all) {
            // Expire finished register intervals.
            activeReg.removeIf(iv -> {
                if (iv.end <= cur.start) {
                    freeRegs.addFirst(iv.reg);
                    return true;
                }
                return false;
            });
            activeXmm.removeIf(iv -> {
                if (iv.end <= cur.start) {
                    freeXmms.addFirst(iv.xmm);
                    return true;
                }
                return false;
            });
            // Expire finished spill intervals.
            expireSpills(activeSpillRef, freeRefSlots, cur.start);
            expireSpills(activeSpillVal, freeValSlots, cur.start);

            if (cur.mustSpill) {
                nextFrameSlot = assignSpill(fn, cur, activeSpillRef, activeSpillVal, freeRefSlots, freeValSlots, nextFrameSlot);
                continue;
            }
            if (cur.value.type.isFloat()) {
                if (!freeXmms.isEmpty()) {
                    int chosen = pickXmm(cur.value, freeXmms);
                    cur.xmm = chosen;
                    cur.value.location = new XmmLoc(chosen);
                    propagateXmmHint(cur.value, chosen);
                    insertByEnd(activeXmm, cur);
                } else {
                    Interval spill = activeXmm.getLast();
                    if (spill.end > cur.end) {
                        cur.xmm = spill.xmm;
                        cur.value.location = new XmmLoc(cur.xmm);
                        activeXmm.removeLast();
                        insertByEnd(activeXmm, cur);
                        spill.xmm = -1;
                        nextFrameSlot = assignSpill(fn, spill, activeSpillRef, activeSpillVal, freeRefSlots, freeValSlots, nextFrameSlot);
                    } else {
                        nextFrameSlot = assignSpill(fn, cur, activeSpillRef, activeSpillVal, freeRefSlots, freeValSlots, nextFrameSlot);
                    }
                }
                continue;
            }
            if (!freeRegs.isEmpty()) {
                Reg chosen = pickReg(cur.value, freeRegs);
                cur.reg = chosen;
                cur.value.location = new RegLoc(chosen);
                propagateHint(cur.value, chosen);
                insertByEnd(activeReg, cur);
            } else {
                Interval spill = activeReg.getLast();
                if (spill.end > cur.end) {
                    cur.reg = spill.reg;
                    cur.value.location = new RegLoc(cur.reg);
                    activeReg.removeLast();
                    insertByEnd(activeReg, cur);
                    spill.reg = null;
                    nextFrameSlot = assignSpill(fn, spill, activeSpillRef, activeSpillVal, freeRefSlots, freeValSlots, nextFrameSlot);
                } else {
                    nextFrameSlot = assignSpill(fn, cur, activeSpillRef, activeSpillVal, freeRefSlots, freeValSlots, nextFrameSlot);
                }
            }
        }

        int frameSlots = nextFrameSlot - 1;
        fn.frameSlots = frameSlots;
        return new Allocation(frameSlots, liveBeforeMap, liveAfterMap);
    }

    private static boolean needsInitCheck(Compiler program, Function fn, String owner) {
        return program.needsInit(owner) && !program.pool().isSubclass(fn.method.ownerName(), owner);
    }

    private static boolean clobbersRegs(Compiler program, Function fn, Insn ins) {
        return switch (ins.op) {
            case CALL_STATIC, CALL_SPECIAL, CALL_VIRTUAL, CALL_INTERFACE, CALL_DYNAMIC,
                    NEW_OBJECT, NEW_ARRAY, NEW_MULTI_ARRAY,
                    INSTANCEOF, CHECKCAST,
                    MONITOR_ENTER, MONITOR_EXIT -> true;
            case GETSTATIC, PUTSTATIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedField) ins.extra).ownerName());
            case ARRAY_STORE -> ins.typeKind == java.lang.classfile.TypeKind.REFERENCE;
            case MAGIC -> magicClobbersRegs(program, fn, ins.name);
            default -> false;
        };
    }

    private static boolean isSafepoint(Compiler program, Function fn, Insn ins) {
        return switch (ins.op) {
            case CALL_STATIC, CALL_SPECIAL, CALL_VIRTUAL, CALL_INTERFACE, CALL_DYNAMIC,
                    NEW_OBJECT, NEW_ARRAY, NEW_MULTI_ARRAY,
                    INSTANCEOF, CHECKCAST,
                    MONITOR_ENTER, MONITOR_EXIT,
                    THROW, NULL_CHECK -> true;
            case ARRAY_LOAD -> !ins.nonNull || !ins.inBounds;
            case ARRAY_STORE -> ins.typeKind == java.lang.classfile.TypeKind.REFERENCE
                    || !ins.nonNull || !ins.inBounds;
            case GETFIELD, PUTFIELD, ARRAY_LENGTH -> !ins.nonNull;
            case GETSTATIC, PUTSTATIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedField) ins.extra).ownerName());
            case IDIV, IREM, LDIV, LREM -> !ins.nonZeroDivisor;
            case MAGIC -> "enterUser".equals(ins.name) || "enterUserWith".equals(ins.name)
                    || ("interruptStubs".equals(ins.name) && needsInitCheck(program, fn, Compiler.INTERRUPTS));
            default -> false;
        };
    }

    private static boolean hasPreSafepoint(Compiler program, Function fn, Insn ins) {
        return switch (ins.op) {
            case GETSTATIC, PUTSTATIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedField) ins.extra).ownerName());
            case CALL_STATIC, CALL_DYNAMIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedMethod) ins.extra).ownerName());
            case NEW_OBJECT -> needsInitCheck(program, fn, ins.owner) || needsInitCheck(program, fn, HEAP);
            case NEW_ARRAY, NEW_MULTI_ARRAY -> needsInitCheck(program, fn, HEAP);
            case INSTANCEOF -> needsInitCheck(program, fn, TYPES);
            case CHECKCAST, NULL_CHECK -> true;
            case ARRAY_LOAD -> !ins.nonNull || !ins.inBounds;
            case ARRAY_STORE -> ins.typeKind == java.lang.classfile.TypeKind.REFERENCE
                    || !ins.nonNull || !ins.inBounds;
            case GETFIELD, PUTFIELD, ARRAY_LENGTH, CALL_VIRTUAL, CALL_INTERFACE,
                    MONITOR_ENTER, MONITOR_EXIT -> !ins.nonNull;
            case CALL_SPECIAL -> !"<init>".equals(ins.name) && !ins.nonNull;
            case THROW -> !ins.nonNull || needsInitCheck(program, fn, EXCEPTIONS);
            case IDIV, IREM, LDIV, LREM -> !ins.nonZeroDivisor;
            case MAGIC -> "interruptStubs".equals(ins.name) && needsInitCheck(program, fn, Compiler.INTERRUPTS);
            default -> false;
        };
    }

    private static boolean hasPreClobber(Compiler program, Function fn, Insn ins) {
        if (fn.synchronizedMethod && ins.op == Op.RETURN) {
            return true;
        }
        return switch (ins.op) {
            case GETSTATIC, PUTSTATIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedField) ins.extra).ownerName());
            case CALL_STATIC, CALL_DYNAMIC -> needsInitCheck(program, fn, ((ClassPool.ResolvedMethod) ins.extra).ownerName());
            case NEW_OBJECT -> needsInitCheck(program, fn, ins.owner) || needsInitCheck(program, fn, HEAP);
            case NEW_ARRAY, NEW_MULTI_ARRAY -> needsInitCheck(program, fn, HEAP);
            case INSTANCEOF -> needsInitCheck(program, fn, TYPES);
            case CHECKCAST -> true;
            case ARRAY_STORE -> ins.typeKind == java.lang.classfile.TypeKind.REFERENCE;
            case THROW -> needsInitCheck(program, fn, EXCEPTIONS);
            case MAGIC -> "interruptStubs".equals(ins.name) && needsInitCheck(program, fn, Compiler.INTERRUPTS);
            default -> false;
        };
    }

    private static boolean magicClobbersRegs(Compiler program, Function fn, String name) {
        return switch (name) {
            case "copyMemory", "fillMemory", "zeroMemoryWords", "loadSegments",
                    "cpuid", "syscall", "switchStack", "enterUser", "enterUserWith",
                    "copyUserMemory", "loadUserInt", "cloneThread",
                    "leaveUser", "resumeAt", "fxrstor" -> true;
            case "interruptStubs" -> needsInitCheck(program, fn, Compiler.INTERRUPTS);
            default -> false;
        };
    }

    private static void extend(Interval iv, int a, int b) {
        if (iv == null) {
            return;
        }
        if (a < iv.start) {
            iv.start = a;
        }
        if (b > iv.end) {
            iv.end = b;
        }
    }

    private static List<Value> toValueList(BitSet set, Value[] byId) {
        List<Value> list = new ArrayList<>();
        for (int id = set.nextSetBit(0); id >= 0; id = set.nextSetBit(id + 1)) {
            list.add(byId[id]);
        }
        return list;
    }

    private static void expireSpills(List<Interval> active, Deque<Integer> free, int pos) {
        active.removeIf(iv -> {
            if (iv.end <= pos) {
                free.addFirst(iv.spillSlot);
                return true;
            }
            return false;
        });
    }

    private static int assignSpill(Function fn, Interval iv,
            List<Interval> activeRef, List<Interval> activeVal,
            Deque<Integer> freeRef, Deque<Integer> freeVal, int nextFrameSlot) {
        // Incoming parameters already live in their caller-pushed slot above rbp.
        if (iv.value.paramSlot >= 0) {
            iv.value.location = new SpillLoc(paramOffset(fn.argSlots, iv.value.paramSlot));
            return nextFrameSlot;
        }
        Deque<Integer> free = iv.value.type.ref ? freeRef : freeVal;
        List<Interval> active = iv.value.type.ref ? activeRef : activeVal;
        int slot;
        if (!free.isEmpty()) {
            slot = free.removeFirst();
        } else {
            slot = nextFrameSlot++;
        }
        iv.spillSlot = slot;
        iv.value.location = new SpillLoc(-8 * slot);
        insertByEnd(active, iv);
        return nextFrameSlot;
    }

    static int paramOffset(int argSlots, int slot) {
        return 16 + 8 * (argSlots - 1 - slot);
    }

    private static Reg pickReg(Value v, Deque<Reg> freeRegs) {
        if (v.hint != null && freeRegs.remove(v.hint)) {
            return v.hint;
        }
        return freeRegs.removeFirst();
    }

    private static void propagateHint(Value v, Reg reg) {
        if (v.phi != null) {
            for (Value in : v.phi.inputs.values()) {
                if (in.hint == null) {
                    in.hint = reg;
                }
            }
        }
    }

    private static int pickXmm(Value v, Deque<Integer> freeXmms) {
        if (v.xmmHint >= 0 && freeXmms.remove(v.xmmHint)) {
            return v.xmmHint;
        }
        return freeXmms.removeFirst();
    }

    private static void propagateXmmHint(Value v, int xmm) {
        if (v.phi != null) {
            for (Value in : v.phi.inputs.values()) {
                if (in.xmmHint < 0) {
                    in.xmmHint = xmm;
                }
            }
        }
    }

    private static void insertByEnd(List<Interval> list, Interval iv) {
        int i = list.size();
        while (i > 0 && list.get(i - 1).end > iv.end) {
            i--;
        }
        list.add(i, iv);
    }
}
