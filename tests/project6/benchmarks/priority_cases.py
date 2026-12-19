"""Additional SPL/C common-subset workloads. Inputs keep all sums in signed i32."""


def workloads():
    # Separate kernels isolate transformations with few opportunities in the original suite.
    for name, stmt in {
        'same': 'int t=a[j];a[j]=t;s=s+t;',
        'overwrite': 'a[j]=i;a[j]=j;s=s+a[j];',
        'reassoc': 's=s+((i+67)-65)%13;',
        'roundtrip': 'int f=j<x;s=s+(f!=0);',
        'compare': 's=s+(j<x)+(x>j);',
        'logical': 's=s+(j<x&&j>12);',
    }.items():
        src = f'''int a[64];
int main0(){{
 int n=read(); int x=read(); int i=0; int s=0;
 while(i<64){{a[i]=i;i=i+1;}}
 i=0;
 while(i<n){{int j=i%64;{stmt} i=i+1;}}
 write(s);write(a[x]);return 0;
}}
'''
        yield 'probe-' + name, src, '9000000 37\n'
    # Programs with multiple stages, including loop-carried memory dependencies.
    for name, loop, result in [
        ('dot','s=s+a[i]*b[i];','s'),
        ('smooth','a[i]=(a[i-1]+a[i]+a[i+1])/3;','a[n/2]'),
        ('prefix','a[i]=(a[i-1]+b[i])%1009;', 'a[n-1]'),
        ('histogram','h[a[i]]=h[a[i]]+1;', 'h[3]'),
        ('stride','s=s+a[i]+b[n-i];','s'),
        ('copy','a[i]=b[i];s=s+a[i];','s'),
        ('checksum','int u=a[i];a[i]=u;s=s+(u>3&&b[i]<6);','s'),
        ('update','int t=b[i];a[i]=i;a[i]=t+3;s=s+a[i];','s+a[n-1]'),
        ('offset','s=s+((a[i]*3)*5+b[i]+4-1);','s'),
        ('filter','s=s+(a[i]<5||b[i]>3);','s'),
        ('bounds','int f=a[i]<b[i];s=s+(f!=0)+(b[i]>a[i]);','s'),
    ]:
        src = f'''int a[1024];int b[1024];int h[16];
int main0(){{
 int n=read();int r=read();int i=0;int s=0;
 while(i<1024){{a[i]=i%11;b[i]=i%7;i=i+1;}}
 while(r>0){{i=1;while(i<n){{{loop}i=i+1;}}r=r-1;}}
 write({result});return 0;
}}
'''
        yield 'mix-' + name, src, '1019 9000\n'


def extra_stores():
    """Additional #27 probes, selected explicitly to keep the original suite fixed."""
    for name, code in [
        ('identity', 'a[i]=a[i]+(n-n);'),
        ('sum', 'int x=a[i];a[i]=x;s=s+x;'),
        ('pair', 'int x=a[i];a[i]=x;int y=b[i];b[i]=y;s=s+x+y;'),
    ]:
        src = f"""int a[1024];int b[1024];
int main0(){{
 int n=read();int r=read();int i=0;int s=0;
 while(i<1024){{a[i]=i%11;b[i]=i%7;i=i+1;}}
 while(r>0){{i=1;while(i<n){{{code}i=i+1;}}r=r-1;}}
 write(s);write(a[n-1]);write(b[n-1]);return 0;
}}
"""
        yield 'extra-' + name, src, '1019 9000\n'
