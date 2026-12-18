package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Eliminate redundant i32 counters after unrolling has used the original bounds. */
final class Induction {
    private record Key(String start, int step) {}
    private record Counter(Inst phi, Inst next, String start, int step, List<Inst> chain) {}

    // Unrolling may have turned a single increment into a chain of increments.
    private static Counter counter(Block b, Inst p, Map<String, Inst> defs) {
        int back = p.edges.indexOf(b);
        if (back < 0 || p.edges.size() != 2 || !p.type.equals("i32")) return null;
        List<Inst> chain = new ArrayList<>();
        String v = p.args.get(back);
        int step = 0;
        while (!v.equals(p.result)) {
            Inst i = defs.get(v);
            if (i == null || (i.op != ADD && i.op != SUB)) return null;
            String a = i.args.get(0), c = i.args.get(1);
            if (i.op == ADD && Arithmetic.literal(a)) {
                c = a;
                a = i.args.get(1);
            }
            if (!Arithmetic.literal(c)) return null;
            step += i.op == ADD ? Integer.parseInt(c) : -Integer.parseInt(c);
            chain.add(i);
            v = a;
        }
        return step == 0 ? null : new Counter(p, chain.get(0), p.args.get(1 - back), step, chain);
    }

    static boolean run(IrFunction ir) {
        Map<String, Integer> uses = new HashMap<>();
        ir.forEach(i -> i.args.forEach(a -> uses.merge(a, 1, Integer::sum)));
        Map<String, String> aliases = new HashMap<>();
        for (Block b : ir.blocks) {
            if (b.phis.size() < 2 || b.end.edges.size() != 2 || b.end.edges.get(0) != b) continue;
            Map<String, Inst> defs = new HashMap<>();
            for (Inst i : b.body) if (i.result != null) defs.put(i.result, i);
            Inst test = defs.get(b.end.args.get(0));
            Map<Key, Counter> distinct = new LinkedHashMap<>();
            boolean merged = false;
            Counter index = null;
            for (Inst p : b.phis) {
                Counter c = counter(b, p, defs);
                if (c == null) continue;
                Counter same = distinct.putIfAbsent(new Key(c.start, c.step), c);
                if (same != null) {
                    aliases.put(p.result, same.phi.result);
                    merged = true;
                }
                if (test != null && test.op == SLT && c.next.result.equals(test.args.get(0))) index = c;
            }
            // Merging may introduce new uses of the index. Do not also drop it
            // on the basis of the original use counts.
            if (merged || index == null || distinct.size() < 2 || uses.get(test.result) != 1) continue;
            distinct.remove(new Key(index.start, index.step));
            if (replaceTest(ir, b, test, index, distinct.values(), defs, uses)) {
                // The zero-trip edge is unchanged. On exit from the body, the
                // original counter reached the exact bound, even after unrolling.
                aliases.put(index.next.result, test.args.get(1));
            }
        }
        return ir.substitute(aliases);
    }

    private static boolean replaceTest(IrFunction ir, Block b, Inst test, Counter i,
                                       Collection<Counter> others, Map<String, Inst> defs,
                                       Map<String, Integer> uses) {
        if (i.step <= 0 || !Arithmetic.literal(i.start)) return false;
        String bound = test.args.get(1);
        if (defs.containsKey(bound) || b.phis.stream().anyMatch(p -> p.result.equals(bound))) return false;
        Block pre = i.phi.edges.get(1 - i.phi.edges.indexOf(b));
        int start = Integer.parseInt(i.start);
        long maxTrips;
        if (Arithmetic.literal(bound)) {
            long span = (long) Integer.parseInt(bound) - start;
            if (span <= 0 || span % i.step != 0) return false;
            maxTrips = span / i.step;
        } else {
            if (i.step != 1 || pre.end.edges.size() != 2 || pre.end.edges.get(0) != b) return false;
            if (pre.body.stream().noneMatch(g -> g.op == SLT && g.result.equals(pre.end.args.get(0))
                    && g.args.equals(List.of(i.start, bound)))) return false;
            maxTrips = (long) Integer.MAX_VALUE - start;
        }
        // Only the final update may escape the loop. Its in-loop uses must be
        // the backedge and comparison, not a calculation in the loop body.
        if (uses.get(i.phi.result) != 1) return false;
        for (Inst step : i.chain) if (step != i.next && uses.get(step.result) != 1) return false;
        for (Inst p : b.phis) if (p != i.phi && p.args.contains(i.next.result)) return false;
        for (Inst use : b.body) if (use != test && use.args.contains(i.next.result)) return false;
        for (Counter c : others) {
            // The kth value is start + k*step mod 2^32. The endpoint must
            // not recur in steps 1 .. trips-1, even if the addition wraps.
            long period = 1L << (32 - Integer.numberOfTrailingZeros(c.step));
            if (maxTrips > period || b.body.indexOf(c.next) >= b.body.indexOf(test)) continue;
            String trips = Arithmetic.literal(bound) ? Integer.toString((int) maxTrips)
                    : emit(ir, pre, SUB, bound, i.start);
            String delta = emit(ir, pre, MUL, trips, Integer.toString(c.step));
            String stop = emit(ir, pre, ADD, c.start, delta);
            b.body.set(b.body.indexOf(test), new Inst(test.result, NE, "i32", c.next.result, stop));
            return true;
        }
        return false;
    }

    private static String emit(IrFunction ir, Block pre, Op op, String a, String b) {
        String folded = Arithmetic.fold(op, List.of(a, b));
        if (folded != null) return folded;
        Inst inst = new Inst(ir.temp(), op, "i32", a, b);
        pre.body.add(inst);
        return inst.result;
    }
}
