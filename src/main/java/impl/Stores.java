package impl;

import java.util.*;
import impl.IrFunction.*;
import static impl.IrFunction.Op.*;

final class Stores {
    // Only sibling constant indices within the very same aggregate are disjoint.
    static void invalidate(Map<String, String> memory, String ptr, Map<String, Inst> paths) {
        Inst written = paths.get(ptr);
        if (written == null) {
            memory.clear();
            return;
        }
        memory.keySet().removeIf(key -> {
            Inst prior = paths.get(key);
            return prior == null || !prior.type.equals(written.type)
                    || !prior.args.get(0).equals(written.args.get(0))
                    || prior.args.get(1).equals(written.args.get(1));
        });
    }

    // Retain a single exact address, so an intervening access through any alias
    // invalidates the previous candidate. A load also observes any pending store.
    static boolean local(IrFunction ir) {
        boolean changed = false;
        for (Block b : ir.blocks) {
            String address = null, value = null;
            Inst pending = null;
            Set<Inst> drop = new HashSet<>();
            for (Inst i : b.body) {
                if (i.op == STORE && i.type.equals("i32")) {
                    String ptr = i.args.get(1);
                    if (ptr.equals(address)) {
                        if (i.args.get(0).equals(value)) {
                            drop.add(i);
                            continue;
                        }
                        if (pending != null) drop.add(pending);
                    }
                    pending = i;
                    address = ptr;
                    value = i.args.get(0);
                } else if (i.op == LOAD && i.type.equals("i32")) {
                    address = i.args.get(0);
                    value = i.result;
                    pending = null;
                } else if (i.op == CALL || i.op == STORE || i.op == LOAD || i.op == SDIV || i.op == SREM) {
                    pending = null;
                    address = null;
                }
            }
            if (!drop.isEmpty()) changed |= b.body.removeAll(drop);
        }
        return changed;
    }

    // An alloca belongs to one function. A global is shared by every definition,
    // including functions generated after the last store we have seen.
    private record ObjectKey(IrFunction owner, String root) {}

    static void removeWriteOnly(List<FunctionGenerator.Definition> functions) {
        Set<ObjectKey> observed = new HashSet<>();
        Map<Inst, ObjectKey> stores = new IdentityHashMap<>();
        for (var definition : functions) {
            IrFunction ir = definition.body();
            Map<String, String> base = new HashMap<>();
            Set<String> slots = new HashSet<>();
            ir.forEach(i -> {
                if (i.op == GEP) base.put(i.result, i.args.get(0));
                if (i.op == ALLOCA) slots.add(i.result);
            });
            ir.forEach(i -> {
                if (i.op == GEP) return;
                for (int n = 0; n < i.args.size(); n++) {
                    String arg = i.args.get(n);
                    if (Arithmetic.literal(arg)) continue;
                    String root = IrFunction.resolve(base, arg);
                    // Unknown pointers, including array parameters, are never candidates.
                    boolean global = root.startsWith("@");
                    if (!global && !slots.contains(root)) continue;
                    ObjectKey key = new ObjectKey(global ? null : ir, root);
                    if (i.op == STORE && n == 1) stores.put(i, key);
                    else observed.add(key); // Includes passing any subobject to a call.
                }
            });
        }
        for (var definition : functions) {
            IrFunction ir = definition.body();
            boolean changed = false;
            for (Block b : ir.blocks) {
                changed |= b.body.removeIf(i -> stores.containsKey(i) && !observed.contains(stores.get(i)));
            }
            if (changed) Optimizer.removeDeadCode(ir);
        }
    }
}
