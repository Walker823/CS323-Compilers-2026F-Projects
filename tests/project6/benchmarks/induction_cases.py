"""Independent counters in the common SPL/C subset, with bounded signed arithmetic."""


def studies():
    for name, init, step, term in [
        ('equal', '0', 'j+1', 'i%31+j%31'),
        ('equal-sum', '0', '1+j', '(i+j)%37'),
        ('offset', '7', 'j+1', 'i%13+j%17'),
        ('offset-pair', '-9', 'j+1', '(i+j)%71'),
        ('scale', '0', 'j+4', 'i%17+j%23'),
        ('scale-neg', '0', 'j-3', '(i+j)%37'),
        ('bound', '7', 'j+3', 'j%31'),
        ('bound-neg', '9', 'j-1', 'j%37'),
        ('bound-even', '5', 'j+2', 'j%43'),
        ('bound-input', 'x', 'j+5', 'j%47'),
        ('period', '7', 'j+4', 'j%31'),
    ]:
        source = f'''int main0(){{
 int n=read();int x=read();int i=0;int j={init};int s=0;
 while(i<n){{s=s+({term});j={step};i=i+1;}}
 write(s);write(i);write(j);return 0;
}}
'''
        yield 'iv-' + name, source, '5000000 17\n'

    for name, width, init, step, body in [
        ('array-equal', 1024, 0, 1, 's=s+a[i]+a[j];'),
        ('array-offset', 1024, 3, 1, 's=s+a[i]+a[j];'),
        ('array-scale', 1024, 0, 2, 's=s+a[i]+a[j];'),
        ('array-bound', 1024, 11, 2, 's=s+a[j];'),
        ('array-tail', 1021, 11, 3, 's=s+a[j];'),
        ('array-back', 1024, 1023, -1, 's=s+a[j];'),
        ('array-copy', 1024, 3, 1, 'b[i]=a[j]+r;'),
        ('array-store', 1024, 7, 3, 'b[j]=r+j;'),
    ]:
        source = f'''int a[4096];int b[4096];
int main0(){{
 int r=read();int i=0;int j=0;int s=0;
 while(i<4096){{a[i]=i%43;i=i+1;}}
 while(r>0){{i=0;j={init};while(i<{width}){{{body}j=j+({step});i=i+1;}}r=r-1;}}
 write(s);write(j);write(i);write(b[37]);return 0;
}}
'''
        yield 'iv-' + name, source, '5500\n'
