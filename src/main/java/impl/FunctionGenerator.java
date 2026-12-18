package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import impl.IRGenerator.Address;
import impl.IRGenerator.Function;
import impl.IRGenerator.Operand;
import impl.IRGenerator.Parameter;
import impl.IRGenerator.Scope;
import impl.IRGenerator.Value;
import impl.IrFunction.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import static impl.IRGenerator.POW;
import static impl.IrType.Int.INT;

final class FunctionGenerator extends SplcBaseVisitor<Operand> {
    private final Function function;
    private final Map<Function, Block> smallLeaves;
    private final Map<String, IrType.Struct> structs;
    private final IrFunction ir = new IrFunction();
    private final List<Inst> allocas = new ArrayList<>();
    private Block current = ir.entry;
    private Scope scope;
    private int nextLabel;
    private int loopDepth;
    // At most four branching calls per caller, each with at most twelve instructions.
    private int branchSites = 4;

    FunctionGenerator(Function function, Scope globals, Map<String, IrType.Struct> structs,
                      Map<Function, Block> smallLeaves) {
        this.smallLeaves = smallLeaves;
        this.function = function;
        this.structs = structs;
        scope = new Scope(globals);
    }

    record Definition(String header, IrFunction body) {}

    Definition generate(Splc.BlockContext block, Set<String> readOnly) {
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
        if (current.end == null) current.terminate(new Inst(null, Op.UNREACHABLE, null));
        ir.entry.body.addAll(0, allocas);
        ReadOnly.fold(ir, readOnly);
        Optimizer.run(ir, function);
        // Keep each copy small and in the instruction set accepted before arithmetic lowering.
        if (ir.blocks.size() == 1 && ir.entry.end.op == Op.RET && ir.entry.body.size() <= 8
                && ir.entry.body.stream().allMatch(i -> switch (i.op) {
                    case GEP, LOAD, STORE, ZEXT -> true;
                    case ADD, SUB, MUL, SDIV, SREM, EQ, NE, SLT, SLE, SGT, SGE -> i.type.equals("i32");
                    default -> false;
                })) {
            smallLeaves.put(function, ir.entry);
        }
        if (branchLeaf()) smallLeaves.put(function, ir.entry);
        String linkage = function.ir().equals("@main0") ? "" : "internal ";
        String header = "define " + linkage + function.returnType().llvm() + " " + function.ir() + "(" + parameters + ") {\n";
        return new Definition(header, ir);
    }

    private void emitStatements(Splc.BlockContext block) {
        for (Splc.StatementContext statement : block.statement()) {
            if (current.end != null) {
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
        current.terminate(new Inst(null, Op.RET, result.type().llvm(), result.ir()));
        return null;
    }

    @Override
    public Operand visitIfStatement(Splc.IfStatementContext ctx) {
        Block thenBlock = label("if.then");
        Block merge = label("if.end");
        boolean hasElse = ctx.ELSE() != null;
        Block elseBlock = hasElse ? label("if.else") : merge;
        condition(ctx.expression(), thenBlock, elseBlock);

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
        loopDepth++;
        Block loop = label("while.body");
        Block exit = label("while.end");
        Splc.ExpressionContext test = ctx.expression();
        // Keep a cheap test in the same block as the values it consumes. At -O0
        // a separate header otherwise spills every loop-carried phi before the body.
        if (simpleOperand(test) || test instanceof Splc.BinaryExprContext b && binaryOp(b).comparison()
                && simpleOperand(b.expression(0)) && simpleOperand(b.expression(1))) {
            condition(test, loop, exit);
            startBlock(loop);
            visit(ctx.block());
            if (current.end == null) condition(test, loop, exit);
        } else {
            Block header = label("while.cond");
            jump(header);
            startBlock(header);
            condition(test, loop, exit);
            startBlock(loop);
            visit(ctx.block());
            jumpIfOpen(header);
        }
        loopDepth--;
        startBlock(exit);
        return null;
    }

    private static boolean simpleOperand(Splc.ExpressionContext expr) {
        return expr instanceof Splc.NameExprContext || expr instanceof Splc.IntegerLiteralContext;
    }

    @Override
    public Value visitIntegerLiteral(Splc.IntegerLiteralContext ctx) {
        return new Value(INT, Integer.toString(new BigInteger(ctx.Number().getText()).intValue()));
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
        String address = emit(Op.GEP, type.llvm(), base.ir(), index.ir());
        return new Address(type.element(), address);
    }

    @Override
    public Address visitMemberExpr(Splc.MemberExprContext ctx) {
        Address base = storage(visit(ctx.expression()));
        IrType.Struct type = (IrType.Struct) base.type();
        IrType.Field field = type.fields().get(ctx.Identifier().getText());
        String address = emit(Op.GEP, type.llvm(), base.ir(), Integer.toString(field.index()));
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
                arguments.add(storage(argument).ir());
            } else {
                arguments.add(value(argument).ir());
            }
        }
        return call(callee, arguments);
    }

