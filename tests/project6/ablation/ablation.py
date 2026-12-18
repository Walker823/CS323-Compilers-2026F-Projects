#!/usr/bin/env python3
"""Measure Project 6 with one optimization disabled at a time. No submission edits."""
import argparse
import csv
import json
import os
from pathlib import Path
import shutil
import statistics
import subprocess as sp
import sys

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import run

WORK = run.ROOT / 'target/ablation'
IMPL = run.ROOT / 'src/main/java/impl'

# IDs follow Project6-Optimizations.md. Short-circuit evaluation (8) is mandatory.
# Inject guards only into the local test build. Fail on missing or ambiguous anchors.
GUARDS = {
    'Arithmetic': {
        1: [('if (op == ZEXT', 'if (OFF && op == ZEXT) return null;\n        if (op == ZEXT'),
            ('int x = Integer.parseInt(a)', 'if (OFF) return null;\n            int x = Integer.parseInt(a)')],
        2: [('if (a.equals(b))', 'if (OFF) return null;\n        if (a.equals(b))')],
        3: [('if (value == null && (i.op', 'if (!OFF && value == null && (i.op')],
        4: [('if (i.op == MUL) {', 'if (i.op == MUL) { if (OFF) return null;')],
        5: [('int d = Math.abs(c);', 'if (OFF) return null;\n        int d = Math.abs(c);')],
        6: [('if (c < 2 ||', 'if (OFF || c < 2 ||')],
    },
    'FunctionGenerator': {
        7: [('if (expr instanceof Splc.BinaryExprContext b && binaryOp(b).comparison())',
             'if (!OFF && expr instanceof Splc.BinaryExprContext b && binaryOp(b).comparison())')],
        9: [('if (simpleOperand(test)', 'if (!OFF && (simpleOperand(test)'),
            ('&& simpleOperand(b.expression(1)))', '&& simpleOperand(b.expression(1))))')],
        17: [('if (ir.blocks.size() == 1', 'if (!OFF && ir.blocks.size() == 1')],
    },
    'ControlFlow': {
        10: [('static boolean simplify(IrFunction ir) {',
              'static boolean simplify(IrFunction ir) { if (OFF) return false;')],
        11: [('List<Block> returns =', 'if (OFF) return;\n        List<Block> returns =')],
        18: [('static void hoistSingleBlockInvariants(IrFunction ir) {',
              'static void hoistSingleBlockInvariants(IrFunction ir) { if (OFF) return;')],
    },
    'Optimizer': {
        12: [('new Mem2Reg().run(ir);', 'if (!OFF) new Mem2Reg().run(ir);')],
        13: [('boolean changed = new ConstantPropagation()', 'boolean changed = !OFF && new ConstantPropagation()')],
        14: [('Expression key =', 'if (OFF) continue;\n                Expression key =')],
        15: [('static boolean removeDeadCode(IrFunction ir) {',
              'static boolean removeDeadCode(IrFunction ir) { if (OFF) return false;')],
        16: [('case LOAD -> {', 'case LOAD -> { if (OFF) continue;')],
    },
}
PRIORITY = {
    'LoopUnroll': {
        20: [('boolean full = count <= 8;', 'boolean full = count <= 8; if (OFF && full) return;')],
        26: [('int factor = full ?', 'if (OFF && !full) return; int factor = full ?')],
    },
    'Stores': {
        27: [('if (i.args.get(0).equals(value))', 'if (!OFF && i.args.get(0).equals(value))')],
        28: [('if (pending != null)', 'if (!OFF && pending != null)')],
    },
    'IRGenerator': {
        29: [('Stores.removeWriteOnly(functions);', 'if (!OFF) Stores.removeWriteOnly(functions);')],
    },
    'LocalRules': {
        30: [('if (x.args.size() != 2', 'if (OFF || x.args.size() != 2')],
        31: [('if (x.op == ZEXT &&', 'if (!OFF && x.op == ZEXT &&')],
    },
    'Optimizer': {
        32: [('if (i.op == Op.SGT || i.op == Op.SGE)', 'if (!OFF && (i.op == Op.SGT || i.op == Op.SGE))')],
    },
}
GENERAL = {'sample', 'arithmetic', 'gcd', 'matrix', 'recursion_dp', 'sort'}


