#!/usr/bin/env python3
"""Black-box specification tests; expected diagnostics are independent of the analyzer."""
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
JAVA = os.environ.get('JAVA', 'java')
ANTLR = os.environ.get('ANTLR_JAR', 'libs/antlr-4.13.2-complete.jar')
COMMAND = [JAVA, '-Xmx128m', '-cp', f'target/project4.jar:{ANTLR}', 'Main']
CASES = []


def case(name, source, expected):
    CASES.append((name, source, expected.rstrip() + '\n'))


def error(kind, token, line=0):
    return f'Error {kind} at Line {line}: {token}\n'


P = 'struct P { int x; }; '
Q = 'struct Q { int x; }; '
LOCAL = 'struct P p; int a[2]; int x; '


def body_error(name, expression, kind, token):
    case(name, P + 'int main() { ' + LOCAL + expression + '; return 0; }', error(kind, token))


case('self-initialization', 'int f() { int x = x; return x; }', 'OK\nFunction f(): int')
case('direct-recursion', 'int f(int x) { return f(x); }', 'OK\nFunction f(int x): int')
case('forward-function', 'int f() { return later(); } int later() { return 0; }',
     error('UNDECLARED_IDENTIFIER', 'later'))
case('forward-variable', 'int f() { return x; } int x;', error('UNDECLARED_IDENTIFIER', 'x'))
case('parameter-local-conflict', 'int f(int x) { int x; return x; }', error('REDEFINED_SYMBOL', 'x'))
case('duplicate-parameter', 'int f(int x, int x) { return x; }', error('REDEFINED_SYMBOL', 'x'))
case('variable-function-conflict', 'int f; int f() { return 0; }', error('REDEFINED_SYMBOL', 'f'))
case('duplicate-struct', P + P, error('REDEFINED_STRUCT', 'P'))
case('duplicate-field', 'struct P { int x; int x; };', error('DUPLICATE_MEMBER', 'x'))
case('self-struct', 'struct P { struct P p; };', error('UNDEFINED_STRUCT', 'P'))
case('forward-struct', 'struct P { struct Q q; };' + Q, error('UNDEFINED_STRUCT', 'Q'))
case('invalid-struct-not-registered', 'struct P { int x; int x; };\nstruct P p;',
     error('DUPLICATE_MEMBER', 'x') + error('UNDEFINED_STRUCT', 'P', 1))
case('invalid-variable-not-registered', 'int f() { struct Missing x; return x; }',
     error('UNDEFINED_STRUCT', 'Missing') + error('UNDECLARED_IDENTIFIER', 'x'))
case('invalid-return-still-check-body', 'struct Missing f() { return missing; }',
     error('UNDEFINED_STRUCT', 'Missing') + error('UNDECLARED_IDENTIFIER', 'missing'))
case('invalid-param-still-check-body', 'int f(struct Missing p, int x) { return p + x; }',
     error('UNDEFINED_STRUCT', 'Missing') + error('UNDECLARED_IDENTIFIER', 'p'))
case('scope-exit', 'int f() { { int x; } return x; }', error('UNDECLARED_IDENTIFIER', 'x'))
case('sibling-scope', 'int f() { if (1) { int x; } else { x; } return 0; }',
     error('UNDECLARED_IDENTIFIER', 'x'))
case('shadow-restore', 'int x; int f(int p) { { int p; p = 1; } { int x; } return x + p; }',
     'OK\nVariable x: int\nFunction f(int p): int')
case('independent-namespaces', 'struct P { int P; }; int P; struct P p;',
     'OK\nStruct P\n  Field P: int\nVariable P: int\nVariable p: struct P')
case('zero-array-and-order', 'int z[0][2];' + P + 'int f(int a[2][3]) { return a[0][0]; }',
     'OK\nStruct P\n  Field x: int\nVariable z: int[0][2]\nFunction f(int[2][3] a): int')
case('function-as-variable', 'int f() { return f; }', error('NOT_VARIABLE', 'f'))
body_error('variable-as-function', 'x()', 'NOT_FUNCTION', 'x')
case('shadow-function-with-parameter', 'int f(int f) { return f(); }', error('NOT_FUNCTION', 'f'))
for op in ['+', '-', '!']:
    body_error('unary-' + op, op + 'p', 'BAD_UNARY_OPERAND', op)
