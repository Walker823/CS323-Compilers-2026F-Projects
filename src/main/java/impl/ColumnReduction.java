package impl;

import generated.Splc;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Prove independence in the column direction before interchanging the
// two inner loops. A group either produces consecutive destinations or
// adds all its lanes to a single wrapping integer reduction.
record ColumnReduction(String column, Splc.ExpressionContext columns,
                       String depth, boolean localDepth, Splc.ExpressionContext length,
                       Splc.SubscriptExprContext row, String matrix,
                       String destination, String lastValue, String total) {
    private static Splc.AssignExprContext assignment(Splc.StatementContext s) {
        if (s.expressionStatement()!=null &&
            s.expressionStatement().expression() instanceof Splc.AssignExprContext a) return a;
        return null;
    }

    private static String zero(Splc.StatementContext line) {
        var d = line.localVarDef();
        if (d!=null && d.variableDecl().type().INT()!=null && d.variableDecl().arrayDimension().isEmpty()
                && d.expression()!=null && d.expression().getText().equals("0"))
            return d.variableDecl().Identifier().getText();
        var a = assignment(line);
        return a!=null && a.expression(0) instanceof Splc.NameExprContext
                && a.expression(1).getText().equals("0") ? a.expression(0).getText() : null;
    }

    private static boolean fixed(Splc.ExpressionContext e, Set<String> writes) {
        return e instanceof Splc.IntegerLiteralContext ||
                e instanceof Splc.NameExprContext && !writes.contains(e.getText());
    }

    private static Splc.SubscriptExprContext rowOf(Splc.ExpressionContext e,String index) {
        if (e instanceof Splc.SubscriptExprContext element && element.expression(1).getText().equals(index)
                && element.expression(0) instanceof Splc.SubscriptExprContext r
                && r.expression(0) instanceof Splc.NameExprContext) return r;
        return null;
    }

    static ColumnReduction match(Splc.WhileStatementContext loop) {
        if (!(loop.expression() instanceof Splc.BinaryExprContext test) || test.op.getType()!=Splc.LT
                || !(test.expression(0) instanceof Splc.NameExprContext col)) return null;
        List<Splc.StatementContext> body = loop.block().statement();
        int n = body.size();
        if (n!=3 && n!=5 && n!=6) return null;
        String j = col.getText();
        var step = assignment(body.get(n-1));
        if (step==null || !step.expression(0).getText().equals(j)
                || !step.expression(1).getText().equals(j+"+1")) return null;
        boolean output = n!=3;
        int inner = output ? 2 : 1;
        if (body.get(inner).whileStatement()==null) return null;
        var p = CountedLoop.match(body.get(inner).whileStatement(), ignored -> false);
        if (p==null || p.decreasing() || p.inclusive() || !p.stride().getText().equals("1")
                || p.statements().size()!=2) return null;
        var update = assignment(p.statements().get(0));
        if (update==null || !(update.expression(0) instanceof Splc.NameExprContext sum)
                || !(update.expression(1) instanceof Splc.BinaryExprContext add)
                || add.op.getType()!=Splc.PLUS || !add.expression(0).getText().equals(sum.getText())
                || !(add.expression(1) instanceof Splc.BinaryExprContext product)
                || product.op.getType()!=Splc.MUL) return null;
        String k = p.index(), s = sum.getText();
        int reset = output && k.equals(zero(body.get(1))) ? 1 : 0;
        if (!k.equals(zero(body.get(reset))) || output && !s.equals(zero(body.get(1-reset)))) return null;
        Set<String> writes = new HashSet<>();
        if (!writes.add(j) || !writes.add(k) || !writes.add(s)) return null;
        var left = rowOf(product.expression(0),k);
        var right = rowOf(product.expression(1),j);
        if (left==null || right==null || !right.expression(1).getText().equals(k)) return null;
        String dest=null, last=null, total=output ? null : s;
        if (output) {
            var save = assignment(body.get(3));
            if (save==null || !save.expression(1).getText().equals(s)) return null;
            var destRow = rowOf(save.expression(0),j);
            if (destRow==null || !destRow.expression(1).getText().equals(left.expression(1).getText())) return null;
            dest = destRow.expression(0).getText();
            if (dest.equals(left.expression(0).getText()) || dest.equals(right.expression(0).getText())) return null;
            if (body.get(1-reset).localVarDef()==null) last=s;
            if (n==6) {
                var fold = assignment(body.get(4));
                if (fold==null || !(fold.expression(0) instanceof Splc.NameExprContext target)
                        || !(fold.expression(1) instanceof Splc.BinaryExprContext plus) || plus.op.getType()!=Splc.PLUS
                        || !plus.expression(0).getText().equals(target.getText())
                        || !(plus.expression(1).getText().equals(s)
                          || plus.expression(1).getText().equals(save.expression(0).getText()))) return null;
                total=target.getText();
                if (!writes.add(total)) return null;
            }
        }
        if (!fixed(test.expression(1),writes) || !fixed(p.limit(),writes) || !fixed(left.expression(1),writes))
            return null;
        return new ColumnReduction(j,test.expression(1),k,body.get(reset).localVarDef()!=null,
                p.limit(),left,right.expression(0).getText(),dest,last,total);
    }
}
