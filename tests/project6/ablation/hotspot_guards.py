"""Test-only switches for the hotspot group. Applied to copies in target/."""
GUARDS = {
    'Optimizer': {
        21: [('TailCalls.run(ir, function);', 'if (!OFF) TailCalls.run(ir, function);')],
        35: [('changed |= Factors.run(ir);', 'if (!OFF) changed |= Factors.run(ir);')],
        36: [('changed |= Conditions.propagate(ir);', 'if (!OFF) changed |= Conditions.propagate(ir);')],
        37: [('if (i.type.equals("i32")) Stores.invalidate', 'if (!OFF && i.type.equals("i32")) Stores.invalidate')],
        40: [('changed |= Conditions.thread(ir);', 'if (!OFF) changed |= Conditions.thread(ir);')],
        41: [('Carry.run(ir);', 'if (!OFF) Carry.run(ir);')],
    },
    'FunctionGenerator': {
        39: [('ReadOnly.fold(ir, readOnly);', 'if (!OFF) ReadOnly.fold(ir, readOnly);')],
        42: [('if (branchLeaf())', 'if (!OFF && branchLeaf())')],
    },
}