for op in ['+', '-', '*', '/', '%', '^', '<', '<=', '>', '>=', '==', '!=', '&&', '||']:
    body_error('binary-' + op, 'p ' + op + ' p', 'BAD_BINARY_OPERAND', op)
    case('valid-binary-' + op, 'int f() { return 1 ' + op + ' 2; }', 'OK\nFunction f(): int')
case('valid-unary', 'int f() { return +1 + -2 + !0; }', 'OK\nFunction f(): int')
body_error('scalar-index', 'x[0]', 'EXPECTED_ARRAY', '[')
body_error('struct-index', 'a[p]', 'BAD_INDEX_TYPE', '[')
body_error('scalar-member', 'x.field', 'EXPECTED_STRUCT', '.')
body_error('unknown-member', 'p.field', 'UNKNOWN_MEMBER', 'field')
body_error('constant-target', '10 = p', 'INVALID_ASSIGNMENT_TARGET', '=')
body_error('arithmetic-target', '(x + 1) = p', 'INVALID_ASSIGNMENT_TARGET', '=')
body_error('array-target', 'a = a', 'INVALID_ASSIGNMENT_TARGET', '=')
body_error('assignment-target', '(x = 1) = p', 'INVALID_ASSIGNMENT_TARGET', '=')
body_error('assignment-mismatch', 'x = p', 'TYPE_MISMATCH', '=')
case('subarray-target', 'int f() { int a[2][3]; a[0] = a[1]; return 0; }',
     error('INVALID_ASSIGNMENT_TARGET', '='))
case('array-field-target', 'struct P { int a[2]; }; int f() { struct P p; p.a = p.a; return 0; }',
     error('INVALID_ASSIGNMENT_TARGET', '='))
case('distinct-struct-definitions', P + Q + 'int f() { struct P p; struct Q q; p = q; return 0; }',
     error('TYPE_MISMATCH', '='))
case('initialization-mismatch', P + 'int f() { struct P p; int x = p; return 0; }',
     error('TYPE_MISMATCH', '='))
case('array-initialization', 'int f() { int a[2]; int b[2] = a; return 0; }',
     error('ARRAY_INITIALIZER_NOT_SUPPORTED', 'b'))
case('array-initialization-priority', P + 'int f() { struct P p; int b[2] = p; return 0; }',
     error('ARRAY_INITIALIZER_NOT_SUPPORTED', 'b'))
case('return-mismatch', P + 'int f() { struct P p; return p; }', error('TYPE_MISMATCH', 'return'))
for keyword in ['if', 'while']:
    case('condition-' + keyword, P + 'int f() { struct P p; ' + keyword + '(p) {} return 0; }',
         error('BAD_CONDITION_TYPE', keyword))
case('condition-still-check-blocks', P + 'int f() { struct P p; if(p) { a; } else { b; } return 0; }',
     error('BAD_CONDITION_TYPE', 'if') + error('UNDECLARED_IDENTIFIER', 'a') + error('UNDECLARED_IDENTIFIER', 'b'))
case('argument-count', 'int f(int x) { return x; } int g() { return f(); }',
     error('BAD_ARGUMENT_COUNT', 'f'))
case('argument-types-token', P + 'int f(int x) { return x; } int g() { struct P p; return f((p)); }',
     error('BAD_ARGUMENT_TYPE', '('))
case('multiple-argument-types', P + 'int f(int x, int y) { return x; } int g() { struct P p; return f(p,p); }',
     error('BAD_ARGUMENT_TYPE', 'p') * 2)
case('array-dimensions', 'int f(int a[2][3]) { return 0; } int g() { int a[3][2]; return f(a); }',
     error('BAD_ARGUMENT_TYPE', 'a'))
case('array-length', 'int f(int a[2]) { return 0; } int g() { int a[3]; return f(a); }',
     error('BAD_ARGUMENT_TYPE', 'a'))
case('matching-array-argument', 'int f(int a[2][3]) { return a[0][0]; } int g() { int a[2][3]; return f(a); }',
     'OK\nFunction f(int[2][3] a): int\nFunction g(): int')
case('subarray-argument', 'int f(int a[3]) { return 0; } int g() { int a[2][3]; return f(a[0]); }',
     'OK\nFunction f(int[3] a): int\nFunction g(): int')
case('count-skips-type-comparison', P + 'int f(int x) { return x; } int g() { struct P p; return f(p,missing); }',
     error('BAD_ARGUMENT_COUNT', 'f') + error('UNDECLARED_IDENTIFIER', 'missing'))
