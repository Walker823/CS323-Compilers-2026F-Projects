package impl;

import generated.Splc;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static impl.IrType.Int.INT;

public class IRGenerator {
    private static final Function READ = new Function("@read", INT, List.of());
    private static final Function WRITE = new Function("@write", INT, List.of(new Parameter("value", INT)));
    static final Function POW = new Function("@__spl_pow", INT,
            List.of(new Parameter("base", INT), new Parameter("exponent", INT)));

    public String generate(Splc.ProgramContext program) {
        Map<String, IrType.Struct> structs = new HashMap<>();
        Scope globals = new Scope(null);
        Map<String, Splc.BlockContext> inline = new HashMap<>();
        globals.define("read", READ);
        globals.define("write", WRITE);

        StringBuilder module = new StringBuilder();
        for (Function runtime : List.of(READ, WRITE, POW)) {
            String parameters = runtime.parameters().stream()
                    .map(Parameter::llvmType)
                    .collect(Collectors.joining(", "));
            module.append("declare ").append(runtime.returnType().llvm()).append(' ')
                    .append(runtime.ir()).append('(').append(parameters).append(")\n");
        }
        module.append('\n');

        for (Splc.GlobalDefContext definition : program.globalDef()) {
            if (definition.structDef() != null) {
                emitStruct(definition.structDef(), structs, module);
            } else if (definition.globalVarDef() != null) {
                Splc.VariableDeclContext declaration = definition.globalVarDef().variableDecl();
                String name = declaration.Identifier().getText();
                IrType type = IrType.declared(declaration, structs);
                Address address = new Address(type, "@spl." + name);
                globals.define(name, address);
                module.append(address.ir()).append(" = dso_local global ").append(type.llvm())
                        .append(" zeroinitializer\n\n");
            } else {
                Splc.FunctionDefContext declaration = definition.functionDef();
                String name = declaration.Identifier().getText();
                Function function = signature(declaration, name, structs);
                // The function is visible to its own body as well as later definitions.
                globals.define(name, function);
                module.append(new FunctionGenerator(function, globals, structs, inline).generate(declaration.block()))
                        .append('\n');
                if (function.returnType() == INT && function.parameters().stream()
                        .allMatch(p -> p.type() == INT || p.type() instanceof IrType.Array)
                        && inlineable(declaration.block())
                        && (!containsLoop(declaration.block()) ||
                            function.parameters().stream().allMatch(p -> p.type() == INT)))
                    inline.put(function.ir(), declaration.block());
            }
        }
        return LiveCode.removeWriteOnlyArrays(module.toString());
    }

    static boolean containsLoop(Splc.BlockContext block) {
        return block.statement().stream().anyMatch(s -> s.whileStatement() != null);
    }

    // Short leaves, with an optional single loop and exactly one return.
    private static boolean inlineable(Splc.BlockContext block) {
        var body = block.statement();
        if (block.getSourceInterval().length() > 52 || body.isEmpty()
                || body.get(body.size()-1).returnStatement() == null) return false;
        if (containsLoop(block)) {
            if (body.size()!=2 || !leaf(block)) return false;
            var w = body.get(0).whileStatement();
            for (var stmt : w.block().statement()) {
                if (stmt.expressionStatement() != null) continue;
                var d = stmt.localVarDef();
                if (d == null || d.expression()==null || d.variableDecl().type().INT()==null
                        || !d.variableDecl().arrayDimension().isEmpty()) return false;
            }
            return true;
        }
        if (body.size() == 2 && body.get(0).ifStatement() != null) {
            var test = body.get(0).ifStatement();
            var yes = test.block(0).statement();
            return test.ELSE() == null && yes.size() == 1 && yes.get(0).returnStatement() != null
                    && speculative(test.expression()) && speculative(yes.get(0).returnStatement().expression())
                    && speculative(body.get(1).returnStatement().expression());
        }
        for (int i = 0; i < body.size()-1; ++i) {
            var s = body.get(i);
            if (s.expressionStatement() != null) continue;
            if (s.localVarDef() == null) return false;
            var var = s.localVarDef().variableDecl();
            if (var.type().INT() == null || !var.arrayDimension().isEmpty()) return false;
        }
        return leaf(block);
    }

