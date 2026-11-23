package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import impl.IRGenerator.Address;
import impl.IRGenerator.Function;
import impl.IRGenerator.Operand;
import impl.IRGenerator.Parameter;
import impl.IRGenerator.Scope;
import impl.IRGenerator.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static impl.IRGenerator.POW;
import static impl.IrType.Int.INT;

final class FunctionGenerator extends SplcBaseVisitor<Operand> {
    private final Function function;
    private final Map<String, IrType.Struct> structs;
    private final StringBuilder allocas = new StringBuilder();
    private final StringBuilder body = new StringBuilder();
    private Scope scope;
    private String currentBlock = "entry";
    private boolean terminated;
    private int nextTemporary;
    private int nextLabel;

    FunctionGenerator(Function function, Scope globals, Map<String, IrType.Struct> structs) {
        this.function = function;
        this.structs = structs;
        scope = new Scope(globals);
    }

    String generate(Splc.BlockContext block) {
        StringJoiner parameters = new StringJoiner(", ");
        for (int i = 0; i < function.parameters().size(); i++) {
            Parameter parameter = function.parameters().get(i);
            String incoming = "%arg" + i;
            parameters.add(parameter.llvmType() + " " + incoming);
            Address address;
            if (parameter.type() instanceof IrType.Array) {
                address = new Address(parameter.type(), incoming);
            } else {
                address = allocate(parameter.type());
                store(address, new Value(parameter.type(), incoming));
            }
            scope.define(parameter.name(), address);
        }

        // The parameters and outermost body share the function scope.
        emitStatements(block);
        if (!terminated) {
            terminate("unreachable");
        }
        return "define " + function.returnType().llvm() + " " + function.ir() + "(" + parameters + ") {\n"
                + "entry:\n" + allocas + body + "}\n";
    }

    private void emitStatements(Splc.BlockContext block) {
        for (Splc.StatementContext statement : block.statement()) {
            if (terminated) {
                break;
            }
            visit(statement);
        }
    }

    @Override
    public Operand visitBlock(Splc.BlockContext block) {
        Scope outer = scope;
        scope = new Scope(outer);
        try {
            emitStatements(block);
        } finally {
            scope = outer;
        }
        return null;
    }

    @Override
    public Operand visitLocalVarDef(Splc.LocalVarDefContext ctx) {
        Splc.VariableDeclContext declaration = ctx.variableDecl();
        Address address = allocate(IrType.declared(declaration, structs));
        scope.define(declaration.Identifier().getText(), address);
        if (ctx.expression() != null) {
            store(address, value(visit(ctx.expression())));
        }
        return null;
    }

    @Override
    public Operand visitExpressionStatement(Splc.ExpressionStatementContext ctx) {
        visit(ctx.expression());
        return null;
    }

    @Override
    public Operand visitReturnStatement(Splc.ReturnStatementContext ctx) {
        Value result = value(visit(ctx.expression()));
        terminate("ret " + result.typed());
        return null;
    }

    @Override
    public Operand visitIfStatement(Splc.IfStatementContext ctx) {
        String test = condition(ctx.expression());
        String thenBlock = label("if.then");
        String merge = label("if.end");
        boolean hasElse = ctx.ELSE() != null;
        String elseBlock = hasElse ? label("if.else") : merge;
        branch(test, thenBlock, elseBlock);

        startBlock(thenBlock);
        visit(ctx.block(0));
        boolean thenFallsThrough = jumpIfOpen(merge);

        if (hasElse) {
            startBlock(elseBlock);
            visit(ctx.block(1));
            boolean elseFallsThrough = jumpIfOpen(merge);
            if (!thenFallsThrough && !elseFallsThrough) {
                return null;
            }
        }
        startBlock(merge);
        return null;
    }

    @Override
    public Operand visitWhileStatement(Splc.WhileStatementContext ctx) {
        String conditionBlock = label("while.cond");
        String loop = label("while.body");
        String exit = label("while.end");
        jump(conditionBlock);

        startBlock(conditionBlock);
        String test = condition(ctx.expression());
        branch(test, loop, exit);

        startBlock(loop);
        visit(ctx.block());
        jumpIfOpen(conditionBlock);
        startBlock(exit);
        return null;
    }

