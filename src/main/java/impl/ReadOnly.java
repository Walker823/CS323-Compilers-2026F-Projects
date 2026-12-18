package impl;

import generated.Splc;
import generated.SplcBaseVisitor;
import java.util.*;
import impl.IrFunction.*;

/** Conservative module scan before generating any function, including later writers. */
final class ReadOnly extends SplcBaseVisitor<Void> {
    private final Set<String> globals = new HashSet<>();
    private final Map<String, List<Splc.ParameterContext>> parameters = new HashMap<>();

    static Set<String> find(Splc.ProgramContext program) {
        ReadOnly scan = new ReadOnly();
        for (var def : program.globalDef()) {
            if (def.globalVarDef() != null) {
                var decl = def.globalVarDef().variableDecl();
                scan.globals.add("@spl." + decl.Identifier().getText());
            }
            var fn = def.functionDef();
            if (fn != null && fn.parameterList() != null) {
                scan.parameters.put(fn.Identifier().getText(), fn.parameterList().parameter());
            }
        }
        if (!scan.globals.isEmpty()) scan.visit(program);
        return scan.globals;
    }

    // SPL has no pointers. Only an array or subarray argument can escape by reference.
    // A shadowing local of the same name may conservatively exclude a global.
    private void exclude(Splc.ExpressionContext e) {
        while (true) {
            if (e instanceof Splc.ParenExprContext p) e = p.expression();
            else if (e instanceof Splc.SubscriptExprContext s) e = s.expression(0);
            else if (e instanceof Splc.MemberExprContext m) e = m.expression();
            else break;
        }
        if (e instanceof Splc.NameExprContext v) {
            String name = "@spl." + v.Identifier().getText();
            globals.remove(name);
        }
    }

    @Override public Void visitAssignExpr(Splc.AssignExprContext e) {
        exclude(e.expression(0));
        return visitChildren(e);
    }

    @Override public Void visitCallExpr(Splc.CallExprContext e) {
        var params = parameters.get(e.Identifier().getText());
        if (params != null && e.argumentList() != null) {
            var args = e.argumentList().expression();
            for (int n = 0; n < Math.min(params.size(), args.size()); n++) {
                if (!params.get(n).variableDecl().arrayDimension().isEmpty()) exclude(args.get(n));
            }
        }
        return visitChildren(e);
    }

    static void fold(IrFunction ir, Set<String> roots) {
        if (roots.isEmpty()) return;
        Map<String, String> base = new HashMap<>(), constants = new HashMap<>();
        ir.forEach(i -> {
            if (i.op == Op.GEP) base.put(i.result, i.args.get(0));
        });
        ir.forEach(i -> {
            if (i.op == Op.LOAD && i.type.equals("i32")
                    && roots.contains(IrFunction.resolve(base, i.args.get(0)))) constants.put(i.result, "0");
        });
        ir.substitute(constants);
    }
}