case('missing-call-checks-arguments', 'int f() { return absent(a,b); }',
     error('UNDECLARED_IDENTIFIER', 'absent') + error('UNDECLARED_IDENTIFIER', 'a') + error('UNDECLARED_IDENTIFIER', 'b'))
case('nonfunction-checks-arguments', 'int f() { int x; return x(missing); }',
     error('NOT_FUNCTION', 'x') + error('UNDECLARED_IDENTIFIER', 'missing'))
case('no-cascade-return', 'int f() { return missing + 1; }', error('UNDECLARED_IDENTIFIER', 'missing'))
case('no-cascade-target', 'int f() { missing.x[0] = 1; return 0; }', error('UNDECLARED_IDENTIFIER', 'missing'))
case('no-cascade-unary', P + 'int f() { struct P p; return -p + 1; }', error('BAD_UNARY_OPERAND', '-'))
case('no-cascade-call', P + 'int f(int x) { return x; } int g() { struct P p; return f(p) + 1; }',
     error('BAD_ARGUMENT_TYPE', 'p'))
case('independent-operands', 'int f() { return a + b; }',
     error('UNDECLARED_IDENTIFIER', 'a') + error('UNDECLARED_IDENTIFIER', 'b'))
case('independent-index', P + 'int f() { struct P p; return missing[p]; }',
     error('UNDECLARED_IDENTIFIER', 'missing') + error('BAD_INDEX_TYPE', '['))
case('two-array-errors', P + 'int f() { struct P p; return 1[p]; }',
     error('EXPECTED_ARRAY', '[') + error('BAD_INDEX_TYPE', '['))
case('independent-binary-type', P + 'int f() { struct P p; return missing + p; }',
     error('UNDECLARED_IDENTIFIER', 'missing') + error('BAD_BINARY_OPERAND', '+'))
case('independent-array-initializer', 'int f() { int a[2] = missing; return 0; }',
     error('UNDECLARED_IDENTIFIER', 'missing') + error('ARRAY_INITIALIZER_NOT_SUPPORTED', 'a'))
case('multiline-token-lines', 'int f() {\n int a[2];\n return\n a;\n}', error('TYPE_MISMATCH', 'return', 2))
case('line-sorting', 'int f() {\n int a[2] =\n missing;\n return 0;\n}',
     error('ARRAY_INITIALIZER_NOT_SUPPORTED', 'a', 1) + error('UNDECLARED_IDENTIFIER', 'missing', 2))
case('legal-composite', '''struct P { int x; int a[2]; };
struct Box { struct P p; };
struct P make() { struct P p; return p; }
int f() {
 struct P p; struct P q = p; struct Box b; struct P ps[2]; int a[2][3]; int x; int y;
 p = q; ((x)) = y = 1; (a[0])[1] = 2; b.p.x = 3; ps[0].a[1] = 4;
 make().x; a; p; b; p = make(); return 0;
}''', 'OK\nStruct P\n  Field x: int\n  Field a: int[2]\nStruct Box\n  Field p: struct P\nFunction make(): struct P\nFunction f(): int')
for target in ['make()', 'make().x', 'make().a[0]', '(p = p).x', '(p = p).a[0]']:
    case('temporary-target-' + target,
         'struct P { int x; int a[2]; }; struct P make() { struct P p; return p; } '
         + 'int f() { struct P p; ' + target + ' = 1; return 0; }', error('INVALID_ASSIGNMENT_TARGET', '='))
case('no-flow-or-bounds-checks', 'int f() { int a[0]; a[99] = 1; }', 'OK\nFunction f(): int')


def main():
    import difflib
    failures = 0
    for name, source, expected in CASES:
        result = subprocess.run(COMMAND, input=source, text=True, capture_output=True, cwd=ROOT, timeout=10)
        if result.returncode or result.stdout != expected or result.stderr:
            failures += 1
            print(f'[FAIL] {name}\n{source}')
            print(''.join(difflib.unified_diff(expected.splitlines(True), result.stdout.splitlines(True),
                                             fromfile='expected', tofile='actual')), end='')
            print(result.stderr)
    print(f'Specification tests: {len(CASES) - failures}/{len(CASES)} passed')
    raise SystemExit(bool(failures))


if __name__ == '__main__':
    main()