    @Override
    public Value visitIntegerLiteral(Splc.IntegerLiteralContext ctx) {
        return new Value(INT, ctx.Number().getText());
    }

    @Override
    public Address visitNameExpr(Splc.NameExprContext ctx) {
        return (Address) scope.resolve(ctx.Identifier().getText());
    }

    @Override
    public Operand visitParenExpr(Splc.ParenExprContext ctx) {
        return visit(ctx.expression());
    }

    @Override
    public Address visitSubscriptExpr(Splc.SubscriptExprContext ctx) {
        Address base = storage(visit(ctx.expression(0)));
        IrType.Array type = (IrType.Array) base.type();
        Value index = value(visit(ctx.expression(1)));
        String address = result("getelementptr " + type.llvm() + ", " + base.typed() + ", i32 0, " + index.typed());
        return new Address(type.element(), address);
    }

    @Override
    public Address visitMemberExpr(Splc.MemberExprContext ctx) {
        Address base = storage(visit(ctx.expression()));
        IrType.Struct type = (IrType.Struct) base.type();
        IrType.Field field = type.fields().get(ctx.Identifier().getText());
        String address = result("getelementptr " + type.llvm() + ", " + base.typed() + ", i32 0, i32 " + field.index());
        return new Address(field.type(), address);
    }

    @Override
    public Value visitAssignExpr(Splc.AssignExprContext ctx) {
        Address target = (Address) visit(ctx.expression(0));
        Value assigned = value(visit(ctx.expression(1)));
        store(target, assigned);
        return assigned;
    }

    @Override
    public Value visitCallExpr(Splc.CallExprContext ctx) {
        String name = ctx.Identifier().getText();
        Function callee = (Function) scope.resolve(name);
        List<Splc.ExpressionContext> expressions =
                ctx.argumentList() == null ? List.of() : ctx.argumentList().expression();
        if (expressions.size() != callee.parameters().size()) {
            throw new IllegalArgumentException("Wrong number of arguments to " + name);
        }
        List<String> arguments = new ArrayList<>();
        for (int i = 0; i < expressions.size(); i++) {
            Operand argument = visit(expressions.get(i));
            IrType parameter = callee.parameters().get(i).type();
            if (!parameter.equals(argument.type())) {
                throw new IllegalArgumentException("Wrong type for argument " + (i + 1) + " to " + name);
            }
            // Capture a by-value argument before evaluating the following argument.
            if (parameter instanceof IrType.Array) {
                arguments.add(storage(argument).typed());
            } else {
                arguments.add(value(argument).typed());
            }
        }
        return call(callee, arguments);
    }

    @Override
    public Value visitUnaryExpr(Splc.UnaryExprContext ctx) {
        Value operand = value(visit(ctx.expression()));
        return switch (ctx.op.getType()) {
            case Splc.PLUS -> operand;
            case Splc.MINUS -> new Value(INT, result("sub i32 0, " + operand.ir()));
            case Splc.NOT -> fromBit(result("icmp eq " + operand.typed() + ", 0"));
            default -> throw new IllegalStateException("Unknown unary operator " + ctx.op.getText());
        };
    }

    @Override
    public Value visitBinaryExpr(Splc.BinaryExprContext ctx) {
        Value left = value(visit(ctx.expression(0)));
        Value right = value(visit(ctx.expression(1)));
        return switch (ctx.op.getType()) {
            case Splc.POW -> call(POW, List.of(left.typed(), right.typed()));
            case Splc.MUL -> integerBinary("mul", left, right);
            case Splc.DIV -> integerBinary("sdiv", left, right);
            case Splc.MOD -> integerBinary("srem", left, right);
            case Splc.PLUS -> integerBinary("add", left, right);
            case Splc.MINUS -> integerBinary("sub", left, right);
            case Splc.LT -> compare("slt", left, right);
            case Splc.LE -> compare("sle", left, right);
            case Splc.GT -> compare("sgt", left, right);
            case Splc.GE -> compare("sge", left, right);
            case Splc.EQ -> compare("eq", left, right);
            case Splc.NEQ -> compare("ne", left, right);
            default -> throw new IllegalStateException("Unknown binary operator " + ctx.op.getText());
        };
    }

