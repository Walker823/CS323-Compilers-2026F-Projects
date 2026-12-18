package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Value numbering for pure scalar expressions across branches and joins. */
final class GlobalValues {
    private record Key(Op op, String type, List<Integer> args) {}
    private final Map<String, Integer> numbers = new HashMap<>();
    private final Map<Key, Integer> classes = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final Map<Integer, String> available = new HashMap<>();
    private int next;

    static boolean run(IrFunction ir) {
        return ir.blocks.size() > 1 && new GlobalValues().visit(ir);
    }

    private int number(String v) {
        return numbers.computeIfAbsent(v, k -> next++);
    }

    private boolean visit(IrFunction ir) {
        ControlFlow cfg = new ControlFlow(ir);
        // Number congruent instructions even when neither definition dominates the other.
        for (Block b : ir.blocks) {
            for (Inst i : b.body) {
                if (i.result == null || !switch (i.op) {
                    case ADD, SUB, MUL, SDIV, SREM, EQ, NE, SLT, SLE, SGT, SGE, ZEXT -> true;
                    default -> false;
                }) continue;
                List<Integer> args = new ArrayList<>();
                for (String v : i.args) args.add(number(v));
                if (i.op == ADD || i.op == MUL || i.op == EQ || i.op == NE) Collections.sort(args);
                numbers.put(i.result, classes.computeIfAbsent(new Key(i.op, i.type, args), k -> next++));
            }
        }
        // A join with congruent inputs is a new available representative. Never
        // equate unresolved loop-carried phis with their initial input.
        for (Block b : ir.blocks) {
            for (Inst p : b.phis) {
                if (p.args.size() < 2 || !p.type.equals("i32")) continue;
                Integer n = numbers.get(p.args.get(0));
                if (n != null && p.args.stream().allMatch(v -> n.equals(numbers.get(v)))) numbers.put(p.result, n);
            }
        }
        record Visit(Block b, List<Integer> undo) {}
        Deque<Visit> stack = new ArrayDeque<>();
        stack.push(new Visit(ir.entry, null));
        while (!stack.isEmpty()) {
            Visit v = stack.pop();
            if (v.undo != null) {
                v.undo.forEach(available::remove);
                continue;
            }
            List<Integer> undo = new ArrayList<>();
            for (Inst p : v.b.phis) recordValue(p, undo);
            for (Inst i : v.b.body) recordValue(i, undo);
            stack.push(new Visit(v.b, undo));
            for (Block child : cfg.children.get(v.b)) stack.push(new Visit(child, null));
        }
        return ir.substitute(aliases);
    }

    private void recordValue(Inst i, List<Integer> undo) {
        Integer n = numbers.get(i.result);
        if (n == null) return;
        String old = available.putIfAbsent(n, i.result);
        if (old == null) undo.add(n);
        else aliases.put(i.result, old);
    }
}
