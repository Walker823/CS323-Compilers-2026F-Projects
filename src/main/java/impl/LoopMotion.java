package impl;

import impl.IrFunction.*;
import java.util.*;

/** Natural loops with a unique entering edge, processed inside out. */
final class LoopMotion {
    private record Loop(Block head, Block outside, Set<Block> members) {}

    static void run(IrFunction ir) {
        if (ir.blocks.size() < 3) return;
        ControlFlow cfg = new ControlFlow(ir);
        List<Loop> loops = new ArrayList<>();
        for (Block head : ir.blocks) {
            Set<Block> pred = cfg.predecessors.get(head);
            if (pred.size() < 2) continue;
            List<Block> entries = pred.stream().filter(p -> !cfg.dominates(head, p)).toList();
            if (entries.size() != 1) continue;
            Block outside = entries.get(0);
            Set<Block> members = new HashSet<>();
            members.add(head);
            Deque<Block> work = new ArrayDeque<>(pred);
            work.remove(outside);
            while (!work.isEmpty()) {
                Block b = work.pop();
                if (members.add(b)) work.addAll(cfg.predecessors.get(b));
            }
            if (members.size() > 1) loops.add(new Loop(head, outside, members));
        }
        loops.sort(Comparator.comparingInt(l -> l.members.size()));
        Set<Block> processed = new HashSet<>();
        for (Loop loop : loops) {
            hoist(ir, loop, !Collections.disjoint(loop.members, processed));
            processed.add(loop.head);
        }
    }

    private static void hoist(IrFunction ir, Loop loop, boolean nested) {
        Set<String> local = new HashSet<>();
        for (Block b : loop.members) {
            for (Inst p : b.phis) local.add(p.result);
            for (Inst i : b.body) if (i.result != null) local.add(i.result);
        }
        // The outside block may also skip the loop. Never speculate memory or a trap.
        for (Block b : ir.blocks) {
            if (!loop.members.contains(b)) continue;
            for (Iterator<Inst> it = b.body.iterator(); it.hasNext();) {
                Inst i = it.next();
                // In a single loop, a fixed offset can fold into the load/store.
                if (i.op == Op.GEP && i.type.startsWith("[")
                        && (nested || !Arithmetic.literal(i.args.get(1)))
                        && Collections.disjoint(i.args, local)) {
                    loop.outside.body.add(i);
                    local.remove(i.result);
                    it.remove();
                }
            }
        }
    }
}
