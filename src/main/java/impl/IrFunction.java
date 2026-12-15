package impl;

import java.util.*;
import java.util.function.UnaryOperator;

/** Function-local IR. Operands are individual LLVM names or integer literals, never expressions. */
final class IrFunction {
    enum Op {
        ALLOCA, LOAD, STORE, GEP, OFFSET, CALL, POW,
        ADD, SUB, MUL, SDIV, SREM, SHL, ASHR, LSHR, AND,
        EQ, NE, SLT, SGT, SLE, SGE, ZEXT, SEXT, TRUNC,
        PHI, BR, RET, UNREACHABLE;

        boolean comparison() {
            return switch (this) {
                case EQ, NE, SLT, SGT, SLE, SGE -> true;
                default -> false;
            };
        }
    }

    static final class Inst {
        final String result;
        final Op op;
        // Operand type for arithmetic, stored/loaded type for memory, aggregate type for GEP.
        final String type;
        final List<String> args;
        // BR destinations, or predecessors paired one-to-one with PHI arguments.
        final List<Block> edges = new ArrayList<>();
        IRGenerator.Function callee;
        IrType.Array row; // Only present when a subscript selects an entire array.

        Inst(String result, Op op, String type, String... args) {
            this.result = result;
            this.op = op;
            this.type = type;
            this.args = new ArrayList<>(Arrays.asList(args));
        }

        void incoming(Block from, String value) {
            edges.add(from);
            args.add(Objects.requireNonNull(value));
        }

        static Inst jump(Block dest) {
            Inst br = new Inst(null, Op.BR, null);
            br.edges.add(dest);
            return br;
        }

        String render() {
            String name = op.name().toLowerCase(Locale.ROOT);
            String a = args.isEmpty() ? "" : args.get(0);
            String b = args.size() < 2 ? "" : args.get(1);
            String text = switch (op) {
                case ALLOCA -> "alloca " + type;
                case LOAD -> "load " + type + ", ptr " + a;
                case STORE -> "store " + type + " " + a + ", ptr " + b;
                case GEP -> "getelementptr " + type + ", ptr " + a + ", i32 0, i32 " + b;
                case OFFSET -> "getelementptr " + type + ", ptr " + a + ", i64 " + b;
                case CALL, POW -> {
                    StringJoiner params = new StringJoiner(", ");
                    for (int i = 0; i < args.size(); i++) {
                        params.add(callee.parameters().get(i).llvmType() + " " + args.get(i));
                    }
                    yield "call " + type + " " + callee.ir() + "(" + params + ")";
                }
                case ZEXT -> "zext i1 " + a + " to i32";
                case SEXT -> "sext i32 " + a + " to i64";
                case TRUNC -> "trunc i64 " + a + " to i32";
                case PHI -> {
                    StringJoiner pairs = new StringJoiner(", ");
                    for (int i = 0; i < args.size(); i++) {
                        pairs.add("[ " + args.get(i) + ", %" + edges.get(i).name + " ]");
                    }
                    yield "phi " + type + " " + pairs;
                }
                case BR -> args.isEmpty() ? "br label %" + edges.get(0).name
                        : "br i1 " + a + ", label %" + edges.get(0).name + ", label %" + edges.get(1).name;
                case RET -> "ret " + type + " " + a;
                case UNREACHABLE -> "unreachable";
                default -> (op.comparison() ? "icmp " : "") + name + " " + type + " " + a + ", " + b;
            };
            return result == null ? text : result + " = " + text;
        }
    }

    static final class Block {
        final String name;
        final List<Inst> phis = new ArrayList<>();
        final List<Inst> body = new ArrayList<>();
        Inst end;

        Block(String name) {
            this.name = name;
        }

        void terminate(Inst inst) {
            if (end != null) throw new IllegalStateException("Duplicate terminator in " + name);
            end = inst;
        }
    }

    final Block entry = new Block("entry");
    final List<Block> blocks = new ArrayList<>(List.of(entry));
    private int nextId;

    String temp() {
        return "%t" + nextId++;
    }

    void forEach(java.util.function.Consumer<Inst> action) {
        for (Block block : blocks) {
            block.phis.forEach(action);
            block.body.forEach(action);
            action.accept(block.end);
        }
    }

    // Follow chains such as load -> earlier load -> argument, compressing the path.
    static String resolve(Map<String, String> aliases, String value) {
        String root = value;
        while (aliases.containsKey(root)) root = aliases.get(root);
        while (!value.equals(root)) value = aliases.put(value, root);
        return root;
    }

    boolean substitute(Map<String, String> aliases) {
        if (aliases.isEmpty()) return false;
        UnaryOperator<String> replace = v -> resolve(aliases, v);
        for (Block block : blocks) {
            block.phis.removeIf(i -> aliases.containsKey(i.result));
            block.body.removeIf(i -> i.result != null && aliases.containsKey(i.result));
        }
        forEach(i -> i.args.replaceAll(replace));
        return true;
    }

    String render() {
        StringBuilder out = new StringBuilder();
        for (Block b : blocks) {
            out.append(b.name).append(":\n");
            for (Inst i : b.phis) out.append("  ").append(i.render()).append('\n');
            for (Inst i : b.body) out.append("  ").append(i.render()).append('\n');
            out.append("  ").append(b.end.render()).append('\n');
        }
        return out.toString();
    }
}
