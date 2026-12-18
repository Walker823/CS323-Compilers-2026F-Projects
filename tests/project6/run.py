#!/usr/bin/env python3
"""Build Project 6 and run standalone regression and performance tests."""
import argparse
import csv
import json
import os
from pathlib import Path
import resource
import statistics
import subprocess as sp
import sys

sys.dont_write_bytecode = True
from generators import arithmetic, memory_benchmarks, random_batches

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WORK = ROOT / 'target/team-tests'
JAR = ROOT / 'target/project.jar'
OPT = os.environ.get('P6_OPT', 'opt-19')
CLANG = os.environ.get('P6_CLANG', 'clang-19')


def build():
    configured = os.environ.get('ANTLR_JAR')
    jars = [Path(configured)] if configured else [
        ROOT / 'libs/antlr-4.13.2-complete.jar', Path('/usr/local/share/antlr/antlr.jar')]
    antlr = next((p.resolve() for p in jars if p.is_file()), None)
    if not antlr:
        sys.exit('Set ANTLR_JAR to an ANTLR4 complete JAR file.')
    os.chdir(ROOT)
    sp.run(['make', '-s', 'build', f'ANTLR_JAR={antlr}'], check=True)
    WORK.mkdir(parents=True, exist_ok=True)
    return antlr


def link(src, exe):
    sp.run([CLANG, '-O0', '-Wno-override-module', src, 'runtime/runtime.c', '-o', exe],
           check=True, timeout=30)


def compile_spl(antlr, name, source, jar=JAR):
    spl = WORK / f'{name}.spl'
    ll = WORK / f'{name}.ll'
    exe = WORK / name
    spl.write_text(source)
    with ll.open('wb') as out:
        sp.run(['java', '-Xmx128m', '-cp', f'{jar}{os.pathsep}{antlr}', 'Main',
                '--emit-ir', spl], stdout=out, check=True, timeout=30)
    sp.run([OPT, '-passes=verify', '-disable-output', ll], check=True, timeout=30)
    link(ll, exe)
    return exe


def execute(exe, stdin):
    return sp.check_output([exe], input=stdin, text=True, timeout=15)


def verify(exe, stdin, expected):
    actual = execute(exe, stdin)
    if actual != expected:
        (WORK / 'failed.stdin').write_text(stdin)
        (WORK / 'expected.stdout').write_text(expected)
        (WORK / 'actual.stdout').write_text(actual)
        raise SystemExit(f'FAIL {exe.name}. See {WORK} for input, expected and actual output.')


def check_optimizations():
    """Check that the transformations fired, independently of output and timing."""
    def ir(case):
        return (WORK / f'special-{case}.ll').read_text()

    limit = ir('inline-limit')
    if 'call i32 @spl.eight(' in limit or 'call i32 @spl.nine(' not in limit:
        sys.exit('FAIL inline-limit: expected only the nine-instruction call to remain')
    if 'call i32 @spl.' in ir('inline-nested'):
        sys.exit('FAIL inline-nested: expected both levels of calls to be inlined')
    if ir('select-values').count('select i1 ') != 2:
        sys.exit('FAIL select-values: expected a select for each result')
    if 'select i1 ' in ir('select-effects'):
        sys.exit('FAIL select-effects: conditional read must stay guarded')
    if 'and i32' not in ir('counter-rem') or 'ashr i32' in ir('counter-rem'):
        sys.exit('FAIL counter-rem: expected masking without a signed remainder correction')

    # Each fixture has a single loop. Split at its branches to ignore SSA and label IDs.
    for case, before, inside in [
        ('licm-row', ['getelementptr [2 x [3 x i32]]', 'mul i32'], ['getelementptr [3 x i32]']),
        ('licm-memory', ['getelementptr'], ['load i32']),
        ('licm-skip-div', [], ['sdiv i32', 'srem i32']),
        ('licm-divrem', ['mul i64'], []),
    ]:
        entry, body, _ = ir(case).split('  br ', 2)
        for op in before:
            if op not in entry or op in body:
                sys.exit(f'FAIL {case}: expected {op} before the loop only')
        for op in inside:
            if op not in body or op in entry:
                sys.exit(f'FAIL {case}: expected {op} in the loop only')
    print('PASS inlining, LICM, counter remainder and select checks', flush=True)


