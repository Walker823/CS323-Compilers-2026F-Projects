package impl;

import impl.IrFunction.*;
import java.util.*;
import static impl.IrFunction.Op.*;

/** Turn direct tail calls with scalar arguments into edges to a fresh loop header. */
final class TailCalls {
    static void run(IrFunction ir, IRGenerator.Function fn) {
        if (fn.parameters().stream().anyMatch(p -> p.type() != IrType.Int.INT)) return;
        // A fresh activation must not reuse any addressable local storage.
        if (ir.entry.body.stream().anyMatch(i -> i.op == ALLOCA)) return;
        List<Block> tails = new ArrayList<>();
        for (Block b : ir.blocks) {
            if (b.end.op != RET || b.body.isEmpty() || b == ir.entry) continue;
            Inst last = b.body.get(b.body.size() - 1);
            if (last.op == CALL && last.callee == fn && b.end.args.get(0).equals(last.result)) tails.add(b);
        }
        if (tails.isEmpty()) return;
        Block header = new Block("tail.loop");
        Map<String, String> args = new HashMap<>();
        for (int n = 0; n < fn.parameters().size(); n++) {
            Inst p = new Inst(ir.temp(), PHI, "i32");
            p.incoming(ir.entry, "%arg" + n);
            header.phis.add(p);
            args.put("%arg" + n, p.result);
        }
        // Rename the original body before inserting the initial incoming values.
        ir.forEach(i -> {
            i.args.replaceAll(v -> args.getOrDefault(v, v));
            if (i.op == PHI) Collections.replaceAll(i.edges, ir.entry, header);
        });
        header.body.addAll(ir.entry.body);
        ir.entry.body.clear();
        header.end = ir.entry.end;
        ir.entry.end = Inst.jump(header);
        ir.blocks.add(1, header);
        for (Block b : tails) {
            Inst call = b.body.remove(b.body.size() - 1);
            for (int n = 0; n < call.args.size(); n++) header.phis.get(n).incoming(b, call.args.get(n));
            b.end = Inst.jump(header);
        }
    }
}
