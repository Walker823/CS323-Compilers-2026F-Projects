package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Interchange and strip-mine perfect rectangular nests. */
final class Rectangles {
    static void run(IrFunction ir) {
        for (Block inner : List.copyOf(ir.blocks)) {
            Counted col = Counted.find(inner, inner);
            if (col == null) continue;
            Block head = col.entry(), latch = inner.end.edges.get(1);
            if (head == latch || head.end.edges.size() != 1 || !head.body.isEmpty()
                    || !latch.phis.isEmpty() || latch.body.size() != 2) continue;
            Counted row = Counted.find(head, latch);
            if (row == null || row.limit() < 8 || col.limit() < 8) continue;
            if (new ControlFlow(ir).predecessors.get(latch).size() != 1) continue;
            transform(ir, row, col, latch);
        }
    }

    private static void transform(IrFunction ir, Counted row, Counted col, Block latch) {
        Block head = row.body(), inner = col.body();
        Set<String> visible = new HashSet<>(List.of(row.step().result, col.step().result));
        Inst outerSum = null, innerSum = null;
        if (head.phis.size() != inner.phis.size() || head.phis.size() > 2) return;
        if (head.phis.size() == 2) {
            outerSum = head.phis.get(0) == row.index() ? head.phis.get(1) : head.phis.get(0);
            innerSum = inner.phis.get(0) == col.index() ? inner.phis.get(1) : inner.phis.get(0);
            if (!outerSum.type.equals("i32") || !innerSum.type.equals("i32")) return;
            String sum = outerSum.args.get(outerSum.edges.indexOf(latch));
            if (!innerSum.args.get(innerSum.edges.indexOf(head)).equals(outerSum.result)
                    || !innerSum.args.get(innerSum.edges.indexOf(inner)).equals(sum)) return;
            int adds = 0;
            for (Inst i : inner.body) {
                if (i.args.contains(sum) || i.args.contains(outerSum.result)) return;
                if (i.args.contains(innerSum.result)) {
                    if (!sum.equals(i.result) || i.op != ADD || Collections.frequency(i.args, innerSum.result) != 1) return;
                    adds++;
                }
            }
            if (adds != 1) return;
            visible.add(sum);
        }
        if (!Counted.privateResults(ir, Set.of(head, inner, latch), visible)) return;
        // Every reference to an object must have the same injective two-index mapping.
        Set<String> slots = Counted.roots(ir);
        Map<String, Inst> paths = new HashMap<>();
        Map<String, Boolean> layout = new HashMap<>();
        int strided = 0, contiguous = 0;
        String x = row.index().result, y = col.index().result;
        for (Inst i : inner.body) {
            if (!Counted.plain(i) || i.args.contains(col.step().result) && i != col.test()) return;
            if (i.op == GEP) paths.put(i.result, i);
            if (i.op != LOAD && i.op != STORE) continue;
            Inst cell = paths.get(i.args.get(i.op == LOAD ? 0 : 1));
            if (cell == null) return;
            Inst line = paths.get(cell.args.get(0));
            if (line == null) return;
            String base = line.args.get(0);
            if (!base.startsWith("@") && !slots.contains(base)) return;
            boolean transposed = line.args.get(1).equals(y) && cell.args.get(1).equals(x);
            if (!transposed && !(line.args.get(1).equals(x) && cell.args.get(1).equals(y))) return;
            if (!Counted.fits(line, transposed ? col.limit() : row.limit())
                    || !Counted.fits(cell, transposed ? row.limit() : col.limit())) return;
            Boolean prior = layout.put(base, transposed);
            if (prior != null && prior != transposed) return;
            if (transposed) strided++; else contiguous++;
        }
        if (strided == 0) return;
        if (strided > contiguous) {
            for (Inst i : inner.body) {
                if (i != col.step()) i.args.replaceAll(a -> a.equals(x) ? y : a.equals(y) ? x : a);
            }
            row.test().args.set(1, Integer.toString(col.limit()));
            col.test().args.set(1, Integer.toString(row.limit()));
        } else if (strided != contiguous || col.limit() < 128 || col.limit() % 32 != 0
                || (long) row.limit() * col.limit() < 65536) return;
        // Both indices still have their original final values on exit.
        for (Block b : ir.blocks) {
            if (b == head || b == inner || b == latch) continue;
            for (var list : List.of(b.phis, b.body, List.of(b.end))) for (Inst i : list) {
                Collections.replaceAll(i.args, row.step().result, Integer.toString(row.limit()));
                Collections.replaceAll(i.args, col.step().result, Integer.toString(col.limit()));
            }
        }
        if (strided == contiguous) tile(ir, row, col, outerSum, latch);
    }

    private static void tile(IrFunction ir, Counted row, Counted col, Inst sum, Block latch) {
        Block head = row.body(), inner = col.body(), pre = row.entry();
        Block tile = new Block(head.name + ".tile"), end = new Block(head.name + ".tile.end");
        Block exit = latch.end.edges.set(1, end);
        Collections.replaceAll(pre.end.edges, head, tile);
        for (Inst p : head.phis) Collections.replaceAll(p.edges, pre, tile);
        for (Inst p : exit.phis) Collections.replaceAll(p.edges, latch, end);
        Inst base = new Inst(ir.temp(), PHI, "i32");
        Inst step = new Inst(ir.temp(), ADD, "i32", base.result, "32");
        base.incoming(pre, "0");
        base.incoming(end, step.result);
        tile.phis.add(base);
        if (sum != null) {
            Inst acc = new Inst(ir.temp(), PHI, "i32");
            acc.incoming(pre, sum.args.set(sum.edges.indexOf(tile), acc.result));
            acc.incoming(end, sum.args.get(sum.edges.indexOf(latch)));
            tile.phis.add(acc);
        }
        tile.end = Inst.jump(head);
        Inst j = new Inst(ir.temp(), ADD, "i32", base.result, col.index().result);
        for (Inst i : inner.body) if (i != col.step()) Collections.replaceAll(i.args, col.index().result, j.result);
        inner.body.add(0, j);
        col.test().args.set(1, "32");
        Inst test = new Inst(ir.temp(), SLT, "i32", step.result, Integer.toString(col.limit()));
        end.body.addAll(List.of(step, test));
        end.end = new Inst(null, BR, null, test.result);
        end.end.edges.addAll(List.of(tile, exit));
        ir.blocks.add(ir.blocks.indexOf(head), tile);
        ir.blocks.add(ir.blocks.indexOf(latch) + 1, end);
    }
}
