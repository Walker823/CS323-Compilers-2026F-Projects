package impl;

import impl.IrFunction.*;
import java.util.*;

/** A snapshot of the reachable CFG and its dominance information. */
final class ControlFlow {
    final Map<Block, Set<Block>> predecessors;
    final Map<Block, List<Block>> children = new HashMap<>();
    final Map<Block, Set<Block>> frontier = new HashMap<>();
    private final Map<Block, Integer> index = new HashMap<>();
    private final Map<Block, Block> idom = new HashMap<>();

    private static List<Block> reversePostorder(Block entry) {
        List<Block> order = new ArrayList<>();
        Set<Block> seen = new HashSet<>();
        Set<Block> finished = new HashSet<>();
        Deque<Block> stack = new ArrayDeque<>();
        stack.push(entry);
        while (!stack.isEmpty()) {
            Block block = stack.peek();
            if (seen.add(block)) {
                for (Block next : block.end.edges) {
                    if (!seen.contains(next)) stack.push(next);
                }
            } else {
                stack.pop();
                if (finished.add(block)) order.add(block);
            }
        }
        Collections.reverse(order);
        return order;
    }

    private static Map<Block, Set<Block>> predecessors(List<Block> blocks) {
        Map<Block, Set<Block>> pred = new HashMap<>();
        for (Block b : blocks) pred.put(b, new LinkedHashSet<>());
        for (Block b : blocks) {
            for (Block next : b.end.edges) pred.get(next).add(b);
        }
        return pred;
    }

    ControlFlow(IrFunction ir) {
        List<Block> order = reversePostorder(ir.entry);
        predecessors = predecessors(order);
        for (Block b : order) {
            index.put(b, index.size());
            children.put(b, new ArrayList<>());
            frontier.put(b, new LinkedHashSet<>());
        }
        idom.put(ir.entry, ir.entry);
        boolean changed;
        do {
            changed = false;
            for (Block b : order) {
                if (b == ir.entry) continue;
                Block parent = null;
                for (Block p : predecessors.get(b)) {
                    if (idom.containsKey(p)) parent = parent == null ? p : intersect(parent, p);
                }
                if (idom.put(b, parent) != parent) changed = true;
            }
        } while (changed);
        for (Block b : order) {
            if (b != ir.entry) children.get(idom.get(b)).add(b);
            if (predecessors.get(b).size() < 2) continue;
            for (Block p : predecessors.get(b)) {
                for (Block runner = p; runner != idom.get(b); runner = idom.get(runner)) {
                    frontier.get(runner).add(b);
                }
            }
        }
    }

    private Block intersect(Block a, Block b) {
        while (a != b) {
            if (index.get(a) > index.get(b)) a = idom.get(a);
            else b = idom.get(b);
        }
        return a;
    }

    static boolean simplify(IrFunction ir) {
        boolean changed = false;
        for (Block block : ir.blocks) {
            Inst br = block.end;
            if (br.op == Op.BR && !br.args.isEmpty() && Arithmetic.literal(br.args.get(0))) {
                block.end = Inst.jump(br.edges.get(br.args.get(0).equals("0") ? 1 : 0));
                changed = true;
            }
        }
        Map<Block, Set<Block>> pred = predecessors(reversePostorder(ir.entry));
        changed |= ir.blocks.removeIf(b -> !pred.containsKey(b));
        for (Block b : ir.blocks) {
            for (Inst phi : b.phis) {
                for (int i = phi.edges.size() - 1; i >= 0; i--) {
                    if (!pred.get(b).contains(phi.edges.get(i))) {
                        phi.edges.remove(i);
                        phi.args.remove(i);
                    }
                }
            }
        }
        changed |= simplifyPhis(ir);
        // Bypass empty trampolines only when no parallel edge would be introduced.
        for (Block b : ir.blocks) {
            if (b == ir.entry || !b.body.isEmpty() || !b.phis.isEmpty() || b.end.edges.size() != 1) continue;
            Block dest = b.end.edges.get(0);
            if (b == dest || !Collections.disjoint(pred.get(b), pred.get(dest))) continue;
            for (Inst phi : dest.phis) {
                int pos = phi.edges.indexOf(b);
                phi.edges.remove(pos);
                String value = phi.args.remove(pos);
                for (Block p : pred.get(b)) phi.incoming(p, value);
            }
            for (Block p : pred.get(b)) Collections.replaceAll(p.end.edges, b, dest);
            pred.get(dest).remove(b);
            pred.get(dest).addAll(pred.remove(b));
            changed = true;
        }
        // Fuse straight-line chains and rename the predecessor on outgoing phi edges.
        for (Block b : ir.blocks) {
            if (!pred.containsKey(b)) continue;
            while (b.end.edges.size() == 1) {
                Block next = b.end.edges.get(0);
                if (next == b || !next.phis.isEmpty() || pred.get(next).size() != 1) break;
                b.body.addAll(next.body);
                b.end = next.end;
                pred.remove(next);
                for (Block dest : b.end.edges) {
                    pred.get(dest).remove(next);
                    pred.get(dest).add(b);
                    for (Inst phi : dest.phis) Collections.replaceAll(phi.edges, next, b);
                }
                changed = true;
            }
        }
        ir.blocks.removeIf(b -> !pred.containsKey(b));
        return changed;
    }

