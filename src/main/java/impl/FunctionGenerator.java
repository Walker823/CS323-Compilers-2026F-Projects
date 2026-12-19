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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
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
    private final Arithmetic arithmetic = new Arithmetic(this::pure);
    private final Map<String, String> expressions = new HashMap<>();
    private final Set<String> scalarSlots = new HashSet<>();
    private final Map<String, Value> known = new HashMap<>();
    // Unlike scalar slots, two different addresses can refer to the same
    // array element. Only forward exact matches until the next possible write.
    private final Map<String, Value> memory = new HashMap<>();
    private final Map<String, String> fieldBase = new HashMap<>();
    private final Map<String, String> elementBase = new HashMap<>();
    private final Map<String, Integer> offsets = new HashMap<>();
    private final Map<String, Integer> upperBounds = new HashMap<>();
    private boolean nonnegativeIndex;
    private Integer groupInitial;
    private final Map<Integer,Address> groupResidues = new java.util.LinkedHashMap<>();
    private final Map<Integer,Value> residueSeeds = new HashMap<>();
    private final Map<Address,Integer> recurrence = new HashMap<>();
    private final Map<String, List<String>> sums = new HashMap<>();
    private final Map<String, Value> dirty = new java.util.LinkedHashMap<>();

    private String pure(String instruction) {
        return expressions.computeIfAbsent(instruction, this::result);
    }

    private final Map<String, Splc.BlockContext> inline;
    private final Scope globals;
    private String groupIndex;
    private Value groupStart;
    private int maxLane;
    private final Map<Splc.BinaryExprContext, Value> invariant = new HashMap<>();
    private final List<Address> parameterSlots = new ArrayList<>();
    private String restart;
    private Splc.IfStatementContext baseCase;
    private Splc.BlockContext recursiveBody;
    private int expansionDepth;

    FunctionGenerator(Function function, Scope globals, Map<String, IrType.Struct> structs,
                      Map<String, Splc.BlockContext> inline) {
        this.globals = globals;
        this.inline = inline;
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
            parameterSlots.add(address);
        }

        if (function.returnType() == INT && function.parameters().stream().allMatch(p -> p.type() == INT)
                && hasTailCall(block)) {
            restart = label("recur");
            jump(restart);
            startBlock(restart);
        } else if (!block.statement().isEmpty() && function.returnType() == INT
                && function.parameters().stream().allMatch(p -> p.type() == INT)) {
            var guard = block.statement(0).ifStatement();
            if (guard != null && guard.ELSE() == null && guard.getSourceInterval().length() <= 24
                    && guard.block(0).statement().size() == 1
                    && guard.block(0).statement(0).returnStatement() != null
                    && IRGenerator.speculative(guard.expression())
                    && IRGenerator.speculative(guard.block(0).statement(0).returnStatement().expression()))
                baseCase = guard;
            if (baseCase != null && canExpand(block)) recursiveBody = block;
        }
        // The parameters and outermost body share the function scope.
        emitStatements(block);
        if (!terminated) {
            terminate("unreachable");
        }
        return "define dso_local " + function.returnType().llvm() + " " + function.ir() + "(" + parameters + ") {\n"
                + "entry:\n" + new LocalFlow().promote(LiveCode.retain(allocas.toString() + body, scalarSlots),
                        scalarSlots, nextTemporary) + "}\n";
    }

    // A small function with one early return and a straight continuation can
    // inline a bounded extra level. All other recursive edges remain calls.
    private boolean canExpand(Splc.BlockContext block) {
        var stmts = block.statement();
        if (stmts.size() < 2 || block.getSourceInterval().length() > 80
                || stmts.get(stmts.size()-1).returnStatement() == null) return false;
        for (int i = 1; i < stmts.size()-1; ++i) {
            var d = stmts.get(i).localVarDef();
            if (d == null || d.expression() == null || d.variableDecl().type().INT() == null
                    || !d.variableDecl().arrayDimension().isEmpty()) return false;
        }
        return countCalls(block) <= 3;
    }

    private int countCalls(org.antlr.v4.runtime.tree.ParseTree tree) {
        int count = tree instanceof Splc.CallExprContext ? 1 : 0;
        for (int i=0; i<tree.getChildCount(); ++i) count += countCalls(tree.getChild(i));
        return count;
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
            // A pending write to a local int is dead when its scope ends.
            scope.discardLocals(dirty);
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

    private boolean hasTailCall(org.antlr.v4.runtime.tree.ParseTree node) {
        if (node instanceof Splc.ReturnStatementContext r) {
            return r.expression() instanceof Splc.CallExprContext call
                    && function.ir().equals("@spl." + call.Identifier().getText());
        }
        for (int i = 0; i < node.getChildCount(); ++i)
            if (hasTailCall(node.getChild(i))) return true;
        return false;
    }

    @Override
    public Operand visitReturnStatement(Splc.ReturnStatementContext ctx) {
        if (restart != null && ctx.expression() instanceof Splc.CallExprContext call
                && scope.resolve(call.Identifier().getText()) == function) {
            // Evaluate all actuals before rebinding any formal (parallel copy).
            List<Value> next = new ArrayList<>();
            if (call.argumentList() != null)
                for (var arg : call.argumentList().expression()) next.add(value(visit(arg)));
            dirty.clear();
            for (int i = 0; i < next.size(); ++i) store(parameterSlots.get(i), next.get(i));
            jump(restart);
            return null;
        }
        Value result = value(visit(ctx.expression()));
        terminate("ret " + result.typed());
        return null;
    }

    @Override
    public Operand visitIfStatement(Splc.IfStatementContext ctx) {
        if (selectAssignments(ctx)) return null;
        String thenBlock = label("if.then");
        String merge = label("if.end");
        boolean hasElse = ctx.ELSE() != null;
        String elseBlock = hasElse ? label("if.else") : merge;
        branchOn(ctx.expression(), thenBlock, elseBlock);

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

    private Splc.AssignExprContext singleAssignment(Splc.BlockContext block) {
        if (block.statement().size() != 1) return null;
        var s = block.statement(0).expressionStatement();
        if (s == null || !(s.expression() instanceof Splc.AssignExprContext a)
                || !(a.expression(0) instanceof Splc.NameExprContext n)
                || !(scope.resolve(n.getText()) instanceof Address slot)
                || !scalarSlots.contains(slot.ir())
                || !IRGenerator.speculative(a.expression(1))) return null;
        return a;
    }

    // Evaluate the guard once. Neither arm can call, modify memory, divide
    // or access a subscript. Capture both old values before making updates.
    private boolean selectAssignments(Splc.IfStatementContext ctx) {
        var yes = singleAssignment(ctx.block(0));
        if (yes == null) return false;
        var no = ctx.ELSE() == null ? null : singleAssignment(ctx.block(1));
        if (no == null && ctx.ELSE() != null) return false;
        Address x = (Address)visit(yes.expression(0)), y = no == null ? x : (Address)visit(no.expression(0));
        if (x.equals(y) && groupIndex == null) return false;
        String test = condition(ctx.expression());
        if (x.equals(y) && groupIndex != null) {
            // If both arms change x by a delta, select the delta before
            // adding it. The comparisons no longer depend on earlier sums.
            var left = deltaExpression(yes);
            var right = no == null ? null : deltaExpression(no);
            if (left != null && (no == null || right != null)) {
                Value d = choose(test, delta(left), right == null ? new Value(INT,"0") : delta(right));
                store(x,integerBinary("add",value(x),d));
                return true;
            }
        }
        Value a = value(visit(yes.expression(1))), b = no == null ? value(x) : value(visit(no.expression(1)));
        if (x.equals(y)) {
            store(x, choose(test, a, b));
            return true;
        }
        Value oldX = value(x), oldY = value(y);
        store(x, choose(test, a, oldX));
        store(y, choose(test, oldY, b));
        return true;
    }

    private Splc.BinaryExprContext deltaExpression(Splc.AssignExprContext a) {
        if (a.expression(1) instanceof Splc.BinaryExprContext b
                && (b.op.getType()==Splc.PLUS || b.op.getType()==Splc.MINUS)
                && b.expression(0).getText().equals(a.expression(0).getText())) return b;
        return null;
    }

    private Value delta(Splc.BinaryExprContext b) {
        Value amount = value(visit(b.expression(1)));
        return b.op.getType()==Splc.PLUS ? amount : integerBinary("sub",new Value(INT,"0"),amount);
    }

    private Value choose(String bit, Value yes, Value no) {
        if (bit.equals("true")) return yes;
        if (bit.equals("false")) return no;
        if (yes.equals(no)) return yes;
        return new Value(INT, pure("select i1 " + bit + ", " + yes.typed() + ", " + no.typed()));
    }

    @Override
    public Operand visitWhileStatement(Splc.WhileStatementContext ctx) {
        var columns = ColumnReduction.match(ctx);
        if (columns!=null) emitColumns(columns);
        CountedLoop loopPlan = CountedLoop.match(ctx,
                name -> scope.resolve(name) instanceof Function f && inline.containsKey(f.ir())
                        && !IRGenerator.containsLoop(inline.get(f.ir())));
        if (loopPlan != null && emitGroups(loopPlan)) return null;
        // Also handles the tail of a grouped loop (possibly zero iterations).
        String loop = label("while.body");
        String exit = label("while.end");
        // Rotate small tests so the back edge can reuse the body's last values.
        // Keep one shared test block for large expressions to limit code growth.
        if (ctx.expression() instanceof Splc.LogicalExprContext logic && logic.op.getType() == Splc.AND
                && logic.expression(1) instanceof Splc.BinaryExprContext last
                && ctx.block().getSourceInterval().length() <= 36
                && ctx.expression().getSourceInterval().length() <= 32
                && ctx.block().statement().stream().allMatch(s -> s.expressionStatement() != null)) {
            // Emit four guarded copies, checking both predicates before every
            // body. Only the right guard with a unique incoming edge can use
            // the previous values. The shared guard at the back edge cannot.
            String test = label("while.guard");
            branchOn(logic.expression(0), test, exit);
            startBlock(test);
            branch(condition(last), loop, exit);
            int copies = 4;
            for (int i = 0; i < copies; ++i) {
                startBlock(loop);
                visit(ctx.block());
                if (terminated) break;
                if (i + 1 == copies) branchOn(logic.expression(0), test, exit);
                else {
                    String rhs = label("while.next");
                    branch(condition(logic.expression(0)), rhs, exit);
                    startBlock(rhs, true);
                    loop = label("while.body");
                    branch(condition(last), loop, exit);
                }
            }
            startBlock(exit);
            return null;
        }
        boolean rotate = ctx.expression().getSourceInterval().length() <= 32;
        String conditionBlock = rotate ? null : label("while.cond");
        if (!rotate) {
            jump(conditionBlock);
            startBlock(conditionBlock);
        }
        branchOn(ctx.expression(), loop, exit);

        startBlock(loop);
        visit(ctx.block());
        if (!terminated) {
            if (rotate) branchOn(ctx.expression(), loop, exit);
            else jump(conditionBlock);
        }
        startBlock(exit);
        return null;
    }

    private Address privateInt(String name) {
        return scope.resolve(name) instanceof Address a && scalarSlots.contains(a.ir()) ? a : null;
    }

    private Address ownedMatrix(String name) {
        if (scope.resolve(name) instanceof Address a && !a.ir().startsWith("%arg")
                && a.type() instanceof IrType.Array outer && outer.element() instanceof IrType.Array row
                && row.element()==INT) return a;
        return null;
    }

    // Two independent groups of four columns share a broadcast per depth.
    // The original loop remains below this one to finish a partial group.
    private void emitColumns(ColumnReduction p) {
        Address j=privateInt(p.column()), b=ownedMatrix(p.matrix());
        Address c=p.destination()==null ? null : ownedMatrix(p.destination());
        Address total=p.total()==null ? null : privateInt(p.total());
        Address last=p.lastValue()==null ? null : privateInt(p.lastValue());
        Address k=p.localDepth() ? null : privateInt(p.depth());
        if (j==null || b==null || ownedMatrix(p.row().expression(0).getText())==null
                || p.destination()!=null && c==null || p.total()!=null && total==null
                || p.lastValue()!=null && last==null || !p.localDepth() && k==null
                || !stable(p.columns(),Set.of()) || !stable(p.length(),Set.of())
                || !stable(p.row().expression(1),Set.of())) return;
        Value columns=value(visit(p.columns())), length=value(visit(p.length()));
        Value row=value(visit(p.row().expression(1)));
        String room=result("sub i64 "+result("sext "+columns.typed()+" to i64")+", 7");
        String top=label("columns"), dot=label("depth"), save=label("columns.save"), done=label("columns.tail");
        String positive=result("icmp sgt "+length.typed()+", 0");
        branch(groupFits(value(j),"slt",room),top,done);
        startBlock(top);
        Value column=value(j);
        String a=((Address)visit(p.row())).ir();
        String first=pure("getelementptr "+b.type().llvm()+", "+b.typed()+", i32 0, i32 0, "+column.typed());
        branch(positive,dot,save);
        startBlock(dot);
        String next=temporary();
        String depth=result("phi i32 [ 0, %"+top+" ], [ "+next+", %"+dot+" ]");
        String[] updated={temporary(),temporary()};
        String[] acc=new String[2];
        for (int v=0;v<2;++v)
            acc[v]=result("phi <4 x i32> [ zeroinitializer, %"+top+" ], [ "+updated[v]+", %"+dot+" ]");
        String lhs=result("getelementptr i32, ptr "+a+", i32 "+depth);
        String scalar=result("load i32, ptr "+lhs+", align 4");
        String head=result("insertelement <4 x i32> poison, i32 "+scalar+", i32 0");
        String wide=result("shufflevector <4 x i32> "+head+", <4 x i32> poison, <4 x i32> zeroinitializer");
        String rhs=result("getelementptr "+((IrType.Array)b.type()).element().llvm()+", ptr "+first+", i32 "+depth);
        for (int v=0;v<2;++v) {
            String ptr=v==0 ? rhs : result("getelementptr i32, ptr "+rhs+", i32 4");
            String vector=result("load <4 x i32>, ptr "+ptr+", align 4");
            String product=result("mul <4 x i32> "+wide+", "+vector);
            emit(updated[v]+" = add <4 x i32> "+product+", "+acc[v]);
        }
        emit(next+" = add i32 "+depth+", 1");
        branch(result("icmp slt i32 "+next+", "+length.ir()),dot,save);
        startBlock(save);
        for (int v=0;v<2;++v)
            acc[v]=result("phi <4 x i32> [ zeroinitializer, %"+top+" ], [ "+updated[v]+", %"+dot+" ]");
        if (c!=null) {
            String out=result("getelementptr "+c.type().llvm()+", "+c.typed()+", i32 0, "+row.typed()+", "+column.typed());
            emit("store <4 x i32> "+acc[0]+", ptr "+out+", align 4");
            String other=result("getelementptr i32, ptr "+out+", i32 4");
            emit("store <4 x i32> "+acc[1]+", ptr "+other+", align 4");
        }
        if (total!=null) {
            String combined=result("add <4 x i32> "+acc[0]+", "+acc[1]);
            store(total,integerBinary("add",value(total),horizontalSum(combined)));
        }
        if (last!=null) store(last,new Value(INT,result("extractelement <4 x i32> "+acc[1]+", i32 3")));
        if (k!=null) store(k,choose(positive,length,number(0)));
        store(j,integerBinary("add",column,number(8)));
        branch(groupFits(value(j),"slt",room),top,done);
        startBlock(done);
    }

    // Return true if the entire iteration space was covered.
    private boolean emitGroups(CountedLoop plan) {
        Address index = (Address) scope.resolve(plan.index());
        if (!scalarSlots.contains(index.ir())) return false;
        for (var stmt : plan.statements()) {
            if (stmt.ifStatement() != null) {
                if (!plan.stride().getText().equals("1")) return false;
                for (var arm : stmt.ifStatement().block())
                    if (singleAssignment(arm) == null) return false;
            }
        }
        // i++ with a strict signed upper bound cannot wrap. For a reverse
        // traversal a nonnegative lower bound constrains each executed lane.
        var initial = known.get(index.ir());
        Integer lo = initial == null ? null : Arithmetic.literal(initial.ir());
        groupInitial = lo;
        Integer endLiteral = Arithmetic.literal(plan.limit().getText());
        nonnegativeIndex = plan.decreasing() ? endLiteral != null && endLiteral >= 0
                : lo != null && lo >= 0 && (!plan.inclusive() ||
                  endLiteral != null && endLiteral < Integer.MAX_VALUE);
        recurrence.clear();
        if (!stable(plan.limit(), Set.of()) || !stable(plan.stride(), Set.of())) return false;
        if (summarizeScalar(plan,index)) return true;
        if (plan.stride().getText().equals("1") && known.containsKey(index.ir())
                && plan.limit() instanceof Splc.IntegerLiteralContext) {
            Integer from = Arithmetic.literal(known.get(index.ir()).ir());
            Integer end = Arithmetic.literal(plan.limit().getText());
            if (from != null && end != null && fixedGroups(plan, index, from, end)) return true;
        }
        prepareGroup(plan);
        // Specialize dynamic private seeds only behind a run-time interval
        // check. If the interval is not satisfied, use the scalar loop.
        String rangeGuard = null;
        if (nonnegativeIndex && !plan.decreasing() && plan.stride().getText().equals("1")
                && plan.statements().size()<=5 && !plan.writesMemory()) {
            for (var guard : inferRecurrences(plan,true).entrySet()) {
                String test=result("icmp ule "+value(guard.getKey()).typed()+", "+guard.getValue());
                rangeGuard=rangeGuard==null ? test : result("and i1 "+rangeGuard+", "+test);
            }
        }
        // The limit and step are private and stable. Compare the starting
        // index to a widened threshold, computed once before entering.
        Value bound = value(visit(plan.limit()));
        Value step = value(visit(plan.stride()));
        if (plan.stride() instanceof Splc.NameExprContext)
            step = new Value(INT, result("freeze " + step.typed()));
        boolean unit = step.ir().equals("1");
        int width = plan.width();
        if (width == 4 && (!unit || vectorAccumulator(plan) != null || canPack(plan)
                || simpleReduction(plan) != null)) width = 8;
        if (unit && nonnegativeIndex && groupInitial!=null && groupInitial>=0 && !plan.writesMemory()
                && plan.statements().size()==2 && !plan.decreasing()) {
            int period=smallPeriod(plan.statements().get(0),plan.index());
            if (period>1 && width%period!=0) width=period;
        }
        String distance = Integer.toString(width - 1);
        if (!unit) {
            String extended = result("sext " + step.typed() + " to i64");
            distance = result("mul i64 " + extended + ", " + distance);
        }
        String limit = result("sext " + bound.typed() + " to i64");
        String threshold = result((plan.decreasing() ? "add" : "sub") + " i64 " + limit + ", " + distance);
        String predicate = (plan.decreasing() ? "sg" : "sl") + (plan.inclusive() ? "e" : "t");
        String bodyLabel = label("group.body"), tail = label("group.tail");
        String fits = groupFits(value(index), predicate, threshold);
        if (rangeGuard!=null) fits=result("and i1 "+fits+", "+rangeGuard);
        if (!unit) {
            String positive = result("icmp sgt " + step.typed() + ", 0");
            fits = result("and i1 " + positive + ", " + fits);
        }
        if (unit && !plan.decreasing() && nonnegativeIndex && groupInitial!=null) {
            for (var s : plan.statements()) collectModuli(s,plan.index(),width);
            groupResidues.forEach((d,slot) -> store(slot,number(groupInitial%d)));
        }
        var vector = unit && width%4==0 ? carriedSum(plan) : null;
        String entry=currentBlock;
        branch(fits, bodyLabel, tail);
        startBlock(bodyLabel);
        String partial = vector==null ? null : carryVector(plan,index,width,entry);
        groupResidues.forEach((d,slot) -> residueSeeds.put(d,value(slot)));
        if (vector==null) emitLanes(plan, index, value(index), step, unit, width);
        for (var residue : groupResidues.entrySet())
            store(residue.getValue(),shiftResidue(residue.getKey(),width));
        residueSeeds.clear();
        groupResidues.clear();
        invariant.clear();
        // Check the updated i32 index, including any wrap on the last step.
        branch(groupFits(value(index), predicate, threshold), bodyLabel, tail);
        startBlock(tail);
        if (vector!=null) {
            String sum=result("phi <4 x i32> [ zeroinitializer, %"+entry+" ], [ "+partial+", %"+bodyLabel+" ]");
            store(vector,integerBinary("add",value(vector),horizontalSum(sum)));
        }
        return false;
    }

    // One update and one unit step. Only expressions over private integers
    // are evaluated symbolically. A strict bound makes the final index exact.
    private boolean summarizeScalar(CountedLoop p, Address index) {
        if (p.inclusive() || !p.stride().getText().equals("1") || p.statements().size()!=2) return false;
        var line = p.statements().get(0).expressionStatement();
        if (line == null || !(line.expression() instanceof Splc.AssignExprContext a)
                || !(a.expression(0) instanceof Splc.NameExprContext id)
                || !(scope.resolve(id.getText()) instanceof Address dest) || !scalarSlots.contains(dest.ir()))
            return false;
        var rhs = a.expression(1);
        String target = id.getText();
        // Peel the chain s + term - term ... . Setting s to zero then
        // evaluates the net change, with the signs in their original order.
        int degree = 0;
        var head = rhs;
        while (head instanceof Splc.BinaryExprContext b
                && (b.op.getType()==Splc.PLUS || b.op.getType()==Splc.MINUS)) {
            int d = degree(b.expression(1),p.index(),target);
            if (d<0) break;
            degree = Math.max(degree,d);
            head = b.expression(0);
        }
        boolean additive = head!=rhs && head.getText().equals(target);
        if (!additive) degree = degree(rhs,target,p.index());
        if (degree < 0 || degree > (additive ? 2 : 1)) return false;

        Value start = value(index), end = value(visit(p.limit()));
        String active = result("icmp " + (p.decreasing() ? "sgt " : "slt ") + start.typed() + ", " + end.ir());
        Value stop = choose(active,end,start);
        // The signed span can require 33 bits, but the unsigned count fits i32.
        Value count = integerBinary("sub",p.decreasing() ? start : stop,p.decreasing() ? stop : start);
        Value seed = value(dest);
        if (additive) {
            known.put(dest.ir(),number(0));
            Value total = sumDifferences(rhs,index,start,p.decreasing(),degree,count);
            store(dest,integerBinary("add",seed,total));
        } else {
            Value bias = probe(rhs,dest,number(0));
            Value slope = integerBinary("sub",probe(rhs,dest,number(1)),bias);
            applyRepeated(dest,seed,slope,bias,count);
        }
        store(index,stop);
        return true;
    }

    private int degree(Splc.ExpressionContext e, String variable, String forbidden) {
        if (e instanceof Splc.IntegerLiteralContext) return 0;
        if (e instanceof Splc.NameExprContext n) {
            if (n.getText().equals(forbidden) || !(scope.resolve(n.getText()) instanceof Address v)
                    || !scalarSlots.contains(v.ir())) return -1;
            return n.getText().equals(variable) ? 1 : 0;
        }
        if (e instanceof Splc.ParenExprContext p) return degree(p.expression(),variable,forbidden);
        if (e instanceof Splc.UnaryExprContext u && u.op.getType()!=Splc.NOT)
            return degree(u.expression(),variable,forbidden);
        // Hoist only pure, single-return leaves with invariant arguments.
        if (e instanceof Splc.CallExprContext c && scope.resolve(c.Identifier().getText()) instanceof Function f) {
            var block = inline.get(f.ir());
            if (block==null || block.statement().size()!=1 || f.parameters().stream().anyMatch(p -> p.type()!=INT)
                    || !IRGenerator.speculative(block.statement(0).returnStatement().expression())) return -1;
            if (c.argumentList()!=null) for (var arg : c.argumentList().expression())
                if (degree(arg,variable,forbidden)!=0) return -1;
            return 0;
        }
        if (!(e instanceof Splc.BinaryExprContext b)) return -1;
        int l = degree(b.expression(0),variable,forbidden), r = degree(b.expression(1),variable,forbidden);
        if (l<0 || r<0) return -1;
        return switch (b.op.getType()) {
            case Splc.PLUS, Splc.MINUS -> Math.max(l,r);
            case Splc.MUL -> l+r;
            case Splc.DIV, Splc.MOD -> {
                Integer divisor = Arithmetic.literal(b.expression(1).getText());
                yield l==0 && b.expression(1) instanceof Splc.IntegerLiteralContext
                        && divisor!=null && divisor>0 ? 0 : -1;
            }
            default -> -1;
        };
    }

    private Value number(int x) { return new Value(INT,Integer.toString(x)); }

    private Value probe(Splc.ExpressionContext expression, Address variable, Value x) {
        Value saved = known.put(variable.ir(),x);
        try { return value(visit(expression)); }
        finally { known.put(variable.ir(),saved); }
    }

    // The sum over n equally spaced values is
    // n*f0 + C(n,2)*(f1-f0) + C(n,3)*(f2-2*f1+f0).
    // Differences use the source i32 arithmetic, even across wraparound.
    private Value sumDifferences(Splc.ExpressionContext e, Address slot, Value start,
                                 boolean down, int degree, Value n) {
        Value f0 = probe(e,slot,start);
        Value total = integerBinary("mul",n,f0);
        if (degree==0) return total;
        Value f1 = probe(e,slot,integerBinary("add",start,number(down ? -1 : 1)));
        Value diff = integerBinary("sub",f1,f0);
        String wide = result("zext " + n.typed() + " to i64");
        String prev = result("sub i64 " + wide + ", 1");
        String pair = result("mul i64 " + wide + ", " + prev);
        String half = result("lshr i64 " + pair + ", 1");
        Value pairs = new Value(INT,result("trunc i64 " + half + " to i32"));
        total = integerBinary("add",total,integerBinary("mul",pairs,diff));
        if (degree==1) return total;
        Value f2 = probe(e,slot,integerBinary("add",start,number(down ? -2 : 2)));
        Value curvature = integerBinary("sub",integerBinary("sub",f2,f1),diff);
        // C(n,2)*(n-2) can exceed 64 bits. Divide the pair count first.
        // If it has a remainder, n-2 must be divisible by three.
        String q = result("udiv i64 " + half + ", 3");
        String r = result("urem i64 " + half + ", 3");
        String factor = result("sub i64 " + wide + ", 2");
        String part = result("mul i64 " + q + ", " + factor);
        String third = result("udiv i64 " + factor + ", 3");
        String rest = result("mul i64 " + r + ", " + third);
        String triples = result("add i64 " + part + ", " + rest);
        Value c3 = new Value(INT,result("trunc i64 " + triples + " to i32"));
        return integerBinary("add",total,integerBinary("mul",curvature,c3));
    }

    // Consume the count from low bits upward. Squaring f(x)=a*x+b gives
    // a*a*x + (a+1)*b. Only private slots are visible across these edges.
    private void applyRepeated(Address x,Value seed,Value slope,Value bias,Value n) {
        if (slope.ir().equals("1")) {
            store(x,integerBinary("add",seed,integerBinary("mul",bias,n)));
            return;
        }
        if (slope.ir().equals("0")) {
            store(x,choose(result("icmp ne " + n.typed() + ", 0"),bias,seed));
            return;
        }
        Address a=allocate(INT), b=allocate(INT), bits=allocate(INT);
        store(a,slope);
        store(b,bias);
        store(bits,n);
        String loop=label("repeat"), done=label("repeat.done");
        branch(result("icmp ne " + n.typed() + ", 0"),loop,done);
        startBlock(loop);
        Value m=value(a), c=value(b), old=value(x), left=value(bits);
        String odd = result("trunc " + left.typed() + " to i1");
        Value next = integerBinary("add",integerBinary("mul",m,old),c);
        store(x,choose(odd,next,old));
        store(b,integerBinary("add",integerBinary("mul",m,c),c));
        store(a,integerBinary("mul",m,m));
        Value remaining=new Value(INT,result("lshr " + left.typed() + ", 1"));
        store(bits,remaining);
        branch(result("icmp ne " + remaining.typed() + ", 0"),loop,done);
        startBlock(done);
    }

    // Make small periodic tests constant at each position in the group.
    private int smallPeriod(org.antlr.v4.runtime.tree.ParseTree node,String id) {
        if (node instanceof Splc.BinaryExprContext b && b.op.getType()==Splc.MOD
                && b.expression(0).getText().equals(id) && b.expression(1) instanceof Splc.IntegerLiteralContext) {
            Integer d=Arithmetic.literal(b.expression(1).getText());
            if (d!=null && d>1 && d<=12) return d;
        }
        for (int i=0;i<node.getChildCount();++i) {
            int period=smallPeriod(node.getChild(i),id);
            if (period!=0) return period;
        }
        return 0;
    }

    // Carry one remainder per group. Derive each lane from the shared seed
    // rather than serially incrementing it for every scalar iteration.
    private void collectModuli(org.antlr.v4.runtime.tree.ParseTree t,String id,int width) {
        if (t instanceof Splc.BinaryExprContext b && b.op.getType()==Splc.MOD
                && b.expression(0).getText().equals(id) && b.expression(1) instanceof Splc.IntegerLiteralContext) {
            Integer d=Arithmetic.literal(b.expression(1).getText());
            if (d!=null && d>width && d<=Integer.MAX_VALUE-width && Integer.bitCount(d)>1)
                groupResidues.computeIfAbsent(d, x -> allocate(INT));
        }
        for(int i=0;i<t.getChildCount();++i) collectModuli(t.getChild(i),id,width);
    }

    private Value shiftResidue(int d,int delta) {
        Value seed=residueSeeds.get(d);
        if (delta==0) return seed;
        String base=seed.ir();
        String wrapped=pure("icmp uge i32 "+base+", "+(d-delta));
        Value small = new Value(INT,arithmetic.binary("add",base,""+delta));
        Value large = new Value(INT,arithmetic.binary("add",base,""+(delta-d)));
        return choose(wrapped,large,small);
    }

    private String groupFits(Value index, String predicate, String threshold) {
        String wide = result("sext " + index.typed() + " to i64");
        return result("icmp " + predicate + " i64 " + wide + ", " + threshold);
    }

    // Straight-line groups reject hidden assignments. A private integer not
    // assigned or shadowed here cannot change, even across a leaf call.
    private void prepareGroup(CountedLoop plan) {
        Set<String> changed = new HashSet<>();
        for (var s : plan.statements()) {
            if (s.ifStatement() != null) {
                for (var arm : s.ifStatement().block())
                    changed.add(singleAssignment(arm).expression(0).getText());
            } else if (s.localVarDef() != null)
                changed.add(s.localVarDef().variableDecl().Identifier().getText());
            else if (s.expressionStatement().expression() instanceof Splc.AssignExprContext a)
                changed.add(a.expression(0).getText());
        }
        for (var s : plan.statements()) liftArithmetic(s, changed);
        if (nonnegativeIndex && plan.stride().getText().equals("1"))
            inferRecurrences(plan,false);
    }

    // For x = f(x,i) % m, prove that x starts in [0,u] and that one
    // iteration maps the interval back into itself without signed overflow.
    // A candidate can use an earlier proved recurrence, never an unproved one.
    private Map<Address,Integer> inferRecurrences(CountedLoop plan,boolean guarded) {
        Map<Address,Integer> guards=new java.util.LinkedHashMap<>();
        Map<String,Integer> writes = new HashMap<>(), proven = new HashMap<>();
        proven.put(plan.index(), Integer.MAX_VALUE);
        for (var s : plan.statements()) {
            if (s.ifStatement() != null) return guards;
            if (s.localVarDef() != null)
                writes.put(s.localVarDef().variableDecl().Identifier().getText(), 2);
            else if (s.expressionStatement().expression() instanceof Splc.AssignExprContext a)
                writes.merge(a.expression(0).getText(), 1, Integer::sum);
        }
        for (var stmt : plan.statements()) {
            var s = stmt.expressionStatement();
            if (s == null || !(s.expression() instanceof Splc.AssignExprContext a)
                    || !(a.expression(0) instanceof Splc.NameExprContext id)
                    || writes.get(id.getText()) != 1 || id.getText().equals(plan.index())
                    || !(a.expression(1) instanceof Splc.BinaryExprContext rhs)
                    || rhs.op.getType() != Splc.MOD
                    || !(rhs.expression(1) instanceof Splc.IntegerLiteralContext m)) continue;
            Address var = (Address)scope.resolve(id.getText());
            if (!scalarSlots.contains(var.ir())) continue;
            Value init = known.get(var.ir());
            Integer d = Arithmetic.literal(m.getText());
            Integer seed = init == null ? null : Arithmetic.literal(init.ir());
            if (d == null || d <= 0 || (seed==null ? !guarded : seed<0)) continue;
            int u = seed==null ? d-1 : Math.max(seed, d-1);
            proven.put(id.getText(),u);
            if (boundOf(rhs.expression(0),proven) == null) proven.remove(id.getText());
            else {
                if (seed==null) guards.put(var,u);
                recurrence.put(var,u);
            }
        }
        return guards;
    }

    private Integer boundOf(Splc.ExpressionContext e, Map<String,Integer> env) {
        if (e instanceof Splc.ParenExprContext p) return boundOf(p.expression(),env);
        if (e instanceof Splc.NameExprContext) return env.get(e.getText());
        if (e instanceof Splc.IntegerLiteralContext) return upper(e.getText());
        if (!(e instanceof Splc.BinaryExprContext b)) return null;
        Integer x = boundOf(b.expression(0),env), y = boundOf(b.expression(1),env);
        if (x == null || y == null) return null;
        long r = switch (b.op.getType()) {
            case Splc.PLUS -> (long)x+y;
            case Splc.MUL -> (long)x*y;
            case Splc.MOD -> b.expression(1) instanceof Splc.IntegerLiteralContext && y > 0 ? y-1 : -1;
            default -> -1;
        };
        return r < 0 || r > Integer.MAX_VALUE ? null : (int)r;
    }

    private void liftArithmetic(org.antlr.v4.runtime.tree.ParseTree node, Set<String> changed) {
        if (node instanceof Splc.BinaryExprContext b && stable(b,changed)) {
            invariant.put(b, visitBinaryExpr(b));
            return;
        }
        for (int i=0; i<node.getChildCount(); ++i) liftArithmetic(node.getChild(i), changed);
    }

    private boolean stable(Splc.ExpressionContext e, Set<String> changed) {
        if (e instanceof Splc.IntegerLiteralContext) return true;
        if (e instanceof Splc.NameExprContext name)
            return !changed.contains(name.getText()) && scope.resolve(name.getText()) instanceof Address a
                    && scalarSlots.contains(a.ir());
        if (e instanceof Splc.ParenExprContext p) return stable(p.expression(), changed);
        if (!(e instanceof Splc.BinaryExprContext b) || b.op.getType()==Splc.POW) return false;
        if (b.op.getType()==Splc.DIV || b.op.getType()==Splc.MOD) {
            if (!(b.expression(1) instanceof Splc.IntegerLiteralContext d)) return false;
            Integer divisor = Arithmetic.literal(d.getText());
            if (divisor == null || divisor <= 0) return false;
        }
        return stable(b.expression(0), changed) && stable(b.expression(1), changed);
    }

    // For a statically known unit-stride range, check only the group's
    // final index. Do not specialize if the original final step wraps.
    private boolean fixedGroups(CountedLoop plan, Address index, int from, int end) {
        int direction = plan.decreasing() ? -1 : 1;
        long stop = (long) end + (plan.inclusive() ? direction : 0);
        long trips = (stop - from) * direction;
        if (trips <= 0) return true;
        if (stop != (int)stop) return false;
        Value one = new Value(INT, "1");
        if (trips <= 2L * plan.width()) {
            emitLanes(plan, index, value(index), one, true, (int) trips);
            return true;
        }
        if (trips % plan.width() != 0) return false;
        int width = plan.width();
        if (plan.writesMemory()) {
            if (trips % 8 != 0 || width != 4 || plan.decreasing()) return false;
            width = 8;
        }
        if (trips % 16 == 0 && !plan.decreasing() && vectorAccumulator(plan) != null)
            width = 16;
        else if (trips % 8 == 0 && simpleReduction(plan) != null) width = 8;
        String bodyLabel = label("group.body"), done = label("group.done");
        prepareGroup(plan);
        var vector = width%4==0 && trips>=128 ? carriedSum(plan) : null;
        String entry=currentBlock;
        jump(bodyLabel);
        startBlock(bodyLabel);
        String partial=vector==null ? null : carryVector(plan,index,width,entry);
        if (vector==null) emitLanes(plan, index, value(index), one, true, width);
        invariant.clear();
        branch(result("icmp ne " + value(index).typed() + ", " + stop), bodyLabel, done);
        startBlock(done);
        if (vector!=null) store(vector,integerBinary("add",value(vector),horizontalSum(partial)));
        known.put(index.ir(), new Value(INT, Long.toString(stop)));
        return true;
    }

    private void emitLanes(CountedLoop plan, Address index, Value first, Value step, boolean unit, int width) {
        String operation = plan.decreasing() ? "sub" : "add";
        if (unit && width % 4 == 0 && (packStores(plan, first, width)
                || vectorSum(plan, first, width))) {
            store(index, integerBinary(operation, first, new Value(INT, "" + width)));
            return;
        }
        var reduction = unit && width >= 4 ? simpleReduction(plan) : null;
        List<Value> terms = new ArrayList<>();
        Scope outer = scope;
        groupIndex = unit ? index.ir() : null;
        if (unit) recurrence.forEach((slot, max) -> upperBounds.put(value(slot).ir(),max));
        groupStart = first;
        maxLane = (plan.decreasing() ? -1 : 1) * (width - 1);
        if (unit) {
            offsets.put(first.ir(), 0);
            if (nonnegativeIndex && first.ir().startsWith("%"))
                upperBounds.put(first.ir(), Integer.MAX_VALUE);
        }
        Value cursor = first;
        for (int i = 0; i < width; ++i) {
            scope = new Scope(outer);
            known.put(index.ir(), cursor);
            if (unit && nonnegativeIndex && cursor.ir().startsWith("%"))
                upperBounds.put(cursor.ir(), Integer.MAX_VALUE);
            if (reduction != null) {
                for (var term : reduction.terms()) terms.add(value(visit(term)));
            }
            else for (int j = 0; j < plan.statements().size()-1; ++j) visit(plan.statements().get(j));
            scope.discardLocals(dirty);
            cursor = unit ? integerBinary(operation, first, new Value(INT, Integer.toString(i+1)))
                          : integerBinary(operation, cursor, step);
        }
        scope = outer;
        groupIndex = null;
        offsets.clear();
        if (reduction != null) {
            Value delta = pairSum(terms, 0, terms.size());
            store(reduction.target(), integerBinary("add",value(reduction.target()),delta));
        }
        store(index, cursor);
    }

    private record Reduction(Address target, List<Splc.ExpressionContext> terms) {}

    private Reduction simpleReduction(CountedLoop p) {
        if (p.statements().size()!=2) return null;
        var s = p.statements().get(0).expressionStatement();
        if (s == null || !(s.expression() instanceof Splc.AssignExprContext a)
                || !(a.expression(0) instanceof Splc.NameExprContext id)
                || !(scope.resolve(id.getText()) instanceof Address acc) || !scalarSlots.contains(acc.ir())) return null;
        var e = a.expression(1);
        List<Splc.ExpressionContext> pieces = new ArrayList<>();
        while (e instanceof Splc.BinaryExprContext b && b.op.getType()==Splc.PLUS) {
            if (!independent(b.expression(1),id.getText())) return null;
            pieces.add(0,b.expression(1));
            e=b.expression(0);
        }
        if (pieces.isEmpty() || !e.getText().equals(id.getText())) return null;
        return new Reduction(acc,pieces);
    }

    private boolean independent(org.antlr.v4.runtime.tree.ParseTree t,String id) {
        if (t instanceof Splc.CallExprContext || t instanceof Splc.NameExprContext && t.getText().equals(id))
            return false;
        for (int i=0;i<t.getChildCount();i++)
            if (!independent(t.getChild(i),id)) return false;
        return true;
    }

    // Split the dependency chain only for wrapping integer addition.
    private Value pairSum(List<Value> terms,int start,int end) {
        if (end-start==1) return terms.get(start);
        int mid=(start+end)/2;
        Value x=pairSum(terms,start,mid), y=pairSum(terms,mid,end);
        if (x.equals(y)) return integerBinary("mul",x,new Value(INT,"2"));
        return integerBinary("add",x,y);
    }

    // A packed store is legal only when the RHS reads the same lane or a
    // different allocation. Row selectors and scalar operands are unchanged
    // by the sole array assignment. SPL array parameters can alias globals.
    private boolean canPack(CountedLoop p) {
        if (p.statements().size() != 2) return false;
        var s = p.statements().get(0).expressionStatement();
        if (s == null || !(s.expression() instanceof Splc.AssignExprContext a)
                || !(a.expression(0) instanceof Splc.SubscriptExprContext out)
                || !out.expression(1).getText().equals(p.index())) return false;
        String dst = rowRoot(out.expression(0), p.index());
        if (dst == null) return false;
        // A whole struct or row assignment is not an i32 lane.
        var row = out.expression(0);
        int depth = 1;
        while (row instanceof Splc.SubscriptExprContext sub) {
            ++depth;
            row = sub.expression(0);
        }
        IrType type = ((Address)visit(row)).type();
        while (depth-- > 0) type = ((IrType.Array)type).element();
        return type == INT && packable(a.expression(1), p.index(), dst);
    }

    private String rowRoot(Splc.ExpressionContext row, String index) {
        while (row instanceof Splc.SubscriptExprContext nested) {
            var sub = nested.expression(1);
            if (!(sub instanceof Splc.IntegerLiteralContext || sub instanceof Splc.NameExprContext)
                    || sub.getText().equals(index)) return null;
            row = nested.expression(0);
        }
        return row instanceof Splc.NameExprContext ? ((Address)visit(row)).ir() : null;
    }

    private boolean packable(Splc.ExpressionContext e, String index, String dst) {
        if (e instanceof Splc.ParenExprContext a) return packable(a.expression(), index, dst);
        if (e instanceof Splc.IntegerLiteralContext || e instanceof Splc.NameExprContext) return true;
        if (e instanceof Splc.BinaryExprContext b) {
            int op = b.op.getType();
            if (op == Splc.DIV && b.expression(1) instanceof Splc.IntegerLiteralContext d) {
                Integer divisor = Arithmetic.literal(d.getText());
                return divisor != null && divisor > 0 && Integer.bitCount(divisor) == 1
                        && packable(b.expression(0), index, dst);
            }
            return (op == Splc.PLUS || op == Splc.MINUS || op == Splc.MUL)
                    && packable(b.expression(0), index, dst) && packable(b.expression(1), index, dst);
        }
        if (!(e instanceof Splc.SubscriptExprContext item)) return false;
        String src = rowRoot(item.expression(0), index);
        if (src == null) return false;
        var sub = item.expression(1);
        if (sub.getText().equals(index)) return true;
        // An offset read from a possibly overlapping allocation could see
        // a value stored by an earlier lane. Do not reorder it.
        return !src.equals(dst) && !src.startsWith("%arg") && !dst.startsWith("%arg")
                && sub instanceof Splc.BinaryExprContext b
                && (b.op.getType() == Splc.PLUS || b.op.getType() == Splc.MINUS)
                && b.expression(0).getText().equals(index)
                && b.expression(1) instanceof Splc.IntegerLiteralContext;
    }

    private boolean packStores(CountedLoop p, Value first, int width) {
        if (!canPack(p)) return false;
        Address slot = (Address)scope.resolve(p.index());
        var a = (Splc.AssignExprContext)p.statements().get(0).expressionStatement().expression();
        for (int pos=0; pos<width; pos+=4) {
            int low = p.decreasing() ? -pos-3 : pos;
            Value base = integerBinary("add", first, new Value(INT, Integer.toString(low)));
            known.put(slot.ir(), base);
            Address out = (Address)visit(a.expression(0));
            String v = packed(a.expression(1), p.index());
            emit("store <4 x i32> " + v + ", " + out.typed() + ", align 4");
            memory.clear();
        }
        return true;
    }

    private static String lanes(int a, int b, int c, int d) {
        return "<i32 " + a + ", i32 " + b + ", i32 " + c + ", i32 " + d + ">";
    }

    private String packed(Splc.ExpressionContext e, String index) {
        if (e instanceof Splc.ParenExprContext a) return packed(a.expression(), index);
        if (e instanceof Splc.SubscriptExprContext)
            return result("load <4 x i32>, " + ((Address)visit(e)).typed() + ", align 4");
        if (e instanceof Splc.BinaryExprContext b) {
            String l = packed(b.expression(0), index);
            int op = b.op.getType();
            if (op == Splc.DIV) {
                int k = Integer.numberOfTrailingZeros(Arithmetic.literal(b.expression(1).getText()));
                if (k == 0) return l;
                String sign = pure("ashr <4 x i32> " + l + ", " + lanes(31,31,31,31));
                int r = 32-k;
                String bias = pure("lshr <4 x i32> " + sign + ", " + lanes(r,r,r,r));
                String biased = pure("add <4 x i32> " + l + ", " + bias);
                return pure("ashr <4 x i32> " + biased + ", " + lanes(k,k,k,k));
            }
            String r = packed(b.expression(1), index);
            String code = op == Splc.MUL ? "mul" : op == Splc.PLUS ? "add" : "sub";
            return pure(code + " <4 x i32> " + l + ", " + r);
        }
        Value x = value(visit(e));
        Integer n = Arithmetic.literal(x.ir());
        if (n != null && !e.getText().equals(index)) return lanes(n,n,n,n);
        String head = pure("insertelement <4 x i32> poison, " + x.typed() + ", i32 0");
        String vec = pure("shufflevector <4 x i32> " + head + ", <4 x i32> poison, <4 x i32> zeroinitializer");
        return e.getText().equals(index) ? pure("add <4 x i32> " + vec + ", " + lanes(0,1,2,3)) : vec;
    }

    // Four consecutive reads can be combined when the only write is a
    // private scalar reduction. i32 addition wraps, so regrouping is exact.
    private Address vectorAccumulator(CountedLoop plan) {
        var sum = simpleReduction(plan);
        if (sum == null) return null;
        boolean reads = false;
        for (var term : sum.terms()) {
            if (!vectorTerm(term, plan.index())) return null;
            if (term.getText().contains("[")) reads = true;
        }
        if (!reads) return null;
        return sum.target();
    }

    // A loop-carried vector can cause extra spills at -O0. Reserve it
    // for reductions with multiple reads, e.g. a dot product.
    private Address carriedSum(CountedLoop plan) {
        Address acc=vectorAccumulator(plan);
        if (acc==null) return null;
        int loads=0;
        for (var term : simpleReduction(plan).terms()) loads+=readCount(term);
        return loads>=2 ? acc : null;
    }

    private int readCount(org.antlr.v4.runtime.tree.ParseTree t) {
        if (t instanceof Splc.SubscriptExprContext) return 1;
        int count=0;
        for (int i=0;i<t.getChildCount();++i) count+=readCount(t.getChild(i));
        return count;
    }

    private boolean vectorSum(CountedLoop plan, Value first, int width) {
        Address acc = vectorAccumulator(plan);
        if (acc == null) return false;
        store(acc,integerBinary("add",value(acc),horizontalSum(vectorTerms(plan,first,width))));
        return true;
    }

    // Keep four independent partial sums on the back edge. Only fold
    // lanes into the scalar once, after the final complete group.
    private String carryVector(CountedLoop plan, Address index, int width, String entry) {
        String next=temporary();
        String prior=result("phi <4 x i32> [ zeroinitializer, %"+entry+" ], [ "+next+", %"+currentBlock+" ]");
        Value first=value(index);
        String delta=vectorTerms(plan,first,width);
        emit(next+" = add <4 x i32> "+prior+", "+delta);
        store(index,integerBinary(plan.decreasing() ? "sub" : "add",first,number(width)));
        return next;
    }

    private String vectorTerms(CountedLoop plan, Value first, int width) {
        vectorLoads.clear();
        if (plan.decreasing()) first = integerBinary("sub",first,new Value(INT,""+(width-1)));
        var terms = simpleReduction(plan).terms();
        String v = null;
        for (int offset = 0; offset < width; offset += 4) {
            for (var term : terms) {
                String more = emitVector(term, first, offset);
                v = v == null ? more : result("add <4 x i32> " + v + ", " + more);
            }
        }
        return v;
    }

    private Value horizontalSum(String v) {
        String pairs = vectorPair(v, "<i32 2, i32 3, i32 0, i32 1>");
        String all = vectorPair(pairs, "<i32 1, i32 0, i32 3, i32 2>");
        return new Value(INT,result("extractelement <4 x i32> " + all + ", i32 0"));
    }

    private String vectorPair(String v, String mask) {
        String other = result("shufflevector <4 x i32> " + v + ", <4 x i32> poison, <4 x i32> " + mask);
        return result("add <4 x i32> " + v + ", " + other);
    }

    private boolean vectorTerm(Splc.ExpressionContext e, String index) {
        if (e instanceof Splc.IntegerLiteralContext) return true;
        if (e instanceof Splc.NameExprContext name)
            return !index.equals(name.getText());
        if (e instanceof Splc.ParenExprContext p) return vectorTerm(p.expression(), index);
        if (e instanceof Splc.BinaryExprContext b)
            return (b.op.getType() == Splc.PLUS || b.op.getType() == Splc.MINUS || b.op.getType() == Splc.MUL)
                    && vectorTerm(b.expression(0), index) && vectorTerm(b.expression(1), index);
        if (e instanceof Splc.MemberExprContext m) {
            if (!(m.expression() instanceof Splc.SubscriptExprContext a)
                    || !a.expression(1).getText().equals(index)
                    || !(a.expression(0) instanceof Splc.NameExprContext)) return false;
            var type = (IrType.Array)visit(a.expression(0)).type();
            var pair = (IrType.Struct)type.element();
            return pair.fields().size()==2 && pair.fields().values().stream().allMatch(f -> f.type()==INT);
        }
        if (!(e instanceof Splc.SubscriptExprContext item)
                || !item.expression(1).getText().equals(index)) return false;
        var base = item.expression(0);
        while (base instanceof Splc.SubscriptExprContext row) {
            var sub = row.expression(1);
            if (!(sub instanceof Splc.IntegerLiteralContext || sub instanceof Splc.NameExprContext)
                    || sub.getText().equals(index)) return false;
            base = row.expression(0);
        }
        return base instanceof Splc.NameExprContext;
    }

    private String emitVector(Splc.ExpressionContext e, Value first, int offset) {
        if (e instanceof Splc.IntegerLiteralContext || e instanceof Splc.NameExprContext)
            return packed(e, "");
        if (e instanceof Splc.ParenExprContext p) return emitVector(p.expression(), first, offset);
        if (e instanceof Splc.BinaryExprContext b) {
            String op = b.op.getType() == Splc.MUL ? "mul" : b.op.getType() == Splc.PLUS ? "add" : "sub";
            String left = emitVector(b.expression(0), first, offset);
            String right = emitVector(b.expression(1), first, offset);
            return pure(op + " <4 x i32> " + left + ", " + right);
        }
        // SPL pairs of i32 have no inter-field padding. Load four pairs
        // and separate the requested field. This loop performs no writes.
        if (e instanceof Splc.MemberExprContext m) {
            var sub = (Splc.SubscriptExprContext)m.expression();
            var arr = (Address)visit(sub.expression(0));
            var pair = (IrType.Struct)((IrType.Array)arr.type()).element();
            int f = pair.fields().get(m.Identifier().getText()).index();
            String base = pure("getelementptr " + arr.type().llvm() + ", " + arr.typed() + ", i32 0, " + first.typed());
            String lo = pure("getelementptr i32, ptr " + base + ", i32 " + 2*offset);
            String hi = pure("getelementptr i32, ptr " + base + ", i32 " + (2*offset+4));
            String x = vectorLoads.computeIfAbsent(lo, p -> result("load <4 x i32>, ptr " + p + ", align 4"));
            String y = vectorLoads.computeIfAbsent(hi, p -> result("load <4 x i32>, ptr " + p + ", align 4"));
            return pure("shufflevector <4 x i32> " + x + ", <4 x i32> " + y + ", <4 x i32> " + lanes(f,f+2,f+4,f+6));
        }
        var item = (Splc.SubscriptExprContext)e;
        Address base = storage(visit(item.expression(0)));
        String ptr = pure("getelementptr " + base.type().llvm() + ", " + base.typed() + ", i32 0, " + first.typed());
        if (offset != 0) ptr = pure("getelementptr i32, ptr " + ptr + ", i32 " + offset);
        return vectorLoads.computeIfAbsent(ptr, p -> result("load <4 x i32>, ptr " + p + ", align 4"));
    }

    private final Map<String,String> vectorLoads = new HashMap<>();

    @Override
    public Value visitIntegerLiteral(Splc.IntegerLiteralContext ctx) {
        return new Value(INT, ctx.Number().getText());
    }

    @Override
    public Operand visitNameExpr(Splc.NameExprContext ctx) {
        String name = ctx.Identifier().getText();
        return (Address) scope.resolve(name);
    }

    @Override
    public Operand visitParenExpr(Splc.ParenExprContext ctx) {
        return visit(ctx.expression());
    }

    @Override
    public Address visitSubscriptExpr(Splc.SubscriptExprContext ctx) {
        Address base = storage(visit(ctx.expression(0)));
        IrType.Array type = (IrType.Array) base.type();
        Operand subscript = visit(ctx.expression(1));
        // In an unrolled group reuse &a[first], then step in whole elements.
        Value index = value(subscript);
        Integer displacement = offsets.get(index.ir());
        if (groupIndex != null && displacement != null) {
            String ptr = pure("getelementptr " + type.llvm() + ", " + base.typed() + ", i32 0, " + groupStart.typed());
            String origin = ptr;
            if (displacement != 0) ptr = pure("getelementptr " + type.element().llvm() + ", ptr " + ptr + ", i32 " + displacement);
            // Distinct offsets are disjoint only with the exact same origin,
            // not just the same source array in successive groups.
            if (type.element() == INT) elementBase.put(ptr, origin);
            return new Address(type.element(), ptr);
        }
        String address = pure("getelementptr " + type.llvm() + ", " + base.typed() + ", i32 0, " + index.typed());
        return new Address(type.element(), address);
    }

    @Override
    public Address visitMemberExpr(Splc.MemberExprContext ctx) {
        Address base = storage(visit(ctx.expression()));
        IrType.Struct type = (IrType.Struct) base.type();
        IrType.Field field = type.fields().get(ctx.Identifier().getText());
        String address = pure("getelementptr " + type.llvm() + ", " + base.typed() + ", i32 0, i32 " + field.index());
        if (field.type() == INT) fieldBase.put(address, base.ir());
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
        var block = inline.get(callee.ir());
        boolean recursiveGuard = callee == function && baseCase != null;
        Scope frame = block == null && !recursiveGuard ? null : new Scope(globals);
        List<String> arguments = new ArrayList<>();
        for (int i = 0; i < expressions.size(); i++) {
            Operand argument = visit(expressions.get(i));
            IrType parameter = callee.parameters().get(i).type();
            if (!parameter.equals(argument.type())) {
                throw new IllegalArgumentException("Wrong type for argument " + (i + 1) + " to " + name);
            }
            // Capture a by-value argument before evaluating the following argument.
            if (parameter instanceof IrType.Array) {
                Address array = storage(argument);
                arguments.add(array.typed());
                if (frame != null) frame.define(callee.parameters().get(i).name(), array);
            } else {
                Value v = value(argument);
                arguments.add(v.typed());
                if (frame != null) {
                    Address slot = allocate(INT);
                    store(slot, v);
                    frame.define(callee.parameters().get(i).name(), slot);
                }
            }
        }
        // All arguments have already run exactly once in source order.
        if (recursiveGuard) return guardedCall(frame, arguments);
        if (block != null) {
            // The callee sees its own bindings and globals, never caller locals.
            Scope caller = scope;
            scope = frame;
            try {
                var statements = block.statement();
                int last = statements.size() - 1;
                if (statements.get(0).ifStatement() != null) {
                    var test = statements.get(0).ifStatement();
                    String bit = condition(test.expression());
                    Value a = value(visit(test.block(0).statement(0).returnStatement().expression()));
                    Value b = value(visit(statements.get(last).returnStatement().expression()));
                    return new Value(INT, pure("select i1 " + bit + ", " + a.typed() + ", " + b.typed()));
                }
                if (IRGenerator.containsLoop(block)) {
                    var loop = statements.get(0).whileStatement();
                    // An argument may prove that the entry guard is true.
                    // Peel just that iteration while the actuals are known.
                    if (IRGenerator.speculative(loop.expression()) &&
                            condition(loop.expression()).equals("true")) visit(loop.block());
                }
                for (int i = 0; i < last; ++i) visit(statements.get(i));
                return value(visit(statements.get(last).returnStatement().expression()));
            } finally {
                scope.discardLocals(dirty);
                scope = caller;
            }
        }
        return call(callee, arguments);
    }

    // Reuse the captured actuals. Test the base case before calling, and
    // expand a small continuation at most once per recursive call site.
    private Value guardedCall(Scope frame, List<String> arguments) {
        Scope caller = scope;
        scope = frame;
        String done = label("recur.done"), slow = label("recur.call");
        String test = condition(baseCase.expression());
        Value fast = value(visit(baseCase.block(0).statement(0).returnStatement().expression()));
        boolean expand = recursiveBody != null && expansionDepth == 0;
        if (!expand) frame.discardLocals(dirty);
        scope = caller;
        String source = currentBlock;
        branch(test, done, slow);
        startBlock(slow, true);
        Value full;
        if (expand) {
            scope = frame;
            expansionDepth++;
            try {
                var stmts = recursiveBody.statement();
                for (int i=1; i<stmts.size()-1; ++i) visit(stmts.get(i));
                full = value(visit(stmts.get(stmts.size()-1).returnStatement().expression()));
            } finally {
                expansionDepth--;
                frame.discardLocals(dirty);
                scope = caller;
            }
        } else full = call(function, arguments);
        String slowExit = currentBlock;
        jump(done);
        startBlock(done);
        return new Value(INT, result("phi i32 [ " + fast.ir() + ", %" + source
                + " ], [ " + full.ir() + ", %" + slowExit + " ]"));
    }

    @Override
    public Value visitUnaryExpr(Splc.UnaryExprContext ctx) {
        Value operand = value(visit(ctx.expression()));
        return switch (ctx.op.getType()) {
            case Splc.PLUS -> operand;
            case Splc.MINUS -> integerBinary("sub", new Value(INT, "0"), operand);
            case Splc.NOT -> fromBit(result("icmp eq " + operand.typed() + ", 0"));
            default -> throw new IllegalStateException("Unknown unary operator " + ctx.op.getText());
        };
    }

    @Override
    public Value visitBinaryExpr(Splc.BinaryExprContext ctx) {
        Value lifted = invariant.get(ctx);
        if (lifted != null) return lifted;
        Value left = value(visit(ctx.expression(0)));
        Value right = value(visit(ctx.expression(1)));
        return switch (ctx.op.getType()) {
            case Splc.POW -> power(left, right);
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

    private Value power(Value base, Value exponent) {
        Integer n = Arithmetic.literal(exponent.ir());
        if (n == null || n > 32) return call(POW, List.of(base.typed(), exponent.typed()));
        if (n < 0) return new Value(INT, "0");
        Value acc = new Value(INT, "1");
        for (int i = n; i != 0; i >>= 1) {
            if ((i & 1) != 0) acc = integerBinary("mul", acc, base);
            if (i > 1) base = integerBinary("mul", base, base);
        }
        return acc;
    }

    private Value integerBinary(String opcode, Value left, Value right) {
        String a = left.ir(), b = right.ir();
        if (opcode.equals("add") || opcode.equals("sub")) {
            var parts = sums.get(a);
            Integer delta = Arithmetic.literal(b);
            if (parts!=null && delta!=null) {
                Integer before=Arithmetic.literal(parts.get(1));
                if (before!=null) {
                    a=parts.get(0);
                    b=Integer.toString(opcode.equals("add") ? before+delta : before-delta);
                    opcode="add";
                }
            }
        }
        if (opcode.equals("sub")) {
            List<String> parts = sums.get(a);
            if (parts != null) {
                if (b.equals(parts.get(0))) return new Value(INT, parts.get(1));
                if (b.equals(parts.get(1))) return new Value(INT, parts.get(0));
            }
        }
        String output = boundedBinary(opcode, a, b);
        // Only offsets inside this already-checked group may use pointer
        // arithmetic. In particular, do not fold i+1 across INT_MAX.
        if (groupIndex != null && (opcode.equals("add") || opcode.equals("sub"))) {
            Integer off = offsets.get(a), delta = Arithmetic.literal(b);
            if (off != null && delta != null) {
                long relative = off + (opcode.equals("add") ? (long)delta : -(long)delta);
                if (relative >= Math.min(maxLane, 0) && relative <= Math.max(maxLane, 0))
                    offsets.put(output, (int)relative);
            }
        }
        if (opcode.equals("add") && output.startsWith("%") && !output.equals(a) && !output.equals(b))
            sums.put(output, List.of(a, b));
        return new Value(INT, output);
    }

    private Integer upper(String operand) {
        if (operand.startsWith("%")) return upperBounds.get(operand);
        Integer c = Arithmetic.literal(operand);
        return c != null && c >= 0 ? c : null;
    }

    // Record only proved intervals [0,u]. Bound calculations are done in
    // long, and a value with possible signed overflow gets no interval.
    private String boundedBinary(String code, String a, String b) {
        Integer x = upper(a), y = upper(b);
        if (!residueSeeds.isEmpty() && code.equals("srem") && !b.startsWith("%")
                && y!=null && residueSeeds.containsKey(y) && offsets.containsKey(a)) {
            String reduced=shiftResidue(y,offsets.get(a)).ir();
            upperBounds.put(reduced,y-1);
            return reduced;
        }
        // The first lane advances by a whole group on every backedge.
        // In a nonnegative, unit-stride range, (i + lane) % d therefore
        // stays constant for each lane whenever d divides the group width.
        if (code.equals("srem") && groupIndex != null && nonnegativeIndex &&
                groupInitial != null && groupInitial >= 0 && y != null && y > 0 &&
                !b.startsWith("%") && (Math.abs(maxLane)+1)%y == 0) {
            Integer offset = offsets.get(a);
            if (offset != null)
                return Long.toString(Math.floorMod((long)groupInitial + offset, (long)y));
        }
        if (x == null || y == null || (!a.startsWith("%") && !b.startsWith("%")))
            return arithmetic.binary(code,a,b);
        long high = -1;
        String r;
        if ((code.equals("srem") || code.equals("sdiv")) && !b.startsWith("%") && y > 0) {
            boolean mod = code.equals("srem");
            if (x < y) return mod ? a : "0";
            high = mod ? y-1 : x/y;
            if (Integer.bitCount(y) == 1) {
                r = mod ? pure("and i32 " + a + ", " + (y-1))
                        : pure("lshr i32 " + a + ", " + Integer.numberOfTrailingZeros(y));
            } else if (mod && x < 2L*y) {
                String below = pure("icmp ult i32 " + a + ", " + y);
                String reduced = arithmetic.binary("sub",a,b);
                r = pure("select i1 " + below + ", i32 " + a + ", i32 " + reduced);
            } else {
                String q = arithmetic.positiveQuotient(a, y);
                r = mod ? arithmetic.binary("sub",a,arithmetic.binary("mul",q,b)) : q;
            }
        } else {
            if (code.equals("add")) high = (long)x+y;
            if (code.equals("mul")) high = (long)x*y;
            r = arithmetic.binary(code,a,b);
        }
        if (high >= 0 && high <= Integer.MAX_VALUE && r.startsWith("%"))
            upperBounds.put(r, (int)high);
        return r;
    }

    private Value compare(String predicate, Value left, Value right) {
        return fromBit(result("icmp " + predicate + " " + left.typed() + ", " + right.ir()));
    }

    private Value fromBit(String bit) {
        return new Value(INT, result("zext i1 " + bit + " to i32"));
    }

    // In branch context the destination encodes the boolean result. Skip the
    // extra phi and integer conversion but keep short-circuit evaluation.
    private void branchOn(Splc.ExpressionContext e, String yes, String no) {
        if (e instanceof Splc.ParenExprContext p) {
            branchOn(p.expression(), yes, no);
        } else if (e instanceof Splc.UnaryExprContext u && u.op.getType() == Splc.NOT) {
            branchOn(u.expression(), no, yes);
        } else if (e instanceof Splc.LogicalExprContext b) {
            boolean and = b.op.getType() == Splc.AND;
            String rhs = label("logic.rhs");
            branchOn(b.expression(0), and ? rhs : yes, and ? no : rhs);
            startBlock(rhs);
            branchOn(b.expression(1), yes, no);
        } else {
            branch(condition(e), yes, no);
        }
    }

    private String condition(Splc.ExpressionContext expression) {
        if (expression instanceof Splc.ParenExprContext p) return condition(p.expression());
        if (expression instanceof Splc.BinaryExprContext b) {
            String predicate = switch (b.op.getType()) {
                case Splc.LT -> "slt";
                case Splc.LE -> "sle";
                case Splc.GT -> "sgt";
                case Splc.GE -> "sge";
                case Splc.EQ -> "eq";
                case Splc.NEQ -> "ne";
                default -> null;
            };
            if (predicate != null) {
                Value l = value(visit(b.expression(0)));
                Value r = value(visit(b.expression(1)));
                Integer x = Arithmetic.literal(l.ir()), y = Arithmetic.literal(r.ir());
                if (x != null && y != null) return Boolean.toString(switch (predicate) {
                    case "slt" -> x < y;
                    case "sle" -> x <= y;
                    case "sgt" -> x > y;
                    case "sge" -> x >= y;
                    case "eq" -> x.equals(y);
                    default -> !x.equals(y);
                });
                return pure("icmp " + predicate + " " + l.typed() + ", " + r.ir());
            }
        }
        Value operand = value(visit(expression));
        Integer constant = Arithmetic.literal(operand.ir());
        if (constant != null) return constant == 0 ? "false" : "true";
        return result("icmp ne " + operand.typed() + ", 0");
    }

    private Value call(Function callee, List<String> arguments) {
        memory.clear();
        return new Value(callee.returnType(), result("call " + callee.returnType().llvm() + " "
                + callee.ir() + "(" + String.join(", ", arguments) + ")"));
    }

    private Address allocate(IrType type) {
        String name = temporary();
        if (type == INT) scalarSlots.add(name);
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
        var table = scalarSlots.contains(address.ir()) ? known : memory;
        Value cached = table.get(address.ir());
        if (cached != null) return cached;
        Value loaded = new Value(address.type(), result("load " + address.type().llvm() + ", " + address.typed()));
        if (address.type() == INT) table.put(address.ir(), loaded);
        return loaded;
    }

    private void store(Address address, Value value) {
        // SPL has no address-of operator, so standalone local ints cannot alias.
        if (scalarSlots.contains(address.ir())) {
            known.put(address.ir(), value);
            dirty.put(address.ir(), value);
            return;
        }
        if (value.equals(memory.get(address.ir()))) return;
        // Distinct integer fields of the very same structure cannot overlap.
        String parent = fieldBase.get(address.ir());
        String array = elementBase.get(address.ir());
        if (parent != null) memory.keySet().removeIf(p -> !parent.equals(fieldBase.get(p)));
        else if (array != null) memory.keySet().removeIf(p -> !array.equals(elementBase.get(p)));
        else memory.clear();
        emit("store " + value.typed() + ", " + address.typed());
        if (address.type() == INT) memory.put(address.ir(), value);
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
        // Commit only the last value of each non-escaping local on outgoing
        // edges. Nothing in the caller can observe these slots after return.
        if (instruction.startsWith("br ")) {
            dirty.forEach((ptr, v) -> emit("store " + v.typed() + ", ptr " + ptr));
        }
        dirty.clear();
        emit(instruction);
        terminated = true;
    }

    private void startBlock(String label) {
        startBlock(label, false);
    }

    private void startBlock(String label, boolean singlePredecessor) {
        if (!terminated) {
            throw new IllegalStateException("Missing terminator in " + currentBlock);
        }
        body.append(label).append(":\n");
        currentBlock = label;
        terminated = false;
        if (singlePredecessor) return;
        expressions.clear();
        fieldBase.clear();
        elementBase.clear();
        upperBounds.clear();
        memory.clear();
        sums.clear();
        known.clear();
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