    // Both arms of a select run. No calls, loads through subscripts, writes,
    // short-circuit operators or potentially trapping division are allowed.
    static boolean speculative(Splc.ExpressionContext e) {
        if (e instanceof Splc.NameExprContext || e instanceof Splc.IntegerLiteralContext) return true;
        if (e instanceof Splc.ParenExprContext p) return speculative(p.expression());
        if (e instanceof Splc.UnaryExprContext u) return speculative(u.expression());
        if (e instanceof Splc.BinaryExprContext b)
            return b.op.getType() != Splc.DIV && b.op.getType() != Splc.MOD && b.op.getType() != Splc.POW
                    && speculative(b.expression(0)) && speculative(b.expression(1));
        return false;
    }

    private static boolean leaf(org.antlr.v4.runtime.tree.ParseTree node) {
        if (node instanceof Splc.CallExprContext || node instanceof Splc.LogicalExprContext) return false;
        for (int i = 0; i < node.getChildCount(); ++i)
            if (!leaf(node.getChild(i))) return false;
        return true;
    }

    private static void emitStruct(Splc.StructDefContext declaration, Map<String, IrType.Struct> structs,
                                   StringBuilder module) {
        String name = declaration.Identifier().getText();
        Map<String, IrType.Field> fields = new LinkedHashMap<>();
        for (Splc.FieldDefContext field : declaration.fieldDef()) {
            Splc.VariableDeclContext variable = field.variableDecl();
            fields.put(variable.Identifier().getText(),
                    new IrType.Field(fields.size(), IrType.declared(variable, structs)));
        }
        IrType.Struct type = new IrType.Struct(name, fields);
        structs.put(name, type);
        String members = fields.values().stream().map(field -> field.type().llvm())
                .collect(Collectors.joining(", "));
        module.append(type.llvm()).append(" = type { ").append(members).append(" }\n\n");
    }

    private static Function signature(Splc.FunctionDefContext declaration, String name,
                                      Map<String, IrType.Struct> structs) {
        List<Parameter> parameters = List.of();
        if (declaration.parameterList() != null) {
            parameters = declaration.parameterList().parameter().stream()
                    .map(Splc.ParameterContext::variableDecl)
                    .map(variable -> new Parameter(variable.Identifier().getText(), IrType.declared(variable, structs)))
                    .toList();
        }
        String llvmName = name.equals("main0") ? "@main0" : "@spl." + name;
        return new Function(llvmName, IrType.resolve(declaration.type(), structs), parameters);
    }

    sealed interface Symbol permits Address, Function {}

    record Function(String ir, IrType returnType, List<Parameter> parameters) implements Symbol {}

    record Parameter(String name, IrType type) {
        String llvmType() {
            return type instanceof IrType.Array ? "ptr" : type.llvm();
        }
    }

    sealed interface Operand permits Address, Value {
        IrType type();
    }

    record Address(IrType type, String ir) implements Operand, Symbol {
        String typed() {
            return "ptr " + ir;
        }
    }

    record Value(IrType type, String ir) implements Operand {
        String typed() {
            return type.llvm() + " " + ir;
        }
    }

    static final class Scope {
        private final Map<String, Symbol> bindings = new HashMap<>();
        private final Scope parent;

        Scope(Scope parent) {
            this.parent = parent;
        }

        void discardLocals(Map<String, Value> pending) {
            for (Symbol binding : bindings.values()) {
                if (binding instanceof Address slot) pending.remove(slot.ir());
            }
        }

        void define(String name, Symbol symbol) {
            if (bindings.putIfAbsent(name, symbol) != null) {
                throw new IllegalArgumentException("Duplicate definition of " + name);
            }
        }

        Symbol resolve(String name) {
            for (Scope scope = this; scope != null; scope = scope.parent) {
                Symbol symbol = scope.bindings.get(name);
                if (symbol != null) {
                    return symbol;
                }
            }
            throw new IllegalArgumentException("Unknown name " + name);
        }
    }
}