    @Override
    public Value visitLogicalExpr(Splc.LogicalExprContext ctx) {
        boolean and = ctx.op.getType() == Splc.AND;
        String left = condition(ctx.expression(0));
        String leftExit = currentBlock;
        String rhs = label("logic.rhs");
        String merge = label("logic.end");
        branch(left, and ? rhs : merge, and ? merge : rhs);

        startBlock(rhs);
        Value right = fromBit(condition(ctx.expression(1)));
        String rightExit = currentBlock;
        jump(merge);

        // A nested logical expression can finish in a different block than it started in.
        startBlock(merge);
        int shortValue = and ? 0 : 1;
        return new Value(INT, result("phi i32 [ " + shortValue + ", %" + leftExit
                + " ], [ " + right.ir() + ", %" + rightExit + " ]"));
    }

    private Value integerBinary(String opcode, Value left, Value right) {
        return new Value(INT, result(opcode + " " + left.typed() + ", " + right.ir()));
    }

    private Value compare(String predicate, Value left, Value right) {
        return fromBit(result("icmp " + predicate + " " + left.typed() + ", " + right.ir()));
    }

    private Value fromBit(String bit) {
        return new Value(INT, result("zext i1 " + bit + " to i32"));
    }

    private String condition(Splc.ExpressionContext expression) {
        Value operand = value(visit(expression));
        return result("icmp ne " + operand.typed() + ", 0");
    }

    private Value call(Function callee, List<String> arguments) {
        return new Value(callee.returnType(), result("call " + callee.returnType().llvm() + " "
                + callee.ir() + "(" + String.join(", ", arguments) + ")"));
    }

    private Address allocate(IrType type) {
        String name = temporary();
        allocas.append("  ").append(name).append(" = alloca ").append(type.llvm()).append('\n');
        return new Address(type, name);
    }

    private Address storage(Operand operand) {
        if (operand instanceof Address address) {
            return address;
        }
        // A struct result can be the base of a field access, including an array field.
        Value value = (Value) operand;
        Address slot = allocate(value.type());
        store(slot, value);
        return slot;
    }

    private Value value(Operand operand) {
        if (operand instanceof Value value) {
            return value;
        }
        Address address = (Address) operand;
        return new Value(address.type(), result("load " + address.type().llvm() + ", " + address.typed()));
    }

    private void store(Address address, Value value) {
        emit("store " + value.typed() + ", " + address.typed());
    }

    private String temporary() {
        return "%t" + nextTemporary++;
    }

    private String label(String prefix) {
        return prefix + "." + nextLabel++;
    }

    private String result(String instruction) {
        String name = temporary();
        emit(name + " = " + instruction);
        return name;
    }

    private void emit(String instruction) {
        if (terminated) {
            throw new IllegalStateException("Instruction after terminator in " + currentBlock);
        }
        body.append("  ").append(instruction).append('\n');
    }

    private void terminate(String instruction) {
        emit(instruction);
        terminated = true;
    }

    private void startBlock(String label) {
        if (!terminated) {
            throw new IllegalStateException("Missing terminator in " + currentBlock);
        }
        body.append(label).append(":\n");
        currentBlock = label;
        terminated = false;
    }

    private void branch(String condition, String whenTrue, String whenFalse) {
        terminate("br i1 " + condition + ", label %" + whenTrue + ", label %" + whenFalse);
    }

    private void jump(String destination) {
        terminate("br label %" + destination);
    }

    private boolean jumpIfOpen(String destination) {
        if (terminated) {
            return false;
        }
        jump(destination);
        return true;
    }
}
