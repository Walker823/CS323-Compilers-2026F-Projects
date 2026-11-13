package impl;
import framework.project4.ErrorReporter;
import generated.Splc;
import generated.SplcBaseVisitor;
import impl.symbol.*;
import impl.type.*;
import org.antlr.v4.runtime.Token;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

// Name resolution and type checking in a single source-order traversal.
public final class SemanticAnalyzer extends SplcBaseVisitor<Void> {
    private final GlobalScope globalScope = new GlobalScope();
    private Scope currentScope = globalScope;
    private FunctionSymbol currentFunction;
    private final ErrorReporter reporter;
    public SemanticAnalyzer(ErrorReporter reporter) { this.reporter = reporter; }
    public GlobalScope getGlobalScope() { return globalScope; }

    public void analyze(Splc.ProgramContext program) {
        for (Splc.GlobalDefContext definition : program.globalDef()) visit(definition);
    }
    private Type resolveType(Splc.TypeContext ctx) {
        if (ctx.INT() != null) return PrimitiveType.INT;
        Token name = ctx.Identifier().getSymbol();
        Type type = globalScope.resolveStruct(name.getText());
        if (type == null) reporter.undefinedStruct(name);
        return type;
    }
    private Type resolveDeclaredType(Splc.VariableDeclContext ctx) {
        Type type = resolveType(ctx.type());
        if (type == null) return null;
        List<Splc.ArrayDimensionContext> dimensions = ctx.arrayDimension();
        for (int i = dimensions.size() - 1; i >= 0; i--) {
            int length = Integer.parseInt(dimensions.get(i).Number().getText());
            type = new ArrayType(type, length);
        }
        return type;
    }
    private void enterScope() { currentScope = new Scope(currentScope); }
    private void exitScope() { currentScope = currentScope.getParent(); }

    @Override public Void visitStructDef(Splc.StructDefContext ctx) {
        Token name = ctx.Identifier().getSymbol();
        StructType struct = new StructType(name.getText());
        boolean valid = globalScope.resolveStruct(name.getText()) == null;
        if (!valid) reporter.redefinedStruct(name);
        // Track names even for fields whose types cannot be resolved.
        Set<String> memberNames = new HashSet<>();
        for (Splc.FieldDefContext field : ctx.fieldDef()) {
            Splc.VariableDeclContext declaration = field.variableDecl();
            Type type = resolveDeclaredType(declaration);
            Token member = declaration.Identifier().getSymbol();
            boolean unique = memberNames.add(member.getText());
            if (!unique) reporter.duplicateMember(member);
            if (type == null || !unique) {
                valid = false;
            } else {
                struct.defineMember(new VariableSymbol(member.getText(), type));
            }
        }
        if (valid) globalScope.defineStruct(struct);
        return null;
    }
    @Override public Void visitGlobalVarDef(Splc.GlobalVarDefContext ctx) {
        defineVariable(ctx.variableDecl(), globalScope);
        return null;
    }
    @Override public Void visitFunctionDef(Splc.FunctionDefContext ctx) {
        Type returnType = resolveType(ctx.type());
        Token name = ctx.Identifier().getSymbol();
        FunctionSymbol function = new FunctionSymbol(name.getText(), returnType, globalScope);
        if (returnType != null && !globalScope.define(function)) {
            reporter.redefinedSymbol(name);
        }
        Scope previous = currentScope;
        FunctionSymbol previousFunction = currentFunction;
        currentFunction = function;
        currentScope = function;
        try {
            if (ctx.parameterList() != null) {
                for (Splc.ParameterContext parameter : ctx.parameterList().parameter()) {
                    Splc.VariableDeclContext declaration = parameter.variableDecl();
                    Type type = resolveDeclaredType(declaration);
                    if (type == null) continue;
                    Token parameterName = declaration.Identifier().getSymbol();
                    if (!function.addParameter(new VariableSymbol(parameterName.getText(), type))) {
                        reporter.redefinedSymbol(parameterName);
                    }
                }
            }
            // The outermost body shares its scope with the parameters.
            for (Splc.StatementContext statement : ctx.block().statement()) visit(statement);
        } finally {
            currentScope = previous;
            currentFunction = previousFunction;
        }
        return null;
    }
    @Override public Void visitBlock(Splc.BlockContext ctx) {
        enterScope();
        try {
            for (Splc.StatementContext statement : ctx.statement()) visit(statement);
        } finally {
            exitScope();
        }
        return null;
    }
    @Override public Void visitLocalVarDef(Splc.LocalVarDefContext ctx) {
        Type declared = defineVariable(ctx.variableDecl(), currentScope);
        if (ctx.expression() != null) {
            Expr value = checkExpression(ctx.expression());
            if (declared instanceof ArrayType) {
                reporter.arrayInitializerNotSupported(ctx.variableDecl().Identifier().getSymbol());
            } else if (declared != null && value.type != null && !sameType(declared, value.type)) {
                reporter.typeMismatch(ctx.ASSIGN().getSymbol());
            }
        }
        return null;
    }

    @Override public Void visitReturnStatement(Splc.ReturnStatementContext ctx) {
        Expr value = checkExpression(ctx.expression());
        Type expected = currentFunction.getType();
        if (expected != null && value.type != null && !sameType(expected, value.type)) {
            reporter.typeMismatch(ctx.RETURN().getSymbol());
        }
        return null;
    }

    @Override public Void visitIfStatement(Splc.IfStatementContext ctx) {
        checkCondition(ctx.expression(), ctx.IF().getSymbol());
        for (Splc.BlockContext block : ctx.block()) visit(block);
        return null;
    }