def regression(antlr):
    sample = ROOT / 'examples/sample.spl'
    verify(compile_spl(antlr, 'sample', sample.read_text()),
           sample.with_suffix('.stdin').read_text(), sample.with_suffix('.stdout').read_text())
    print('PASS Project 6 sample', flush=True)
    for group in ('project5', 'special'):
        count = 0
        for idx, case in enumerate(json.loads((HERE / f'{group}.json').read_text())):
            name = f"{group}-{case.get('name', idx)}"
            exe = compile_spl(antlr, name, case['source'])
            for stdin, expected in zip(case['inputs'], case['outputs'], strict=True):
                verify(exe, stdin, expected)
                count += 1
        print(f'PASS {group}: {count} inputs', flush=True)
    check_optimizations()


def stress(antlr):
    source, stdin, expected = arithmetic()
    verify(compile_spl(antlr, 'arithmetic', source), stdin, expected)
    print(f'PASS arithmetic: {len(expected.splitlines()) // 2} pairs', flush=True)
    for batch, source, inputs in random_batches():
        exe = compile_spl(antlr, f'random-{batch}', source)
        rows = (HERE / f'expected/{batch}.txt').read_text().splitlines()
        for stdin, row in zip(inputs, rows, strict=True):
            verify(exe, stdin, row.replace(' ', '\n') + '\n')
        print(f'PASS random-{batch}: 70 functions x {len(inputs)} inputs', flush=True)


def cpu_time():
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    return usage.ru_utime + usage.ru_stime


def benchmark_cases():
    for path in [ROOT / 'examples/sample.spl', *sorted((HERE / 'benchmarks').glob('*.spl'))]:
        yield path.stem, path.read_text(), path.with_suffix('.stdin').read_text()
    yield from memory_benchmarks()


def benchmark(antlr):
    if hasattr(os, 'sched_getaffinity'):
        os.sched_setaffinity(0, {min(os.sched_getaffinity(0))})
    rounds = int(os.getenv('BENCH_ROUNDS', '10'))
    if rounds < 1:
        sys.exit('BENCH_ROUNDS must be positive')
    versions = ('P5_JAR', 'P0_JAR', 'FIRST_JAR')
    jars = {name: Path(os.environ[name]) for name in versions if os.getenv(name)}
    jars['current'] = JAR
    header = ['case', 'C_ms', *(f'{key}_ms' for key in jars), 'C/current']
    if 'FIRST_JAR' in jars:
        header.extend(['first/current', 'same_IR'])
    print(*header, flush=True)
    with (WORK / 'benchmark.csv').open('w', newline='') as output:
        writer = csv.writer(output)
        writer.writerow(header)
        for case, source, stdin in benchmark_cases():
            c = WORK / f'{case}.c'
            c.write_text('int read(void); int write(int);\n' + source)
            programs = {'C': c.with_suffix('.ref')}
            link(c, programs['C'])
            for name, jar in jars.items():
                programs[name] = compile_spl(antlr, f'{case}-{name}', source, jar)
            expected = execute(programs['C'], stdin)
            samples = {key: [] for key in programs}
            keys = list(programs)
            for exe in programs.values():
                verify(exe, stdin, expected)
            for n in range(rounds):
                # Rotate the starting version too, so a third version never stays in the middle.
                start = (n // 2) % len(keys)
                order = keys[start:] + keys[:start]
                for key in (reversed(order) if n % 2 else order):
                    t = cpu_time()
                    verify(programs[key], stdin, expected)
                    samples[key].append((cpu_time() - t) * 1000)
            means = {key: statistics.mean(times) for key, times in samples.items()}
            row = [case, *(f'{x:.3f}' for x in means.values()),
                   f"{means['C']/means['current']:.3f}"]
            if 'FIRST_JAR' in jars:
                before = (WORK / f'{case}-FIRST_JAR.ll').read_bytes()
                after = (WORK / f'{case}-current.ll').read_bytes()
                row.extend([f"{means['FIRST_JAR']/means['current']:.3f}", before == after])
            writer.writerow(row)
            output.flush()
            print(*row, flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    suites = {'regression': regression, 'stress': stress, 'bench': benchmark}
    parser.add_argument('suite', choices=[*suites, 'all'], nargs='?', default='all')
    args = parser.parse_args()
    antlr = build()
    for name, run in suites.items():
        if args.suite in (name, 'all'):
            run(antlr)
