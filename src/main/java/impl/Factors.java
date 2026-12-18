package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

final class Factors {
    // Only sole-use products disappear, so factoring saves a multiply.
    static boolean run(IrFunction ir) {
        Map<String, Integer> uses = new HashMap<>();
        ir.forEach(i -> i.args.forEach(a -> uses.merge(a, 1, Integer::sum)));
        boolean changed = false;
        for (Block b : ir.blocks) {
            Map<String, Inst> products = new HashMap<>();
            ListIterator<Inst> it = b.body.listIterator();
            while (it.hasNext()) {
                Inst i = it.next();
                if (i.op == MUL && uses.getOrDefault(i.result, 0) == 1) products.put(i.result, i);
                if (i.op != ADD && i.op != SUB) continue;
                Inst x = products.get(i.args.get(0)), y = products.get(i.args.get(1));
                if (x == null || y == null) continue;
                for (String common : x.args) {
                    if (!y.args.contains(common)) continue;
                    Inst sum = new Inst(ir.temp(), i.op, "i32", x.args.get(1 - x.args.indexOf(common)),
                            y.args.get(1 - y.args.indexOf(common)));
                    it.set(sum);
                    it.add(new Inst(i.result, MUL, "i32", sum.result, common));
                    changed = true;
                    break;
                }
            }
        }
        return changed;
    }
}
