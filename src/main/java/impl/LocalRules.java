package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Fold short chains of SSA operations before i64 division lowering. */
final class LocalRules {
    static boolean run(IrFunction ir) {
        Map<String, String> aliases = new HashMap<>();
        boolean changed = false;
        for (Block b : ir.blocks) {
            Map<String, Inst> defs = new HashMap<>();
            for (int j = 0; j < b.body.size(); j++) {
                Inst i = b.body.get(j);
                if (i.result == null) continue;
                Inst replacement = simplify(i, defs, aliases);
                if (i != replacement) {
                    b.body.set(j, replacement);
                    changed = true;
                }
                defs.put(i.result, replacement);
            }
        }
        return ir.substitute(aliases) || changed;
    }

    private static Inst simplify(Inst i, Map<String, Inst> defs, Map<String, String> aliases) {
        if (i.args.size() != 2 || !i.type.equals("i32")) return i;
        String a = i.args.get(0), c = i.args.get(1);
        if ((i.op == ADD || i.op == MUL || i.op == EQ || i.op == NE) && Arithmetic.literal(a)) {
            a = c;
            c = i.args.get(0);
        }
        Inst x = defs.get(a);
        if (x == null || !Arithmetic.literal(c)) return i;
        // Only zext of i1 is guaranteed to produce exactly zero or one.
        if (x.op == ZEXT && (i.op == NE && c.equals("0") || i.op == EQ && c.equals("1"))) {
            aliases.put(i.result, x.args.get(0));
        }
        if (x.args.size() != 2 || !Arithmetic.literal(x.args.get(1))) return i;
        // Java int and unflagged LLVM i32 add/sub/mul all wrap modulo 2^32.
        int l = Integer.parseInt(x.args.get(1)), r = Integer.parseInt(c);
        String y = x.args.get(0);
        if ((i.op == ADD || i.op == SUB) && (x.op == ADD || x.op == SUB)) {
            int sum = (x.op == ADD ? l : -l) + (i.op == ADD ? r : -r);
            return new Inst(i.result, ADD, "i32", y, Integer.toString(sum));
        }
        if (i.op == MUL && x.op == MUL) {
            return new Inst(i.result, MUL, "i32", y, Integer.toString(l * r));
        }
        return i;
    }
}
