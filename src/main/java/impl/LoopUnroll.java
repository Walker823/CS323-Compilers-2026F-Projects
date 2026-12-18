package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Counted self-loops after promotion and constant propagation. */
final class LoopUnroll {
    private final IrFunction ir;
    // Bound both a single expansion and the total growth of one function.
    private static final int BUDGET = 512;
    private static final int MAX_BODY = 128;
    private int budget = BUDGET;

    private LoopUnroll(IrFunction ir) {
        this.ir = ir;
    }

    static boolean run(IrFunction ir) {
        LoopUnroll pass = new LoopUnroll(ir);
        // New group blocks are not candidates for further unrolling.
        for (Block loop : List.copyOf(ir.blocks)) {
            if (loop.end.edges.size() == 2 && loop.end.edges.get(0) == loop
                    && loop.end.edges.get(1) != loop && !loop.phis.isEmpty()) pass.tryLoop(loop);
        }
        return pass.budget < BUDGET;
    }

    private void tryLoop(Block loop) {
        int accesses = 0;
        boolean division = false;
        Map<String, Inst> defs = new HashMap<>();
        for (Inst i : loop.body) {
            if (i.op == CALL || i.op == POW || i.op == ALLOCA) return;
            if (i.op == LOAD || i.op == STORE) accesses++;
            if (i.op == SDIV || i.op == SREM) division = true;
            if (i.result != null) defs.put(i.result, i);
        }
        Inst test = defs.get(loop.end.args.get(0));
        if (test == null || test.op != SLT) return;
        Inst step = defs.get(test.args.get(0));
        if (step == null || step.op != ADD || !step.args.get(1).equals("1")) return;
        String limit = test.args.get(1);
        if (defs.containsKey(limit)) return;
        Map<String, String> initial = new HashMap<>();
        Integer start = null;
        for (Inst p : loop.phis) {
            int r = p.edges.indexOf(loop);
            if (r < 0 || p.edges.size() != 2 || p.result.equals(limit)) return;
            String v = p.args.get(1 - r);
            initial.put(p.result, v);
            if (p.result.equals(step.args.get(0)) && p.args.get(r).equals(step.result)
                    && Arithmetic.literal(v)) start = Integer.valueOf(v);
        }
        if (start == null) return;
        boolean fixed = Arithmetic.literal(limit);
        long count = fixed ? Long.parseLong(limit) - start : Long.MAX_VALUE;
        if (count < 2) return;
        // The guard (if any) remains outside the loop. The strict comparison of the
        // incremented induction variable guarantees that the increment cannot wrap.
        boolean full = count <= 8;
        int factor = full ? (int) count : 4;
        int cost = factor * loop.body.size();
        if (cost > Math.min(MAX_BODY, budget)) return;
        if (fixed && count % factor == 0) {
            expand(loop, initial, factor, full);
        } else {
            // The extra guard and scalar suffix are costly for arithmetic-heavy loops.
            if (start > Integer.MAX_VALUE - factor || accesses == 0 || (division && accesses < 2)) return;
            groupedPrefix(loop, initial, step, limit, factor, start);
        }
        budget -= cost;
    }

    // The backedge inputs are simultaneous assignments, including swaps and rotations.
    private static Map<String, String> backedge(Block loop, Map<String, String> values) {
        Map<String, String> next = new HashMap<>();
        for (Inst p : loop.phis) {
            String arg = p.args.get(p.edges.indexOf(loop));
            next.put(p.result, values.getOrDefault(arg, arg));
        }
        return next;
    }

    private Map<String, String> copy(Block loop, List<Inst> out, Map<String, String> values, int factor) {
        for (int n = 0; n < factor; n++) {
            if (n != 0) values = backedge(loop, values);
            for (Inst i : loop.body) {
                Inst clone = new Inst(i.result == null ? null : ir.temp(), i.op, i.type);
                for (String arg : i.args) clone.args.add(values.getOrDefault(arg, arg));
                out.add(clone);
                if (i.result != null) values.put(i.result, clone.result);
            }
        }
        return values;
    }

    private void expand(Block loop, Map<String, String> initial, int factor, boolean full) {
        if (!full) loop.phis.forEach(p -> initial.put(p.result, p.result));
        List<Inst> body = new ArrayList<>();
        Map<String, String> last = copy(loop, body, initial, factor);
        if (full) {
            loop.phis.clear();
            loop.end = Inst.jump(loop.end.edges.get(1));
        } else {
            Map<String, String> next = backedge(loop, last);
            for (Inst p : loop.phis) p.args.set(p.edges.indexOf(loop), next.get(p.result));
            loop.end.args.set(0, last.get(loop.end.args.get(0)));
        }
        loop.body.clear();
        loop.body.addAll(body);
        // Live-outs refer to the final copy. Do not recursively chase simultaneous phi updates.
        for (Block b : ir.blocks) {
            if (b == loop) continue;
            for (Inst i : b.phis) i.args.replaceAll(v -> last.getOrDefault(v, v));
            for (Inst i : b.body) i.args.replaceAll(v -> last.getOrDefault(v, v));
            b.end.args.replaceAll(v -> last.getOrDefault(v, v));
        }
    }

    // Reserve 1..factor iterations for the original loop. The existing entry guard
    // still handles zero iterations. At group entry limit > start + factor, so limit - factor fits i32.
    private void groupedPrefix(Block loop, Map<String, String> initial, Inst step, String limit, int factor, int start) {
        Inst p0 = loop.phis.get(0);
        Block pre = p0.edges.get(1 - p0.edges.indexOf(loop));
        Block gate = new Block(loop.name + ".check");
        Block group = new Block(loop.name + ".group");
        Collections.replaceAll(pre.end.edges, loop, gate);
        int pos = ir.blocks.indexOf(loop);
        ir.blocks.addAll(pos, List.of(gate, group));
        String width = Integer.toString(factor);
        Inst enter = new Inst(ir.temp(), SGT, "i32", limit, Integer.toString(start + factor));
        gate.body.add(enter);
        gate.end = new Inst(null, BR, null, enter.result);
        gate.end.edges.addAll(List.of(group, loop));
        Map<String, String> vars = new HashMap<>();
        for (Inst p : loop.phis) {
            Inst q = new Inst(ir.temp(), PHI, p.type);
            q.incoming(gate, initial.get(p.result));
            vars.put(p.result, q.result);
            group.phis.add(q);
        }
        Map<String, String> last = copy(loop, group.body, vars, factor);
        Map<String, String> next = backedge(loop, last);
        for (int j = 0; j < loop.phis.size(); j++) {
            Inst p = loop.phis.get(j);
            String value = next.get(p.result);
            group.phis.get(j).incoming(group, value);
            Collections.replaceAll(p.edges, pre, gate);
            p.incoming(group, value);
        }
        Inst bound = new Inst(ir.temp(), SUB, "i32", limit, width);
        Inst more = new Inst(ir.temp(), SLT, "i32", last.get(step.result), bound.result);
        group.body.add(bound);
        group.body.add(more);
        group.end = new Inst(null, BR, null, more.result);
        group.end.edges.addAll(List.of(group, loop));
    }
}
