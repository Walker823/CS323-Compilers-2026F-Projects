package impl;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Only consume our own emitter's one-instruction-per-line output. Each local
// integer slot is private, so its stores matter only if a live load uses it.
// All other stores and all calls remain observable, even with unused results.
final class LiveCode {
    private static final Pattern TEMP = Pattern.compile("%t[0-9]+");
    private static final Pattern PTR = Pattern.compile("ptr (%t[0-9]+|@spl[.][A-Za-z_0-9]+)");

    // SPL cannot store or return pointers. Follow every GEP back to its
    // allocation, including row/field pointers. A load or a call receiving
    // any such pointer conservatively exposes the entire array.
    static String removeWriteOnlyArrays(String module) {
        String[] lines = module.split("\n");
        Map<String,String> roots = new HashMap<>();
        Set<String> arrays = new HashSet<>();
        Set<String> exposed = new HashSet<>();
        Map<Integer,String> stores = new HashMap<>();
        String function = "";
        for (int i=0; i<lines.length; ++i) {
            String s = lines[i];
            if (s.startsWith("@spl.") && s.contains(" = dso_local global ["))
                arrays.add(s.substring(0, s.indexOf(" = ")));
            if (s.startsWith("define ")) {
                function = i + "/";
                roots.clear();
            }
            if (s.startsWith("  %t") && s.contains(" = alloca [")) {
                String slot = s.substring(2, s.indexOf(" = "));
                roots.put(slot, function + slot);
            }
            if (!s.contains("ptr ")) continue;
            Matcher m = PTR.matcher(s);
            while (m.find()) {
                String p = m.group(1);
                String root = arrays.contains(p) ? p : roots.get(p);
                if (root == null) continue;
                if (s.contains(" = getelementptr ")) {
                    roots.put(s.substring(2, s.indexOf(" = ")), root);
                } else if (s.startsWith("  store i32 ")) {
                    stores.put(i, root);
                } else exposed.add(root);
            }
        }
        boolean removed = false;
        for (var e : stores.entrySet()) {
            if (!exposed.contains(e.getValue())) {
                lines[e.getKey()] = "";
                removed = true;
            }
        }
        if (!removed) return module;
        // Repeat scalar DCE per function. Temporary names are function-local.
        StringBuilder out = new StringBuilder(), body = new StringBuilder();
        boolean inside = false;
        for (String line : lines) {
            if (line.equals("}")) {
                out.append(retain(body.toString(), Set.of()));
                body.setLength(0);
                inside = false;
            }
            if (!inside) out.append(line).append('\n');
            else if (!line.isEmpty()) body.append(line).append('\n');
            if (line.startsWith("define ")) inside = true;
        }
        return out.toString();
    }

    static String retain(String code, Set<String> slots) {
        String[] lines = code.split("\n");
        Map<String, List<Integer>> definitions = new HashMap<>();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        boolean[] live = new boolean[lines.length];
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("  %t") && !line.contains(" = call ")) {
                String result = line.substring(2, line.indexOf(" = "));
                definitions.computeIfAbsent(result, k -> new ArrayList<>()).add(i);
            } else if (line.startsWith("  store i32 ") && slots.contains(destination(line))) {
                definitions.computeIfAbsent(destination(line), k -> new ArrayList<>()).add(i);
            } else {
                work.add(i);
            }
        }
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (live[i]) continue;
            live[i] = true;
            Matcher operands = TEMP.matcher(lines[i]);
            while (operands.find()) {
                List<Integer> required = definitions.remove(operands.group());
                if (required != null) work.addAll(required);
            }
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; ++i)
            if (live[i]) out.append(lines[i]).append('\n');
        return out.toString();
    }

    private static String destination(String store) {
        return store.substring(store.lastIndexOf(' ') + 1);
    }
}
