package impl;

import impl.IrFunction.*;
import java.util.*;

/** Pruned SSA construction for local i32 slots. No array, global or aggregate alias assumptions. */
final class Mem2Reg {
    private static final class Slot {
        final Set<Block> defs = new LinkedHashSet<>();
        final Set<Block> liveIn = new LinkedHashSet<>();
        final Deque<String> values = new ArrayDeque<>();

        boolean definitelyInitialized(ControlFlow cfg, Block entry) {
            // A use before the first store in a block is live through every predecessor
            // without a store. Reaching entry means that some path lacks a definition.
            Deque<Block> work = new ArrayDeque<>(liveIn);
            while (!work.isEmpty()) {
                Block b = work.pop();
                for (Block p : cfg.predecessors.get(b)) {
                    if (!defs.contains(p) && liveIn.add(p)) work.push(p);
                }
            }
            return !liveIn.contains(entry);
        }
    }

    private final Map<String, Slot> slots = new LinkedHashMap<>();
    private final Map<Inst, Slot> phis = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();

    void run(IrFunction ir) {
        for (Inst i : ir.entry.body) {
            if (i.op == Op.ALLOCA && i.type.equals("i32")) slots.put(i.result, new Slot());
        }
        if (slots.isEmpty()) return;
        for (Block b : ir.blocks) {
            for (Inst phi : b.phis) phi.args.forEach(slots::remove);
            b.end.args.forEach(slots::remove);
            for (Inst i : b.body) {
                for (int n = 0; n < i.args.size(); n++) {
                    String arg = i.args.get(n);
                    Slot slot = slots.get(arg);
                    if (slot == null) continue;
                    if (i.op == Op.STORE && n == 1) slot.defs.add(b);
                    else if (i.op == Op.LOAD && n == 0) {
                        if (!slot.defs.contains(b)) slot.liveIn.add(b);
                    } else slots.remove(arg);
                }
            }
        }
        ControlFlow cfg = new ControlFlow(ir);
        slots.values().removeIf(slot -> !slot.definitelyInitialized(cfg, ir.entry));
        for (Slot slot : slots.values()) {
            Deque<Block> work = new ArrayDeque<>(slot.defs);
            Set<Block> placed = new HashSet<>();
            while (!work.isEmpty()) {
                for (Block join : cfg.frontier.get(work.pop())) {
                    if (slot.liveIn.contains(join) && placed.add(join)) {
                        Inst phi = new Inst(ir.temp(), Op.PHI, "i32");
                        join.phis.add(phi);
                        phis.put(phi, slot);
                        if (!slot.defs.contains(join)) work.push(join);
                    }
                }
            }
        }
        // Explicit enter/leave frames keep long dominator chains off the Java stack.
        record Frame(Block block, List<Slot> undo) {}
        Deque<Frame> work = new ArrayDeque<>();
        work.push(new Frame(ir.entry, null));
        while (!work.isEmpty()) {
            Frame frame = work.pop();
            if (frame.undo != null) {
                for (Slot slot : frame.undo) slot.values.pop();
                continue;
            }
            Block b = frame.block;
            List<Slot> undo = new ArrayList<>();
            rename(b, undo);
            work.push(new Frame(b, undo));
            for (Block child : cfg.children.get(b)) work.push(new Frame(child, null));
        }
        ir.substitute(aliases);
    }

    private void rename(Block b, List<Slot> undo) {
        for (Inst phi : b.phis) {
            Slot slot = phis.get(phi);
            if (slot != null) {
                slot.values.push(phi.result);
                undo.add(slot);
            }
        }
        b.body.removeIf(i -> {
            if (i.op == Op.ALLOCA) return slots.containsKey(i.result);
            if (i.op == Op.STORE) {
                Slot slot = slots.get(i.args.get(1));
                if (slot == null) return false;
                slot.values.push(IrFunction.resolve(aliases, i.args.get(0)));
                undo.add(slot);
                return true;
            }
            if (i.op == Op.LOAD) {
                Slot slot = slots.get(i.args.get(0));
                if (slot == null) return false;
                aliases.put(i.result, slot.values.element());
                return true;
            }
            return false;
        });
        for (Block dest : b.end.edges) {
            for (Inst phi : dest.phis) {
                Slot slot = phis.get(phi);
                if (slot != null) phi.incoming(b, slot.values.element());
            }
        }
    }
}
