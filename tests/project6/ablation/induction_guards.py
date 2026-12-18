"""Disable #49 or one of its two transformations in the test overlay only."""
GUARDS = {
    'Optimizer': {49: [('if (Induction.run(ir))', 'if (!OFF && Induction.run(ir))')]},
    'Induction': {
        '49b': [('if (replaceTest(ir,', 'if (!OFF && replaceTest(ir,')],
        '49m': [('if (same != null)', 'if (!OFF && same != null)')],
    },
}
