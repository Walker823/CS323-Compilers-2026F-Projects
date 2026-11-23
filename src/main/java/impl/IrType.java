package impl;

import generated.Splc;

import java.util.List;
import java.util.Map;

sealed interface IrType permits IrType.Int, IrType.Array, IrType.Struct {
    String llvm();

    enum Int implements IrType {
        INT;

        @Override
        public String llvm() {
            return "i32";
        }
    }

    record Array(String length, IrType element) implements IrType {
        @Override
        public String llvm() {
            return "[" + length + " x " + element.llvm() + "]";
        }
    }

    record Struct(String name, Map<String, Field> fields) implements IrType {
        @Override
        public String llvm() {
            return "%struct." + name;
        }
    }

    record Field(int index, IrType type) {}

    static IrType resolve(Splc.TypeContext type, Map<String, Struct> structs) {
        if (type.INT() != null) {
            return Int.INT;
        }
        String name = type.Identifier().getText();
        Struct struct = structs.get(name);
        if (struct == null) {
            throw new IllegalArgumentException("Unknown structure " + name);
        }
        return struct;
    }

    static IrType declared(Splc.VariableDeclContext declaration, Map<String, Struct> structs) {
        IrType type = resolve(declaration.type(), structs);
        List<Splc.ArrayDimensionContext> dimensions = declaration.arrayDimension();
        for (int i = dimensions.size() - 1; i >= 0; i--) {
            type = new Array(dimensions.get(i).Number().getText(), type);
        }
        return type;
    }
}
