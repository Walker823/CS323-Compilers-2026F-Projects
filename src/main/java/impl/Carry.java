package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Forward a[i] to a[i-1] on the next trip of a single-writer loop. */
final class Carry {
    static void run(IrFunction ir) {
        for (Block b : List.copyOf(ir.blocks)) {
            if (b.end.edges.size() == 2 && b.end.edges.get(0) == b) tryLoop(ir, b);
        }
    }

    private static void tryLoop(IrFunction ir, Block b) {
        Map<String, Inst> defs = new HashMap<>();
        for (Inst p : b.phis) defs.put(p.result, p);
        Inst store = null;
        for (Inst i : b.body) {
            if (i.op == CALL || i.op == POW) return;
            if (i.op == STORE) {
                if (store != null || !i.type.equals("i32")) return;
                store = i;
            }
            if (i.result != null) defs.put(i.result, i);
        }
        if (store == null) return;
        Inst slot = defs.get(store.args.get(1));
        if (slot == null || slot.op != GEP || !slot.type.startsWith("[")) return;
        String array = slot.args.get(0);
        if (defs.containsKey(array)) return;
        Inst index = defs.get(slot.args.get(1));
        if (index == null || index.op != PHI || index.edges.size() != 2) return;
        int r = index.edges.indexOf(b);
        if (r < 0) return;
        Inst step = defs.get(index.args.get(r));
        String initial = index.args.get(1 - r);
        if (step == null || step.op != ADD || !step.args.equals(List.of(index.result, "1"))
                || !Arithmetic.literal(initial) || Integer.parseInt(initial) < 1) return;
        for (Inst load : b.body) {
            if (load == store) break;
            if (load.op != LOAD || !load.type.equals("i32")) continue;
            Inst ptr = defs.get(load.args.get(0));
            if (ptr == null || ptr.op != GEP || !ptr.type.equals(slot.type) || !ptr.args.get(0).equals(array)) continue;
            Inst prev = defs.get(ptr.args.get(1));
            if (prev == null || prev.op != SUB || !prev.args.equals(List.of(index.result, "1"))) continue;
            // Split only the entering edge. A zero-trip loop must perform no preload.
            Block outside = index.edges.get(1 - r);
            Block first = new Block(b.name + ".seed");
            Collections.replaceAll(outside.end.edges, b, first);
            for (Inst p : b.phis) Collections.replaceAll(p.edges, outside, first);
            ir.blocks.add(ir.blocks.indexOf(b), first);
            Inst addr = new Inst(ir.temp(), GEP, slot.type, array, Integer.toString(Integer.parseInt(initial) - 1));
            Inst seed = new Inst(ir.temp(), LOAD, "i32", addr.result);
            first.body.addAll(List.of(addr, seed));
            first.end = Inst.jump(b);
            Inst value = new Inst(ir.temp(), PHI, "i32");
            value.incoming(first, seed.result);
            value.incoming(b, store.args.get(0));
            b.phis.add(value);
            Map<String, String> aliases = new HashMap<>();
            aliases.put(load.result, value.result);
            ir.substitute(aliases);
            Optimizer.removeDeadCode(ir);
            return;
        }
    }
}