    @Override
    public Value visitUnaryExpr(Splc.UnaryExprContext ctx) {
        Value operand = value(visit(ctx.expression()));
        return switch (ctx.op.getType()) {
            case Splc.PLUS -> operand;
            case Splc.MINUS -> new Value(INT, emit(Op.SUB, "i32", "0", operand.ir()));
            case Splc.NOT -> fromBit(emit(Op.EQ, "i32", operand.ir(), "0"));
            default -> throw new IllegalStateException("Unknown unary operator " + ctx.op.getText());
        };
    }

    @Override
    public Value visitBinaryExpr(Splc.BinaryExprContext ctx) {
        Value left = value(visit(ctx.expression(0)));
        Value right = value(visit(ctx.expression(1)));
        Op op = binaryOp(ctx);
        if (op == Op.POW) return call(POW, List.of(left.ir(), right.ir()));
        String result = emit(op, "i32", left.ir(), right.ir());
        return op.comparison() ? fromBit(result) : new Value(INT, result);
    }

    private static Op binaryOp(Splc.BinaryExprContext ctx) {
        return switch (ctx.op.getType()) {
            case Splc.POW -> Op.POW;
            case Splc.MUL -> Op.MUL;
            case Splc.DIV -> Op.SDIV;
            case Splc.MOD -> Op.SREM;
            case Splc.PLUS -> Op.ADD;
            case Splc.MINUS -> Op.SUB;
            case Splc.LT -> Op.SLT;
            case Splc.LE -> Op.SLE;
            case Splc.GT -> Op.SGT;
            case Splc.GE -> Op.SGE;
            case Splc.EQ -> Op.EQ;
            case Splc.NEQ -> Op.NE;
            default -> throw new IllegalStateException("Unknown operator " + ctx.op.getText());
        };
    }

    @Override
    public Value visitLogicalExpr(Splc.LogicalExprContext ctx) {
        Block yes = label("logic.true");
        Block no = label("logic.false");
        Block merge = label("logic.end");
        condition(ctx, yes, no);
        startBlock(yes);
        jump(merge);
        startBlock(no);
        jump(merge);
        startBlock(merge);
        Inst phi = new Inst(ir.temp(), Op.PHI, "i32");
        phi.incoming(yes, "1");
        phi.incoming(no, "0");
        current.phis.add(phi);
        return new Value(INT, phi.result);
    }

    private Value fromBit(String bit) {
        return new Value(INT, emit(Op.ZEXT, "i1", bit));
    }

    // Only materialize an i32 boolean when the expression is used as a value.
    private void condition(Splc.ExpressionContext expr, Block yes, Block no) {
        if (expr instanceof Splc.ParenExprContext p) {
            condition(p.expression(), yes, no);
        } else if (expr instanceof Splc.UnaryExprContext u && u.op.getType() == Splc.NOT) {
            condition(u.expression(), no, yes);
        } else if (expr instanceof Splc.LogicalExprContext logic) {
            boolean and = logic.op.getType() == Splc.AND;
            Block rhs = label("logic.rhs");
            condition(logic.expression(0), and ? rhs : yes, and ? no : rhs);
            startBlock(rhs);
            condition(logic.expression(1), yes, no);
        } else {
            String bit;
            if (expr instanceof Splc.BinaryExprContext b && binaryOp(b).comparison()) {
                Value left = value(visit(b.expression(0)));
                Value right = value(visit(b.expression(1)));
                bit = emit(binaryOp(b), "i32", left.ir(), right.ir());
            } else {
                bit = emit(Op.NE, "i32", value(visit(expr)).ir(), "0");
            }
            Inst br = new Inst(null, Op.BR, null, bit);
            br.edges.add(yes);
            br.edges.add(no);
            current.terminate(br);
        }
    }

