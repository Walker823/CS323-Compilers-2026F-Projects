package impl;

import impl.IrFunction.*;
import java.util.*;

final class Optimizer {
    static void run(IrFunction ir, IRGenerator.Function function) {
        Arithmetic.simplify(ir);
        ControlFlow.simplify(ir);
        new Mem2Reg().run(ir);
        for (int round = 0; round < 5; round++) {
            boolean changed = new ConstantPropagation().run(ir);
            changed |= Arithmetic.simplify(ir);
            changed |= ControlFlow.simplify(ir);
            changed |= eliminateCommonExpressions(ir);
            changed |= removeDeadCode(ir);
            if (!changed) break;
        }
        // Lower after propagation so that constants flowing through variables qualify too.
        ControlFlow.hoistSingleBlockInvariants(ir);
        Arithmetic.lower(ir);
        eliminateCommonExpressions(ir);
        removeDeadCode(ir);
        ControlFlow.simplify(ir);
        ControlFlow.selectValues(ir);
        ControlFlow.shareRecursiveExit(ir, function);
    }

    private record Expression(Op op, String type, String a, String b, Block local) {
        static Expression of(Inst i, Block block) {
            String a = i.args.get(0);
            String b = i.args.size() > 1 ? i.args.get(1) : null;
            boolean commutative = switch (i.op) {
                case ADD, MUL, EQ, NE, AND -> true;
                default -> false;
            };
            // Keep GEP local so -O0 can fold it into the addressing mode instead of
            // spilling a pointer to the stack between blocks.
            Block local = i.op == Op.GEP ? block : null;
            return commutative && a.compareTo(b) > 0
                    ? new Expression(i.op, i.type, b, a, local) : new Expression(i.op, i.type, a, b, local);
        }
    }

    private static boolean eliminateCommonExpressions(IrFunction ir) {
        ControlFlow cfg = new ControlFlow(ir);
        Map<Expression, String> available = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        record Frame(Block block, List<Expression> undo) {}
        Deque<Frame> stack = new ArrayDeque<>();
        stack.push(new Frame(ir.entry, null));
        while (!stack.isEmpty()) {
            Frame frame = stack.pop();
            if (frame.undo != null) {
                frame.undo.forEach(available::remove);
                continue;
            }
            Block b = frame.block;
            List<Expression> undo = new ArrayList<>();
            Map<String, String> memory = new HashMap<>();
            for (Inst i : b.body) {
                i.args.replaceAll(v -> IrFunction.resolve(aliases, v));
                // Reuse i32 values only inside this block. Any store can alias any
                // previously seen pointer, including through a different array parameter.
                switch (i.op) {
                    case CALL -> {
                        memory.clear();
                        continue;
                    }
                    case STORE -> {
                        memory.clear();
                        if (i.type.equals("i32")) memory.put(i.args.get(1), i.args.get(0));
                        continue;
                    }
                    case LOAD -> {
                        if (i.type.equals("i32")) {
                            String known = memory.putIfAbsent(i.args.get(0), i.result);
                            if (known != null) aliases.put(i.result, known);
                        }
                        continue;
                    }
                    case ALLOCA, POW -> { continue; }
                    default -> {}
                }
                Expression key = Expression.of(i, b);
                String previous = available.putIfAbsent(key, i.result);
                if (previous == null) undo.add(key);
                else aliases.put(i.result, previous);
            }
            stack.push(new Frame(b, undo));
            for (Block child : cfg.children.get(b)) stack.push(new Frame(child, null));
        }
        return ir.substitute(aliases);
    }

    private static boolean removeDeadCode(IrFunction ir) {
        Map<String, Inst> defs = new HashMap<>();
        Deque<Inst> work = new ArrayDeque<>();
        Set<Inst> live = new HashSet<>();
        ir.forEach(i -> {
            if (i.result != null) defs.put(i.result, i);
            // Preserve calls, stores, terminators and potentially trapping operations.
            if (i.result == null || i.op == Op.CALL || i.op == Op.SDIV || i.op == Op.SREM) work.push(i);
        });
        while (!work.isEmpty()) {
            Inst i = work.pop();
            if (!live.add(i)) continue;
            for (String arg : i.args) {
                Inst def = defs.get(arg);
                if (def != null) work.push(def);
            }
        }
        boolean changed = false;
        for (Block b : ir.blocks) {
            changed |= b.phis.removeIf(i -> !live.contains(i));
            changed |= b.body.removeIf(i -> !live.contains(i));
        }
        return changed;
    }
}
