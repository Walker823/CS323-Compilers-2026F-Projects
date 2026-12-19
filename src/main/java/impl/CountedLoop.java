package impl;

import generated.Splc;
import org.antlr.v4.runtime.tree.ParseTree;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

// Recognize loops with a local induction variable, stable limit and stride.
// The generator checks storage identity separately.
record CountedLoop(String index, Splc.ExpressionContext limit, boolean inclusive,
                   Splc.ExpressionContext stride, boolean decreasing,
                   List<Splc.StatementContext> statements, int width) {
    static CountedLoop match(Splc.WhileStatementContext loop, Predicate<String> canInline) {
        if (!(loop.expression() instanceof Splc.BinaryExprContext cmp)
                || !(cmp.expression(0) instanceof Splc.NameExprContext name)) return null;
        int op = cmp.op.getType();
        boolean down = op == Splc.GT || op == Splc.GE;
        if (!down && op != Splc.LT && op != Splc.LE) return null;
        String index = name.getText();
        var bound = cmp.expression(1);
        Set<String> stableNames = new HashSet<>();
        if (!collectBound(bound, stableNames) || stableNames.contains(index)) return null;
        stableNames.add(index);
        var body = loop.block().statement();
        if (body.size() < 2) return null;
        var last = body.get(body.size()-1).expressionStatement();
        if (last == null || !(last.expression() instanceof Splc.AssignExprContext step)
                || !step.expression(0).getText().equals(index)
                || !(step.expression(1) instanceof Splc.BinaryExprContext add)
                || add.op.getType() != (down ? Splc.MINUS : Splc.PLUS)
                || !add.expression(0).getText().equals(index)) return null;
        var stride = add.expression(1);
        if (!(stride instanceof Splc.IntegerLiteralContext || stride instanceof Splc.NameExprContext)
                || index.equals(stride.getText())) return null;
        if (stride instanceof Splc.NameExprContext) stableNames.add(stride.getText());

        // No shadowing, early exits, short-circuit splits or hidden assignments.
        // Avoid keeping extra values live across non-inlined calls.
        int size = 0;
        for (int i = 0; i < body.size()-1; ++i) {
            var stmt = body.get(i);
            if (hasCall(stmt, canInline)) return null;
            if (stmt.ifStatement() != null) {
                // A private scalar update will be lowered to a select by
                // FunctionGenerator. Never group a branch that changes control.
                var test = stmt.ifStatement();
                if (!straight(test.expression()) || hasCall(test, ignored -> false)) return null;
                for (var arm : test.block()) {
                    if (arm.statement().size() != 1) return null;
                    var s = arm.statement(0).expressionStatement();
                    if (s == null || !(s.expression() instanceof Splc.AssignExprContext a)
                            || !(a.expression(0) instanceof Splc.NameExprContext id)
                            || stableNames.contains(id.getText())
                            || !IRGenerator.speculative(a.expression(1))) return null;
                }
                // Branch targets must be visible outside the group. Read-only
                // temporaries used by the condition may be local to a lane.
                for (var other : body) {
                    String local;
                    if (other.localVarDef()!=null)
                        local = other.localVarDef().variableDecl().Identifier().getText();
                    else if (other.expressionStatement()!=null &&
                            other.expressionStatement().expression() instanceof Splc.AssignExprContext set)
                        local = set.expression(0).getText();
                    else continue;
                    // A conditional overwrite after a sequential update is
                    // often a predictable reset with a long dependency chain.
                    for (var arm : test.block()) {
                        var a = (Splc.AssignExprContext)arm.statement(0).expressionStatement().expression();
                        if (a.expression(0).getText().equals(local)) return null;
                    }
                }
            } else if (stmt.expressionStatement() != null) {
                var expr = stmt.expressionStatement().expression();
                if (expr instanceof Splc.AssignExprContext a) {
                    String lhs = a.expression(0).getText();
                    if (a.expression(0) instanceof Splc.ParenExprContext ||
                            stableNames.contains(lhs) ||
                            !straight(a.expression(0)) || !straight(a.expression(1))) return null;
                } else if (!straight(expr)) return null;
            } else if (stmt.localVarDef() != null) {
                var decl = stmt.localVarDef().variableDecl();
                String id = decl.Identifier().getText();
                if (decl.type().INT() == null || !decl.arrayDimension().isEmpty()
                        || stableNames.contains(id)
                        || stmt.localVarDef().expression() == null || !straight(stmt)) return null;
            } else return null;
            // Count tokens so a longer variable name cannot disable grouping.
            size += stmt.getSourceInterval().length();
        }
        if (size > 120) return null;
        return new CountedLoop(index, bound, op == Splc.LE || op == Splc.GE, stride, down, body,
                size <= 64 ? 4 : 2);
    }

    private static boolean collectBound(Splc.ExpressionContext e, Set<String> names) {
        if (e instanceof Splc.IntegerLiteralContext) return true;
        if (e instanceof Splc.NameExprContext) {
            names.add(e.getText());
            return true;
        }
        if (e instanceof Splc.ParenExprContext p) return collectBound(p.expression(),names);
        return e instanceof Splc.BinaryExprContext b &&
                (b.op.getType()==Splc.PLUS || b.op.getType()==Splc.MINUS || b.op.getType()==Splc.MUL)
                && collectBound(b.expression(0),names) && collectBound(b.expression(1),names);
    }

    // Separate stores through pointers from private scalar updates.
    boolean writesMemory() {
        for (var stmt : statements) {
            var s = stmt.expressionStatement();
            if (s != null && s.expression() instanceof Splc.AssignExprContext a
                    && !(a.expression(0) instanceof Splc.NameExprContext)) return true;
        }
        return false;
    }

    private static boolean hasCall(ParseTree tree, Predicate<String> canInline) {
        if (tree instanceof Splc.CallExprContext call && !canInline.test(call.Identifier().getText()))
            return true;
        for (int i = 0; i < tree.getChildCount(); ++i)
            if (hasCall(tree.getChild(i), canInline)) return true;
        return false;
    }

    private static boolean straight(ParseTree tree) {
        if (tree instanceof Splc.AssignExprContext || tree instanceof Splc.LogicalExprContext) return false;
        for (int i = 0; i < tree.getChildCount(); ++i)
            if (!straight(tree.getChild(i))) return false;
        return true;
    }
}