def emit(antlr, sources, variants, guards=GUARDS):
    cp = os.pathsep.join(map(str, (run.JAR, antlr)))
    batch = WORK / 'batch'
    overlay = WORK / 'overlay'
    # Old class files can otherwise override new JAR classes when the guard set shrinks.
    if (overlay / 'impl').is_dir():
        shutil.rmtree(overlay / 'impl')
    overlay.mkdir(exist_ok=True)
    files = []
    for name, rules in guards.items():
        path = overlay / f'{name}.java'
        code = (IMPL / path.name).read_text()
        for number, edits in rules.items():
            for old, new in edits:
                if code.count(old) != 1:
                    raise ValueError(f'Check guard {number} in {name}: {old}')
                code = code.replace(old, new.replace('OFF', f'Boolean.getBoolean("off.{number}")'))
        path.write_text(code)
        files.append(path)
    for dest, inputs in [(batch, [HERE / 'EmitBatch.java']), (overlay, files)]:
        sp.run(['javac', '--release', '17', '-cp', cp, '-d', dest, *inputs], check=True)
    for version in ['full', *variants]:
        dest = WORK / version
        dest.mkdir(exist_ok=True)
        # Full uses the original JAR without the overlay.
        paths = [batch, cp] if version == 'full' else [overlay, batch, cp]
        flags = [] if version == 'full' else [f'-Doff.{n}=true' for n in version.split('+')]
        sp.run(['java', '-Xmx256m', '-XX:TieredStopAtLevel=1', *flags, '-cp',
                os.pathsep.join(map(str, paths)), 'EmitBatch', dest, *sources], check=True)


def probes():
    # Keep these synthetic cases separate from the original benchmark suite.
    for name, body in {
        'fold': 's = s + i % (3 * 4 + 5);',
        'identity': 's = s + (i + 0) % 1;',
        'multiply': 's = s + x * 8;',
        'negate': 's = s + x * (-1);',
        'negate-chain': 'x = x * (-1) + 1; s = s + x;',
        'scale': 's = s + scale(x);',
        'power': 's = s + (x ^ 3);',
        'cfg': 'if (1) { s = s + x; } else { s = s - x; }',
        'sccp': 'int t = x; x = y; y = t; s = s + i % x;',
        'dead': 'int unused = x ^ 9; s = s + x;',
    }.items():
        source = f"""int main0() {{
    int n = read(); int x = read(); int y = 3; int i = 0; int s = 0;
    {'x = 3;' if name == 'sccp' else ''}
    while (i < n) {{ {body} i = i + 1; }}
    write(s); return 0;
}}
"""
        if name == 'scale':
            source = 'int scale(int x) { return x * 8; }\n' + source
        # C uses ^ for XOR. Use multiplication for the cube and omit the unused value.
        c = source.replace('(x ^ 3)', '(x * x * x)').replace('int unused = x ^ 9;', '')
        yield 'probe-' + name, source, '10000000 3\n', c
    source = """int sum(int n) {
    if (n < 2) { return n; }
    return sum(n / 2) + sum(n - n / 2);
}
int main0() { write(sum(read())); return 0; }
"""
    yield 'probe-recursive', source, '5000000\n', source


def cases(stress=False, priority=False):
    for name, source, stdin in run.benchmark_cases():
        yield name, source, [(stdin, None)], source
    if priority:
        from priority_cases import workloads
        for name, source, stdin in workloads():
            yield name, source, [(stdin, None)], source
    else:
        for name, source, stdin, c in probes():
            yield name, source, [(stdin, None)], c
    for group in ('project5', 'special'):
        for idx, case in enumerate(json.loads((run.HERE / f'{group}.json').read_text())):
            name = f"{group}-{case.get('name', idx)}"
            yield name, case['source'], list(zip(case['inputs'], case['outputs'], strict=True)), None
    if stress:
        source, stdin, expected = run.arithmetic()
        yield 'stress-div', source, [(stdin, expected)], None
        for idx, source, inputs in run.random_batches():
            rows = (run.HERE / f'expected/{idx}.txt').read_text().splitlines()
            outputs = [row.replace(' ', '\n') + '\n' for row in rows]
            yield f'stress-{idx}', source, list(zip(inputs, outputs, strict=True)), None


