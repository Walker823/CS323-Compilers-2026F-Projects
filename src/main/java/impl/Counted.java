package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Canonical positive trip counts and conservative memory checks for loop transforms. */
record Counted(Block body, Inst index, Inst step, Inst test, int limit, Block entry) {
    static Counted find(Block head, Block latch) {
        if (latch.end.edges.size() != 2 || latch.end.edges.get(0) != head || latch.end.edges.get(1) == head) return null;
        Inst test = null;
        for (Inst i : latch.body) if (latch.end.args.get(0).equals(i.result)) test = i;
        if (test == null || test.op != SLT || !Arithmetic.literal(test.args.get(1))) return null;
        int n = Integer.parseInt(test.args.get(1));
        if (n <= 1) return null;
        for (Inst p : head.phis) {
            int r = p.edges.indexOf(latch);
            if (p.edges.size() != 2 || r < 0 || !p.args.get(1 - r).equals("0")) continue;
            for (Inst i : latch.body) {
                if (i.op == ADD && i.result.equals(test.args.get(0)) && i.result.equals(p.args.get(r))
                        && i.args.equals(List.of(p.result, "1"))) {
                    return new Counted(head, p, i, test, n, p.edges.get(1 - r));
                }
            }
        }
        return null;
    }

    // Both direct indexing and non-overlap depend on the declared array extent.
    static boolean fits(Inst gep, int limit) {
        if (!gep.type.startsWith("[")) return false;
        int end = gep.type.indexOf(' ');
        return end > 1 && end <= 11 && Long.parseLong(gep.type, 1, end, 10) >= limit;
    }

    static boolean plain(Inst i) {
        return switch (i.op) {
            case GEP, ADD, SUB, MUL, EQ, NE, SLT, SLE, SGT, SGE, ZEXT -> true;
            case LOAD, STORE -> i.type.equals("i32");
            case SDIV, SREM -> Arithmetic.literal(i.args.get(1))
                    && !i.args.get(1).equals("0") && !i.args.get(1).equals("-1");
            default -> false;
        };
    }

    static Set<String> roots(IrFunction ir) {
        Set<String> roots = new HashSet<>();
        for (Inst i : ir.entry.body) if (i.op == ALLOCA) roots.add(i.result);
        return roots;
    }

    static boolean privateResults(IrFunction ir, Set<Block> region, Set<String> allowed) {
        Set<String> defs = new HashSet<>();
        for (Block b : region) {
            for (Inst i : b.phis) defs.add(i.result);
            for (Inst i : b.body) if (i.result != null) defs.add(i.result);
        }
        defs.removeAll(allowed);
        for (Block b : ir.blocks) {
            if (region.contains(b)) continue;
            for (Inst p : b.phis) if (!Collections.disjoint(p.args, defs)) return false;
            for (Inst i : b.body) if (!Collections.disjoint(i.args, defs)) return false;
            if (!Collections.disjoint(b.end.args, defs)) return false;
        }
        return true;
    }
}
