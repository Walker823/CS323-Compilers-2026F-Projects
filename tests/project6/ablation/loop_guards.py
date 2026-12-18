"""Test-only switches for experiments 43 to 48."""
GUARDS = {
    'Optimizer': {
        43: [('LoopMotion.run(ir);', 'if (!OFF) LoopMotion.run(ir);')],
        44: [('if (GlobalValues.run(ir))', 'if (!OFF && GlobalValues.run(ir))')],
        47: [('ParallelLoops.fuse(ir);', 'if (!OFF) ParallelLoops.fuse(ir);')],
        48: [('ParallelLoops.split(ir);', 'if (!OFF) ParallelLoops.split(ir);')],
    },
    'Rectangles': {
        45: [('if (strided > contiguous)', 'if (!OFF && strided > contiguous)')],
        46: [('else if (strided != contiguous', 'else if (OFF || strided != contiguous')],
    },
}
