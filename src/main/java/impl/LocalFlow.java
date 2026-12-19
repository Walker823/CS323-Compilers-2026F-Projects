package impl;

import java.util.*;
import java.util.regex.*;

// Follow a demand for a private local backwards. At a join, give the
// incoming value a name before inspecting predecessors (loops can cycle).
// The only memory operations on these slots are our direct integer loads
// and stores. Addresses never escape into SPL expressions.
final class LocalFlow {
    private static final Pattern REF = Pattern.compile("%t[0-9]+\\b");
    private static final Pattern EDGE = Pattern.compile("label %([a-zA-Z.0-9]+)");
    private static final class Block {
        final String label;
        final List<Block> incoming = new ArrayList<>();
        final Map<String,String> last = new HashMap<>(), entry = new LinkedHashMap<>();
        Block(String label) { this.label = label; }
    }
    private record Request(Block block, String slot) {}
    private final List<Block> blocks = new ArrayList<>();
    private final Map<String,String> aliases = new HashMap<>();
    private final Deque<Request> pending = new ArrayDeque<>();
    private int next;

    private String demand(Block b, String slot) {
        String name = b.entry.get(slot);
        if (name == null) {
            name = "%t"+next++;
            b.entry.put(slot,name);
            pending.add(new Request(b,slot));
        }
        return name;
    }

    private String resolve(String x) {
        String y = x;
        while (aliases.containsKey(y)) y = aliases.get(y);
        if (!x.equals(y)) aliases.put(x,y);
        return y;
    }

    private String rename(String s) {
        return REF.matcher(s).replaceAll(m -> resolve(m.group()));
    }

    private String outgoing(Block p,String slot) {
        String val = p.last.get(slot);
        return resolve(val != null ? val : demand(p,slot));
    }

    private void link() {
        List<Request> joins = new ArrayList<>();
        while (!pending.isEmpty()) {
            var r = pending.remove();
            var b = r.block();
            for (var p : b.incoming) outgoing(p,r.slot());
            joins.add(r);
        }
        // Fold identical incoming values, also ignoring an unchanged
        // backedge. Every link points to a representative, so no cycles.
        for (int iteration=0; iteration<12; iteration++) {
            boolean changed = false;
            for (var r : joins) {
                var b = r.block();
                String dest = b.entry.get(r.slot()), unique = null;
                if (aliases.containsKey(dest)) continue;
                boolean conflict = false;
                for (var p : b.incoming) {
                    String val = outgoing(p,r.slot());
                    if (val.equals(dest)) continue;
                    if (unique != null && !unique.equals(val)) { conflict=true; break; }
                    unique = val;
                }
                if (!conflict && (unique != null || b.incoming.isEmpty())) {
                    aliases.put(dest,unique == null ? "undef" : unique);
                    changed = true;
                }
            }
            if (!changed) break;
        }
    }

    private void writePhis(StringBuilder text, Block b) {
        b.entry.forEach((slot,name) -> {
            if (aliases.containsKey(name)) return;
            StringJoiner arms = new StringJoiner(", ");
            for (var p : b.incoming)
                arms.add("[ " + outgoing(p,slot) + ", %" + p.label + " ]");
            text.append("  ").append(name).append(" = phi i32 ").append(arms).append('\n');
        });
    }

    String promote(String code, Set<String> slots, int nextName) {
        // With the unoptimized backend, copies on critical edges of short
        // diamonds and guarded exits often spill. Prefer existing stack slots
        // there. Straight loops and nested reductions benefit from promotion.
        if (slots.isEmpty() || !code.contains("  br ") || code.length()>600000
                || code.contains("while.guard.") || (code.contains("if.then.") && !code.contains("recur.call."))
                || code.contains("logic.rhs.")) return code;
        next = nextName;
        String[] lines = code.split("\n");
        Map<String,Block> labels = new HashMap<>();
        Block b = new Block("entry");
        blocks.add(b);
        for (String s : lines) if (s.endsWith(":")) {
            var block = new Block(s.substring(0,s.length()-1));
            labels.put(block.label,block);
            blocks.add(block);
        }
        if ((long)blocks.size()*slots.size()>100000) return code;
        for (int i=0;i<lines.length;i++) {
            String s = lines[i];
            if (s.endsWith(":")) b = labels.get(s.substring(0,s.length()-1));
            else if (s.startsWith("  br ")) {
                Matcher edge = EDGE.matcher(s);
                while (edge.find()) {
                    Block target = labels.get(edge.group(1));
                    if (target == null) return code;
                    target.incoming.add(b);
                }
            } else if (s.startsWith("  store i32 ")) {
                String slot = s.substring(s.lastIndexOf(' ')+1);
                if (!slots.contains(slot)) continue;
                b.last.put(slot,s.substring("  store i32 ".length(),s.indexOf(',')));
                lines[i] = "";
            } else if (s.contains(" = load i32, ptr ")) {
                String slot = s.substring(s.lastIndexOf(' ')+1);
                if (!slots.contains(slot)) continue;
                String value = b.last.get(slot);
                aliases.put(s.substring(2,s.indexOf(" = ")),value == null ? demand(b,slot) : value);
                lines[i] = "";
            }
        }
        link();
        StringBuilder out = new StringBuilder();
        for (String s : lines) {
            if (s.isEmpty()) continue;
            out.append(rename(s)).append('\n');
            if (s.endsWith(":")) writePhis(out,labels.get(s.substring(0,s.length()-1)));
        }
        return LiveCode.retain(out.toString(),Set.of());
    }
}
