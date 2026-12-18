package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Adjacent loops and independent statement groups over direct one-dimensional subscripts. */
final class ParallelLoops {
    private static boolean aligned(Counted loop, Set<String> slots) {
        Set<String> cells = new HashSet<>();
        for (Inst i : loop.body().body) {
            if (!Counted.plain(i)) return false;
            if (i.op == GEP) {
                String root = i.args.get(0);
                if (!Counted.fits(i, loop.limit()) || !(root.startsWith("@") || slots.contains(root))
                        || !i.args.get(1).equals(loop.index().result)) return false;
                cells.add(i.result);
            }
            if (i.op == LOAD && !cells.contains(i.args.get(0))) return false;
            if (i.op == STORE && !cells.contains(i.args.get(1))) return false;
        }
        return !cells.isEmpty();
    }

    static void fuse(IrFunction ir) {
        Set<String> slots = Counted.roots(ir);
        for (Block a : List.copyOf(ir.blocks)) {
            Counted first = Counted.find(a, a);
            if (first == null || a.phis.size() != 1) continue;
            Block b = a.end.edges.get(1);
            Counted second = Counted.find(b, b);
            if (second == null || second.entry() != a || first.limit() != second.limit()
                    || a.body.size() + b.body.size() > 32 || b.end.edges.get(1) == a) continue;
            if (!aligned(first, slots) || !aligned(second, slots)) continue;
            // A's scalar results must not feed B. Array dependences at the
            // same index keep their original order, including read-before-write.
            if (!Counted.privateResults(ir, Set.of(a), Set.of())) continue;
            Block pre = first.entry();
            Collections.replaceAll(pre.end.edges, a, b);
            for (Inst p : b.phis) Collections.replaceAll(p.edges, a, pre);
            List<Inst> prefix = new ArrayList<>();
            for (Inst i : a.body) {
                if (i == first.test()) continue;
                Collections.replaceAll(i.args, first.index().result, second.index().result);
                prefix.add(i);
            }
            b.body.addAll(0, prefix);
            ir.blocks.remove(a);
        }
    }

    static void split(IrFunction ir) {
        Set<String> slots = Counted.roots(ir);
        for (Block b : List.copyOf(ir.blocks)) {
            Counted loop = Counted.find(b, b);
            if (loop == null || loop.limit() < 8192 || b.phis.size() != 1 || !aligned(loop, slots)) continue;
            List<Inst> writes = b.body.stream().filter(i -> i.op == STORE).toList();
            // Splitting small or compute-heavy loops rarely repays the second traversal.
            if (writes.size() < 4 || writes.size() > 6
                    || b.body.stream().anyMatch(i -> i.op == SDIV || i.op == SREM || i.op == MUL)
                    || !Counted.privateResults(ir, Set.of(b), Set.of(loop.step().result))) continue;
            Set<Inst> first = new HashSet<>(writes.subList(0, writes.size() / 2));
            Set<Inst> second = new HashSet<>(writes.subList(writes.size() / 2, writes.size()));
            Set<String> roots = slice(b, first, loop);
            if (!Collections.disjoint(roots, slice(b, second, loop))) continue;
            Block pre = loop.entry();
            Block prefix = new Block(b.name + ".part");
            Collections.replaceAll(pre.end.edges, b, prefix);
            Collections.replaceAll(loop.index().edges, pre, prefix);
            Inst index = new Inst(ir.temp(), PHI, "i32");
            prefix.phis.add(index);
            Map<String, String> values = new HashMap<>();
            values.put(loop.index().result, index.result);
            for (Inst i : b.body) {
                if (!first.contains(i)) continue;
                Inst copy = new Inst(i.result == null ? null : ir.temp(), i.op, i.type);
                for (String arg : i.args) copy.args.add(values.getOrDefault(arg, arg));
                if (i.result != null) values.put(i.result, copy.result);
                prefix.body.add(copy);
            }
            index.incoming(pre, "0");
            index.incoming(prefix, values.get(loop.step().result));
            prefix.end = new Inst(null, BR, null, values.get(loop.test().result));
            prefix.end.edges.addAll(List.of(prefix, b));
            b.body.removeIf(i -> !second.contains(i));
            ir.blocks.add(ir.blocks.indexOf(b), prefix);
        }
    }

    private static Set<String> slice(Block b, Set<Inst> group, Counted loop) {
        Set<String> roots = new HashSet<>(), needed = new HashSet<>();
        group.add(loop.test());
        for (int n = b.body.size() - 1; n >= 0; n--) {
            Inst i = b.body.get(n);
            if (!group.contains(i) && !needed.contains(i.result)) continue;
            group.add(i);
            needed.addAll(i.args);
            if (i.op == GEP) roots.add(i.args.get(0));
        }
        return roots;
    }
}