    private Value call(Function callee, List<String> arguments) {
        Block leaf = smallLeaves.get(callee);
        if (leaf != null && leaf.end.op == Op.BR) {
            if (loopDepth > 0 && branchSites > 0) {
                branchSites--;
                return inlineBranch(leaf, arguments);
            }
            leaf = null;
        }
        if (leaf != null) {
            // Arguments have already been evaluated left to right in the caller.
            Map<String, String> values = new HashMap<>();
            for (int n = 0; n < arguments.size(); n++) values.put("%arg" + n, arguments.get(n));
            copyBody(leaf, values);
            String returned = leaf.end.args.get(0);
            return new Value(callee.returnType(), values.getOrDefault(returned, returned));
        }
        Inst call = new Inst(ir.temp(), callee == POW ? Op.POW : Op.CALL, callee.returnType().llvm());
        call.callee = callee;
        call.args.addAll(arguments);
        current.body.add(call);
        return new Value(callee.returnType(), call.result);
    }

    // Inline only tiny acyclic two-return leaves at syntactically hot call sites.
    private boolean branchLeaf() {
        if (ir.blocks.size() != 3 || ir.entry.end.edges.size() != 2 || function.returnType() != INT) return false;
        if (ir.entry.end.edges.stream().anyMatch(b -> b.end.op != Op.RET)) return false;
        int cost = 0;
        for (Block b : ir.blocks) {
            if (!b.phis.isEmpty()) return false;
            for (Inst i : b.body) {
                if (++cost > 12 || i.op == Op.CALL || i.op == Op.POW || i.op == Op.ALLOCA
                        || "i64".equals(i.type) || i.op == Op.SEXT || i.op == Op.TRUNC) return false;
            }
        }
        return true;
    }

    private void copyBody(Block from, Map<String, String> names) {
        for (Inst i : from.body) {
            String[] args = i.args.stream().map(v -> names.getOrDefault(v, v)).toArray(String[]::new);
            if (i.result == null) current.body.add(new Inst(null, i.op, i.type, args));
            else names.put(i.result, emit(i.op, i.type, args));
        }
    }

    private Value inlineBranch(Block leaf, List<String> arguments) {
        Map<String, String> names = new HashMap<>();
        for (int n = 0; n < arguments.size(); n++) names.put("%arg" + n, arguments.get(n));
        copyBody(leaf, names);
        String cond = leaf.end.args.get(0);
        Inst branch = new Inst(null, Op.BR, null, names.getOrDefault(cond, cond));
        current.terminate(branch);
        Block exit = label("inline.end");
        Inst result = new Inst(ir.temp(), Op.PHI, "i32");
        for (Block arm : leaf.end.edges) {
            Block body = label("inline.arm");
            branch.edges.add(body);
            startBlock(body);
            copyBody(arm, names);
            String v = arm.end.args.get(0);
            result.incoming(current, names.getOrDefault(v, v));
            jump(exit);
        }
        startBlock(exit);
        exit.phis.add(result);
        return new Value(INT, result.result);
    }

    private Address allocate(IrType type) {
        String name = ir.temp();
        allocas.add(new Inst(name, Op.ALLOCA, type.llvm()));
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
        return new Value(address.type(), emit(Op.LOAD, address.type().llvm(), address.ir()));
    }

    private void store(Address address, Value value) {
        current.body.add(new Inst(null, Op.STORE, value.type().llvm(), value.ir(), address.ir()));
    }

    private Block label(String prefix) {
        return new Block(prefix + "." + nextLabel++);
    }

    private String emit(Op op, String type, String... args) {
        String name = ir.temp();
        current.body.add(new Inst(name, op, type, args));
        return name;
    }

    private void startBlock(Block block) {
        if (current.end == null) throw new IllegalStateException("Missing terminator in " + current.name);
        ir.blocks.add(block);
        current = block;
    }

    private void jump(Block destination) {
        current.terminate(Inst.jump(destination));
    }

    private boolean jumpIfOpen(Block destination) {
        if (current.end != null) {
            return false;
        }
        jump(destination);
        return true;
    }
}