def compile_case(name, inputs, c, variants):
    if c:
        ref = WORK / f'{name}.c'
        ref.write_text('int read(void); int write(int);\n' + c)
        run.link(ref, ref.with_suffix('.ref'))
        stdin = inputs[0][0]
        inputs = [(stdin, run.execute(ref.with_suffix('.ref'), stdin))]
        if name == 'sample' and inputs[0][1] != (run.ROOT / 'examples/sample.stdout').read_text():
            raise ValueError('sample reference mismatch')
    # Equal IR needs only one verification and link. Equal executables need no retiming.
    irs, binaries, programs = {}, {}, {}
    for version in ['full', *variants]:
        exe = WORK / version / name
        ll = exe.with_suffix('.ll')
        ir = ll.read_bytes()
        if ir not in irs:
            sp.run([run.OPT, '-passes=verify', '-disable-output', ll], check=True, timeout=30)
            run.link(ll, exe)
            irs[ir] = exe
            for stdin, expected in inputs:
                run.verify(exe, stdin, expected)
        canonical = irs[ir]
        binary = binaries.setdefault(canonical.read_bytes(), canonical)
        programs[version] = (canonical, binary)
    return programs, inputs[0]


def measure(programs, data, rounds):
    keys = list(dict.fromkeys(exe for _, exe in programs.values()))
    samples = {key: [] for key in keys}
    if len(keys) > 1:
        for key in keys:
            run.verify(key, *data)
        for i in range(rounds):
            offset = (i // 2) % len(keys)
            order = keys[offset:] + keys[:offset]
            for key in (reversed(order) if i % 2 else order):
                start = run.cpu_time()
                run.verify(key, *data)
                samples[key].append(1000 * (run.cpu_time() - start))
    return samples


def summarize(path):
    with path.open() as f:
        rows = list(csv.DictReader(f))
    print('off  changed_IR  changed_exe  general  original  hotspots  loops  extras  probes  induction  (geomean off/full)')
    for version in dict.fromkeys(r['off'] for r in rows):
        selected = [r for r in rows if r['off'] == version]
        original = [r for r in selected if not r['case'].startswith(('probe-', 'extra-', 'hot-', 'loop-', 'iv-'))]
        hotspots = [r for r in selected if r['case'].startswith('hot-')]
        loops = [r for r in selected if r['case'].startswith('loop-')]
        extras = [r for r in selected if r['case'].startswith('extra-')]
        induction = [r for r in selected if r['case'].startswith('iv-')]
        probes = [r for r in selected if r['case'].startswith('probe-')]
        ir, exe = (sum(r[key] == 'False' for r in original) for key in ('same_ir', 'same_exe'))
        general = [r for r in original if r['case'] in GENERAL]
        ratios = [format(statistics.geometric_mean(float(r['off/full']) for r in group), '.4f') if group else '-'
                  for group in (general, original, hotspots, loops, extras, probes, induction)]
        print(f'{version:>3} {ir:11} {exe:12} {ratios[0]:>8} {ratios[1]:>9} {ratios[2]:>9} {ratios[3]:>7} {ratios[4]:>7} {ratios[5]:>7} {ratios[6]:>10}')


def main():
    global WORK
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--induction', action='store_true', help='Test 49 (all), 49m (merge), 49b (exit test)')
    group.add_argument('--loops', action='store_true', help='Test rules 43–48 on previous and new loop workloads')
    group.add_argument('--hotspot', action='store_true', help='Test retained group B rules and 22 hotspot workloads')
    group.add_argument('--priority', action='store_true', help='Test retained rules 20 and 26–32 with extra benchmarks')
    parser.add_argument('--rounds', type=int, default=20)
    parser.add_argument('--cases', help='Comma-separated benchmark names for a focused rerun')
    parser.add_argument('--stress', action='store_true', help='Also verify arithmetic and random inputs')
    parser.add_argument('variants', nargs='*', help='IDs, e.g. 4 13 4+13')
    args = parser.parse_args()
    guards = PRIORITY if args.priority else GUARDS
    if args.induction:
        import induction_guards
        guards = induction_guards.GUARDS
        WORK = run.ROOT / 'target/induction'
    if args.loops:
        import loop_guards
        guards = loop_guards.GUARDS
        WORK = run.ROOT / 'target/loops'
    if args.hotspot:
        import hotspot_guards
        guards = hotspot_guards.GUARDS
        WORK = run.ROOT / 'target/hotspot'
    defaults = ['49', '49m', '49b'] if args.induction else sorted(
        (str(n) for rules in guards.values() for n in rules), key=int)
    args.variants = args.variants or defaults
    valid = set(defaults)
    if args.priority:
        WORK = run.ROOT / 'target/priority'
    # Allow replay of the historical experiment on a07bc8a only when that rule exists.
    if guards is GUARDS and any('4s' in v.split('+') for v in args.variants):
        shift = 'return c > 1 && Integer.bitCount(c)'
        if shift not in (IMPL / 'Arithmetic.java').read_text():
            parser.error('4s was removed. Use the a07bc8a source tree to replay the shift experiment.')
        GUARDS['Arithmetic']['4s'] = [(shift, 'return !OFF && c > 1 && Integer.bitCount(c)')]
        valid.add('4s')
    if args.rounds < 1 or any(n not in valid for v in args.variants for n in v.split('+')):
        parser.error('Expected positive rounds and IDs from ' + ', '.join(defaults))
    antlr = run.build()
    WORK.mkdir(exist_ok=True)
    suite = list(cases(args.stress, args.priority or args.hotspot or args.loops or args.induction))
    if args.hotspot or args.loops or args.induction:
        from hotspot_cases import workloads
        suite.extend((n, s, [(i, None)], s) for n, s, i in workloads())
    if args.loops or args.induction:
        from loop_cases import studies, extended
        for group_cases in (studies, extended):
            suite.extend((n, s, [(i, None)], s) for n, s, i in group_cases())
    if args.induction:
        from induction_cases import studies as induction_cases
        suite.extend((n, s, [(i, None)], s) for n, s, i in induction_cases())
    if args.cases:
        selected = set(args.cases.split(','))
        if args.priority:
            from priority_cases import extra_stores
            suite.extend((n, s, [(i, None)], s) for n, s, i in extra_stores())
        suite = [case for case in suite if not case[3] or case[0] in selected]
        missing = selected - {case[0] for case in suite if case[3]}
        if missing:
            parser.error(f'Unknown benchmark(s): {sorted(missing)}')
    sources = []
    for name, source, _, _ in suite:
        path = WORK / f'{name}.spl'
        path.write_text(source)
        sources.append(path)
    emit(antlr, sources, args.variants, guards)
    print('Emitted all variants. Checking IR and outputs...', flush=True)
    compiled = {}
    for name, _, inputs, c in suite:
        programs, data = compile_case(name, inputs, c, args.variants)
        if c:
            compiled[name] = programs, data
    print(f'Passed {sum(len(case[2]) for case in suite)} inputs per build. Timing on a single core...', flush=True)
    os.sched_setaffinity(0, {min(os.sched_getaffinity(0))})
    results = WORK
    if args.cases:
        results = WORK / 'focused'
    elif any('4s' in v for v in args.variants):
        results = WORK / 'shift'
    elif args.variants != defaults:
        results = WORK / 'custom'
    results.mkdir(exist_ok=True)
    with (results / 'results.csv').open('w', newline='') as out, (results / 'samples.csv').open('w', newline='') as raw:
        writer = csv.writer(out)
        writer.writerow(['case', 'off', 'same_ir', 'same_exe', 'full_ms', 'off_ms', 'off/full'])
        samples = csv.writer(raw)
        samples.writerow(['case', 'off', 'round', 'cpu_ms'])
        for name, (programs, data) in compiled.items():
            times = measure(programs, data, args.rounds)
            full_ir, full = programs['full']
            means = {k: statistics.mean(v) if v else None for k, v in times.items()}
            for version, (ir, exe) in programs.items():
                samples.writerows((name, version, i, f'{ms:.3f}') for i, ms in enumerate(times[exe], 1))
                if version != 'full':
                    ratio = 1.0 if full == exe else means[exe] / means[full]
                    writer.writerow([name, version, ir == full_ir, exe == full, means[full], means[exe], ratio])
            out.flush()
            raw.flush()
            print(name, flush=True)
    summarize(results / 'results.csv')


if __name__ == '__main__':
    main()
