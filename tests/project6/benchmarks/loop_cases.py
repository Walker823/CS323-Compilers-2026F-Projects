"""SPL/C common-subset benchmarks for the six group C experiments."""


def studies():
    for name, body in [
        ('motion-div', 'if(i%3==0){s=s+x%37;}else{s=s+x/97;}'),
        ('motion-arith', 'if(i%3==0){s=s+(x*3+7);}else{s=s+(x*2-1);}'),
        ('motion-nested', 'int j=0;while(j<7){s=s+x%23+j;j=j+1;}'),
        ('gvn-rem', 'int t=0;if(i%3==0){t=i%19;}else{t=i%19;}s=s+t+(i%19);'),
        ('gvn-mul', 'int v=i%11;int t=0;if(v<x){t=v*x;}else{t=x*v;}s=s+t+v*x;'),
        ('gvn-div', 'int v=i%127;int t=0;if(v<x){t=v/x;}else{t=v/x;}s=s+t+v/x;'),
    ]:
        source = f'''int main0(){{
 int n=read();int x=read();int s=0;int i=0;
 while(i<n){{{body}i=i+1;}}
 write(s);return 0;
}}
'''
        n = 950000 if name == 'motion-nested' else 4800000
        yield 'loop-' + name, source, f'{n} 7\n'

    for width, height, trips in [(256, 384, 32), (512, 512, 12), (1024, 1024, 3)]:
        for name, update in [
            ('swap', 'a[j][i]=a[j][i]+1;'),
            ('tile', 'b[i][j]=a[j][i]+r;'),
        ]:
            result = 'a[4][3]' if name == 'swap' else 'b[3][4]'
            source = f'''int a[{width}][{height}]; int b[{height}][{width}];
int main0(){{
 int i=0;int j=0;int r=read();
 while(i<{width}){{j=0;while(j<{height}){{a[i][j]=(i+j)%11;j=j+1;}}i=i+1;}}
 while(r>0){{i=0;while(i<{height}){{j=0;while(j<{width}){{{update}j=j+1;}}i=i+1;}}r=r-1;}}
 write({result});return 0;
}}
'''
            yield f'loop-{name}-{width}', source, f'{trips}\n'

    for name, bodies in [
        ('fuse-chain', ['a[i]=i%37;', 'b[i]=a[i]+r;']),
        ('fuse-reuse', ['a[i]=a[i]+1;', 'b[i]=a[i]+b[i];']),
        ('fuse-sum', ['a[i]=i%13;', 's=s+a[i];']),
        ('split-three', ['a[i]=a[i]+1;b[i]=b[i]+2;c[i]=c[i]+3;']),
        ('split-four', ['a[i]=a[i]+i;b[i]=b[i]+2;c[i]=c[i]+r;d[i]=d[i]+7;']),
        ('split-heavy', ['a[i]=(a[i]+i)%17;b[i]=(b[i]+i)%19;c[i]=(c[i]+i)%23;d[i]=(d[i]+i)%31;']),
    ]:
        loops = ''.join('i=0;while(i<4096){' + body + 'i=i+1;}' for body in bodies)
        source = f'''int a[4096];int b[4096];int c[4096];int d[4096];
int main0(){{
 int r=read();int i=0;int s=0;
 while(r>0){{{loops}r=r-1;}}
 write(s);write(a[31]);write(b[22]);write(c[14]);write(d[23]);return 0;
}}
'''
        yield 'loop-' + name, source, '850\n'


def extra():
    # Sensitivity to array lengths, row stride, and the number of streams.
    for width in (160, 320, 544):
        for name, body in [('swap','a[j][i]=a[j][i]+r;'), ('tile','b[i][j]=a[j][i]+r;')]:
            source = f'''int a[{width}][{width}];int b[{width}][{width}];
int main0(){{
 int i=0;int j=0;int r=read();
 while(i<{width}){{j=0;while(j<{width}){{a[i][j]=(i+j)%11;j=j+1;}}i=i+1;}}
 while(r>0){{i=0;while(i<{width}){{j=0;while(j<{width}){{{body}j=j+1;}}i=i+1;}}r=r-1;}}
 write(a[4][3]+b[3][4]);return 0;
}}
'''
            yield f'extra-{name}-{width}', source, f'{3000000 // (width * width)}\n'
    for count in (4, 6, 8):
        for width in (512, 8192):
            arrays = ''.join(f'int a{k}[{width}];' for k in range(count))
            body = ''.join(f'a{k}[i]=a{k}[i]+{k+1};' for k in range(count))
            output = ''.join(f'write(a{k}[{k+1}]);' for k in range(count))
            source = f'''{arrays}
int main0(){{int r=read();int i=0;
 while(r>0){{i=0;while(i<{width}){{{body}i=i+1;}}r=r-1;}}
 {output}return 0;}}
'''
            yield f'extra-stream-{count}-{width}', source, f'{2000000 // width}\n'


def stores():
    for width in (8192, 16384, 32768):
        for count in (4, 6):
            arrays = ''.join(f'int a{k}[{width}];' for k in range(count))
            outputs = ''.join(f'write(a{k}[{k+3}]);' for k in range(count))
            for name, op in [('add', '+i'), ('round', '+r')]:
                body = ''.join(f'a{k}[i]=a{k}[i]{op}+{k+1};' for k in range(count))
                source = f'''{arrays}
int main0(){{int r=read();int i=0;
 while(r>0){{i=0;while(i<{width}){{{body}i=i+1;}}r=r-1;}}
 {outputs}return 0;}}
'''
                yield f'extra-{name}-{count}-{width}', source, f'{3000000 // width}\n'


def extended():
    for name, ix, iy in [('fixed', '1', '7'), ('index', 'x', 'x+1')]:
        source = f'''int main0(){{int z[8]; int i=0; int n=read(); int x=read();
 z[{ix}]=1;z[{iy}]=3;
 while(i<n){{if(i%3==0){{z[{ix}]=z[{ix}]+1;}}else{{z[{iy}]=z[{iy}]+2;}}i=i+1;}}
 write(z[{ix}]);write(z[{iy}]);return 0;}}
'''
        yield 'loop-motion-' + name, source, '4200000 4\n'
    yield from extra()
    yield from stores()
