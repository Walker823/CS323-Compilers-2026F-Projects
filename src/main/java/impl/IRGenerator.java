package impl;

import generated.Splc;

import java.util.ArrayList;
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
        var readOnly = ReadOnly.find(program);
        Scope globals = new Scope(null);
        Map<Function, IrFunction.Block> smallLeaves = new HashMap<>();
        globals.define("read", READ);
        globals.define("write", WRITE);

        List<FunctionGenerator.Definition> functions = new ArrayList<>();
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
                module.append(address.ir()).append(" = internal global ").append(type.llvm())
                        .append(" zeroinitializer\n\n");
            } else {
                Splc.FunctionDefContext declaration = definition.functionDef();
                String name = declaration.Identifier().getText();
                Function function = signature(declaration, name, structs);
                // The function is visible to its own body as well as later definitions.
                globals.define(name, function);
                FunctionGenerator generator = new FunctionGenerator(function, globals, structs, smallLeaves);
                functions.add(generator.generate(declaration.block(), readOnly));
            }
        }
        Stores.removeWriteOnly(functions);
        for (var definition : functions) {
            module.append(definition.header()).append(definition.body().render()).append("}\n\n");
        }
        return module.toString();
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

    record Address(IrType type, String ir) implements Operand, Symbol {}

    record Value(IrType type, String ir) implements Operand {}

    static final class Scope {
        private final Map<String, Symbol> bindings = new HashMap<>();
        private final Scope parent;

        Scope(Scope parent) {
            this.parent = parent;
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