    @Override public Void visitWhileStatement(Splc.WhileStatementContext ctx) {
        checkCondition(ctx.expression(), ctx.WHILE().getSymbol());
        visit(ctx.block());
        return null;
    }

    private void checkCondition(Splc.ExpressionContext ctx, Token keyword) {
        Expr condition = checkExpression(ctx);
        if (condition.type != null && condition.type != PrimitiveType.INT) {
            reporter.badConditionType(keyword);
        }
    }

    @Override public Void visitExpression(Splc.ExpressionContext ctx) {
        checkExpression(ctx);
        return null;
    }

    // A null type marks an erroneous expression and suppresses dependent checks.
    // Variable origin is retained even for arrays, whose scalar elements are assignable.
    private record Expr(Type type, boolean variableOrigin) {}
    private static final Expr ERROR = new Expr(null, false);
    private static final Expr INTEGER = new Expr(PrimitiveType.INT, false);

    private boolean sameType(Type a, Type b) {
        if (a == null || b == null) return false;
        if (a == b) return true;
        if (a instanceof ArrayType left && b instanceof ArrayType right) {
            return left.getLength() == right.getLength()
                    && sameType(left.getElementType(), right.getElementType());
        }
        return false;
    }

    private Expr checkExpression(Splc.ExpressionContext ctx) {
        if (ctx.Number() != null) return INTEGER;
        if (ctx.Identifier() != null && ctx.DOT() == null) {
            if (ctx.LPAREN() != null) return checkCall(ctx);
            Token name = ctx.Identifier().getSymbol();
            Symbol symbol = currentScope.resolve(name.getText());
            if (symbol == null) {
                reporter.undeclaredIdentifier(name);
                return ERROR;
            }
            if (!(symbol instanceof VariableSymbol)) {
                reporter.notVariable(name);
                return ERROR;
            }
            return new Expr(symbol.getType(), true);
        }
        if (ctx.LPAREN() != null) return checkExpression(ctx.expression(0));

        Expr left = checkExpression(ctx.expression(0));
        if (ctx.DOT() != null) {
            if (left.type == null) return ERROR;
            if (!(left.type instanceof StructType struct)) {
                reporter.expectedStruct(ctx.DOT().getSymbol());
                return ERROR;
            }
            VariableSymbol member = struct.resolveMember(ctx.Identifier().getText());
            if (member == null) {
                reporter.unknownMember(ctx.Identifier().getSymbol());
                return ERROR;
            }
            return new Expr(member.getType(), left.variableOrigin);
        }
        if (ctx.LBRACK() != null) {
            Expr index = checkExpression(ctx.expression(1));
            Token bracket = ctx.LBRACK().getSymbol();
            boolean array = left.type instanceof ArrayType;
            boolean integerIndex = index.type == PrimitiveType.INT;
            if (left.type != null && !array) reporter.expectedArray(bracket);
            if (index.type != null && !integerIndex) reporter.badIndexType(bracket);
            if (!array || !integerIndex) return ERROR;
            return new Expr(((ArrayType) left.type).getElementType(), left.variableOrigin);
        }
        if (ctx.expression().size() == 1) {
            if (left.type == null) return ERROR;
            if (left.type != PrimitiveType.INT) {
                reporter.badUnaryOperand(ctx.getStart());
                return ERROR;
            }
            return INTEGER;
        }

        Expr right = checkExpression(ctx.expression(1));
        Token operator = ((org.antlr.v4.runtime.tree.TerminalNode) ctx.getChild(1)).getSymbol();
        if (ctx.ASSIGN() != null) {
            if (left.type != null && (!left.variableOrigin || left.type instanceof ArrayType)) {
                reporter.invalidAssignmentTarget(operator);
                return ERROR;
            }
            if (left.type == null || right.type == null) return ERROR;
            if (!sameType(left.type, right.type)) {
                reporter.typeMismatch(operator);
                return ERROR;
            }
            return new Expr(left.type, false);
        }
        // A known non-int operand can be checked independently of the other operand.
        if ((left.type != null && left.type != PrimitiveType.INT)
                || (right.type != null && right.type != PrimitiveType.INT)) {
            reporter.badBinaryOperand(operator);
            return ERROR;
        }
        return left.type == null || right.type == null ? ERROR : INTEGER;
    }

    private Expr checkCall(Splc.ExpressionContext ctx) {
        Token name = ctx.Identifier().getSymbol();
        Symbol symbol = currentScope.resolve(name.getText());
        FunctionSymbol function = symbol instanceof FunctionSymbol f ? f : null;
        if (symbol == null) reporter.undeclaredIdentifier(name);
        else if (function == null) reporter.notFunction(name);

        List<Splc.ExpressionContext> arguments = ctx.argumentList() == null
                ? List.of() : ctx.argumentList().expression();
        boolean countMatches = function != null && arguments.size() == function.getParameters().size();
        if (function != null && !countMatches) reporter.badArgumentCount(name);
        boolean valid = countMatches;
        for (int i = 0; i < arguments.size(); i++) {
            Expr argument = checkExpression(arguments.get(i));
            if (argument.type == null) {
                valid = false;
            } else if (countMatches && !sameType(argument.type, function.getParameters().get(i).getType())) {
                reporter.badArgumentType(arguments.get(i).getStart());
                valid = false;
            }
        }
        return valid ? new Expr(function.getType(), false) : ERROR;
    }

    private Type defineVariable(Splc.VariableDeclContext declaration, Scope scope) {
        Type type = resolveDeclaredType(declaration);
        if (type == null) return null;
        Token name = declaration.Identifier().getSymbol();
        if (!scope.define(new VariableSymbol(name.getText(), type))) {
            reporter.redefinedSymbol(name);
        }
        return type;
    }
}
