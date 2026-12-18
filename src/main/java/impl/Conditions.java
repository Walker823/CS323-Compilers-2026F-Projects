package impl;

import impl.IrFunction.*;
import java.util.*;

final class Conditions {
    // The incoming branch is the only way to enter this block. Its predicate
    // (including any comparisons shared by CSE) has a known value here.
    static boolean propagate(IrFunction ir) {
        Map<Block, Integer> incoming = new HashMap<>();
        for (Block b : ir.blocks) {
            for (Block next : b.end.edges) incoming.merge(next, 1, Integer::sum);
        }
        boolean changed = false;
        for (Block b : ir.blocks) {
            if (b.end.edges.size() != 2) continue;
            String bit = b.end.args.get(0);
            if (Arithmetic.literal(bit)) continue;
            for (int n = 0; n < 2; n++) {
                Block next = b.end.edges.get(n);
                if (incoming.get(next) != 1) continue;
                String value = n == 0 ? "1" : "0";
                for (Inst i : next.body) changed |= Collections.replaceAll(i.args, bit, value);
                changed |= Collections.replaceAll(next.end.args, bit, value);
            }
        }
        return changed;
    }

    // Bypass a join consisting solely of a private phi and its comparison.
    static boolean thread(IrFunction ir) {
        Map<String, Integer> uses = new HashMap<>();
        ir.forEach(i -> i.args.forEach(a -> uses.merge(a, 1, Integer::sum)));
        for (Block b : ir.blocks) {
            if (b.phis.size() != 1 || b.body.size() != 1 || b.end.edges.size() != 2
                    || b.end.edges.contains(b)) continue;
            Inst p = b.phis.get(0), cmp = b.body.get(0);
            if (!cmp.op.comparison() || !b.end.args.get(0).equals(cmp.result)
                    || uses.get(cmp.result) != 1 || uses.getOrDefault(p.result, 0) != 1
                    || !cmp.args.contains(p.result)) continue;
            for (int n = 0; n < p.args.size(); n++) {
                Block pred = p.edges.get(n);
                String arg = p.args.get(n);
                if (!Arithmetic.literal(arg)) continue;
                List<String> operands = new ArrayList<>(cmp.args);
                Collections.replaceAll(operands, p.result, arg);
                String bit = Arithmetic.fold(cmp.op, operands);
                if (bit == null) continue;
                Block dest = b.end.edges.get(bit.equals("1") ? 0 : 1);
                if (pred.end.edges.contains(dest) || pred == dest) continue;
                for (Inst phi : dest.phis) phi.incoming(pred, phi.args.get(phi.edges.indexOf(b)));
                Collections.replaceAll(pred.end.edges, b, dest);
                return true; // Repair obsolete incoming edges immediately in CFG simplification.
            }
        }
        return false;
    }
}
