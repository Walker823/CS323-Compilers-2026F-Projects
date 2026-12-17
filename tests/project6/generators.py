"""Deterministic SPL stress tests. Keep the seed and draw order in sync with expected/."""
import random


def arithmetic():
    rng = random.Random(323)
    divisors = [2, 3, 4, 5, 7, 8, 9, 10, 17, 31, 32, 33, 97, 100003,
                65535, 65536, 65537, 2**30, 2**30-1, 2**30+1, 2**31-1]
    divisors += [rng.randrange(2, 2**31) for _ in range(45)]
    divisors += [-d for d in divisors] + [-2**31, 1]
    numbers = [-2**31, 2**31-1, 0, 1, -1]
    numbers += [x for d in divisors for x in (d-1, d, d+1) if -2**31 <= x < 2**31]
    numbers += [rng.randint(-2**31, 2**31-1) for _ in range(1024)]
    body = ''.join(f'write(x/({d}));write(x%({d}));\n' for d in divisors)
    source = 'int main0(){int n=read();while(n){int x=read();\n' + body + 'n=n-1;}return 0;}'
    stdin = ' '.join(map(str, [len(numbers), *numbers])) + '\n'
    output = []
    for x in numbers:
        for d in divisors:
            q = abs(x) // abs(d) * (-1 if x*d < 0 else 1)
            output.extend((str(q), str(x-q*d)))
    return source, stdin, '\n'.join(output) + '\n'


def random_batches():
    rng = random.Random(323)
    pick = rng.choice

    def expr(depth=3):
        if depth < 1 or rng.random() < .26:
            return pick(['x', 'y', 'z', 'a', 'b', '1', '0', '0', '-2', '7', '19'])
        op = pick(['+', '*', '-', '<', '>', '==', '!=', '&&', '||', '&&', '||',
                   'assign', '!', '%', '/', '^'])
        if op == 'assign':
            return f"({pick('xyz')}={expr(depth-1)})"
        if op == '!':
            return f'(!{expr(depth-1)})'
        right = pick([2, 3, 4, 5, 6, 7, 9, 12]) if op in ('%', '/', '^') else expr(depth-1)
        return f'({expr(depth-1)}{op}{right})'

    def body(depth):
        code = ''
        for _ in range(rng.randint(1, 3)):
            t = rng.random()
            if depth and t < .26:
                code += f'if({expr()}){{{body(depth-1)}}}'
                if rng.random() < .6:
                    code += f'else{{{body(depth-1)}}}'
            elif depth and t < .5:
                i = f'i{depth}'
                test = pick([f'{i}<4', f'{i}<3&&{expr()}', f'({i}={i}+1)<4', f'{i}<5'])
                code += f'{{int {i}=0;while({test}){{{body(depth-1)}{i}={i}+1;}}}}'
            else:
                code += f"{pick('xyz')}={expr()};"
        return code

    for batch in range(5):
        functions = []
        calls = []
        for j in range(70):
            functions.append(f'int f{j}(int a,int b){{int x=a;int y=b;int z=1;'
                             + body(3) + 'return x+y*37+z*113;}')
            calls.append(f'write(f{j}(a,b));')
        source = '\n'.join(functions) + '\nint main0(){int a=read();int b=read();' + ''.join(calls) + 'return 0;}'
        inputs = [(0, 0), (1, -1), (-2, 30), (2**31-1, -2**31)]
        inputs += [(rng.randint(-100, 100), rng.randint(-100, 100)) for _ in range(16)]
        yield batch, source, [f'{a} {b}\n' for a, b in inputs]


def memory_benchmarks():
    """SPL/C common subset, with bounded integer arithmetic for the supplied inputs."""
    # Hold the number of element visits roughly constant as row strides change.
    widths = (63, 96, 144, 224, 255)
    # Also measure short loops and power-of-two strides with the same addition kernel.
    for width in (*widths, 2, 4, 8, 16, 32, 64, 128, 256):
        for op, label in (('+', 'add'), ('*', 'mul')):
            if op == '*' and width not in widths:
                continue
            source = f"""int a[256][{width}];
int b[256][{width}];
int main0() {{
    int n = read();
    int i = 0;
    int j = 0;
    int s = 0;
    while (i < 256) {{
        j = 0;
        while (j < {width}) {{
            a[i][j] = i % 7;
            b[i][j] = j % 5;
            j = j + 1;
        }}
        i = i + 1;
    }}
    while (n > 0) {{
        i = 0;
        while (i < 256) {{
            j = 0;
            while (j < {width}) {{
                s = s + a[i][j] {op} b[i][j];
                j = j + 1;
            }}
            i = i + 1;
        }}
        n = n - 1;
    }}
    write(s);
    return 0;
}}
"""
            yield f'{label}-{width}', source, f'{16000000 // (256 * width)}\n'

    # Two consumers of each load, with different register pressure.
    for count in (2, 4, 8, 12):
        terms = ' + '.join(f'a[i+{j}]' for j in range(count))
        weighted = ' + '.join(f'a[i+{j}]*{j+2}' for j in range(count))
        yield f'reuse-{count}', f"""int a[256];
int main0() {{
    int i = 0;
    while (i < 256) {{ a[i] = i % 3; i = i + 1; }}
    int n = read();
    int x = 0;
    int y = 0;
    while (n > 0) {{
        i = 0;
        while (i < 240) {{
            x = x + {terms};
            y = y + {weighted};
            i = i + 1;
        }}
        n = n - 1;
    }}
    write(x);
    write(y);
    return 0;
}}
""", '25000\n'
