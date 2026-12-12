package impl;

import impl.IrFunction.*;
import java.util.*;

/** Sparse conditional constant propagation. Only executable edges contribute to phi values. */
final class ConstantPropagation {
    // Bottom is null, constants are decimal literals, top represents any run-time value.
    private static final String VARYING = "*";
    private record Edge(Block from, Block to) {}
    private final Map<String, String> values = new HashMap<>();
    private final Map<String, List<Inst>> users = new HashMap<>();
    private final Map<Inst, Block> owner = new HashMap<>();
    private final Set<Block> reached = new HashSet<>();
    private final Set<Edge> edges = new HashSet<>();
    private final Deque<Inst> work = new ArrayDeque<>();

    boolean run(IrFunction ir) {
        for (Block b : ir.blocks) {
            b.phis.forEach(i -> owner.put(i, b));
            b.body.forEach(i -> owner.put(i, b));
            owner.put(b.end, b);
        }
        ir.forEach(i -> {
            for (String arg : i.args) {
                if (arg.startsWith("%t")) users.computeIfAbsent(arg, k -> new ArrayList<>()).add(i);
            }
        });
        activate(null, ir.entry);
        while (!work.isEmpty()) {
            Inst inst = work.pop();
            Block b = owner.get(inst);
            if (!reached.contains(b)) continue;
            if (inst.op == Op.BR) {
                if (inst.args.isEmpty()) activate(b, inst.edges.get(0));
                else {
                    String cond = value(inst.args.get(0));
                    if (cond == null) continue;
                    if (!cond.equals("0")) activate(b, inst.edges.get(0));
                    if (!cond.equals("1")) activate(b, inst.edges.get(1));
                }
            } else if (inst.result != null) {
                String old = values.get(inst.result);
                if (VARYING.equals(old)) continue;
                String result = join(old, evaluate(inst, b));
                if (!Objects.equals(result, old)) {
                    values.put(inst.result, result);
                    work.addAll(users.getOrDefault(inst.result, List.of()));
                }
            }
        }
        values.values().removeIf(VARYING::equals);
        return ir.substitute(values);
    }

    private void activate(Block from, Block to) {
        if (!edges.add(new Edge(from, to))) return;
        work.addAll(to.phis);
        if (reached.add(to)) {
            work.addAll(to.body);
            work.add(to.end);
        }
    }

    private String value(String arg) {
        if (Arithmetic.literal(arg)) return arg;
        return arg.startsWith("%t") ? values.get(arg) : VARYING;
    }

    private static String join(String x, String y) {
        if (x == null) return y;
        if (y == null || x.equals(y)) return x;
        return VARYING;
    }

    private String evaluate(Inst inst, Block block) {
        if (inst.op == Op.PHI) {
            String result = null;
            for (int i = 0; i < inst.edges.size(); i++) {
                if (edges.contains(new Edge(inst.edges.get(i), block))) {
                    result = join(result, value(inst.args.get(i)));
                }
            }
            return result;
        }
        switch (inst.op) {
            case LOAD, CALL, ALLOCA, GEP -> { return VARYING; }
            default -> {
                List<String> args = new ArrayList<>();
                for (String arg : inst.args) {
                    String operand = value(arg);
                    if (operand == null || operand.equals(VARYING)) return operand;
                    args.add(operand);
                }
                String result = Arithmetic.fold(inst.op, args);
                return result == null ? VARYING : result;
            }
        }
    }
}