    // A self-loop with one outside predecessor has a single place to compute invariant values.
    static void hoistSingleBlockInvariants(IrFunction ir) {
        Map<Block, Set<Block>> pred = predecessors(ir.blocks);
        for (Block loop : ir.blocks) {
            Set<Block> incoming = pred.get(loop);
            if (incoming.size() != 2 || !incoming.contains(loop)) continue;
            Block outside = incoming.stream().filter(b -> b != loop).findFirst().orElseThrow();
            Set<String> local = new HashSet<>();
            loop.phis.forEach(phi -> local.add(phi.result));
            for (Iterator<Inst> it = loop.body.iterator(); it.hasNext();) {
                Inst inst = it.next();
                // The outside block may skip the loop, so every moved instruction must be safe there.
                boolean safe = switch (inst.op) {
                    case GEP, ADD, SUB, MUL -> true;
                    case SDIV, SREM -> {
                        String divisor = inst.args.get(1);
                        yield Arithmetic.literal(divisor) && !divisor.equals("0") && !divisor.equals("-1");
                    }
                    default -> false;
                };
                if (safe && Collections.disjoint(local, inst.args)) {
                    outside.body.add(inst);
                    it.remove();
                } else if (inst.result != null) {
                    local.add(inst.result);
                }
            }
        }
    }

    // After CFG simplification a branch choosing two existing values has one
    // direct edge to the join and one edge through an empty block.
    static void selectValues(IrFunction ir) {
        Map<Block, Set<Block>> pred = predecessors(ir.blocks);
        boolean changed = false;
        for (Block b : ir.blocks) {
            if (b.end.edges.size() != 2) continue;
            for (int side = 0; side < 2; side++) {
                Block via = b.end.edges.get(side);
                Block join = b.end.edges.get(1 - side);
                if (via == b || join == b || via == join || !via.body.isEmpty() || !via.phis.isEmpty()
                        || via.end.edges.size() != 1 || via.end.edges.get(0) != join
                        || pred.get(via).size() != 1 || pred.get(join).size() != 2
                        || join.phis.isEmpty() || join.phis.stream().anyMatch(p -> !p.type.equals("i32"))) continue;
                for (Inst phi : join.phis) {
                    int yes = phi.edges.indexOf(side == 0 ? via : b);
                    b.body.add(new Inst(phi.result, Op.SELECT, "i32", b.end.args.get(0),
                            phi.args.get(yes), phi.args.get(1 - yes)));
                }
                join.phis.clear();
                b.end = Inst.jump(join);
                changed = true;
                break;
            }
        }
        if (changed) simplify(ir);
    }

    // A shared epilogue avoids duplicating stack teardown on recursive return paths.
    static void shareRecursiveExit(IrFunction ir, IRGenerator.Function function) {
        List<Block> returns = new ArrayList<>();
        boolean recursive = false;
        for (Block b : ir.blocks) {
            if (b.end.op == Op.RET) returns.add(b);
            for (Inst i : b.body) {
                if (i.op == Op.CALL && i.callee == function) recursive = true;
            }
        }
        if (!recursive || returns.size() < 2) return;
        Block exit = new Block("return");
        Inst result = new Inst(ir.temp(), Op.PHI, function.returnType().llvm());
        for (Block b : returns) {
            result.incoming(b, b.end.args.get(0));
            b.end = Inst.jump(exit);
        }
        exit.phis.add(result);
        exit.terminate(new Inst(null, Op.RET, result.type, result.result));
        ir.blocks.add(exit);
    }

    private static boolean simplifyPhis(IrFunction ir) {
        Map<String, String> aliases = new HashMap<>();
        for (Block b : ir.blocks) {
            for (Inst phi : b.phis) {
                String same = null;
                for (String arg : phi.args) {
                    String value = IrFunction.resolve(aliases, arg);
                    if (value.equals(phi.result)) continue;
                    if (same != null && !same.equals(value)) {
                        same = null;
                        break;
                    }
                    same = value;
                }
                if (same != null) aliases.put(phi.result, same);
            }
        }
        return ir.substitute(aliases);
    }
}
