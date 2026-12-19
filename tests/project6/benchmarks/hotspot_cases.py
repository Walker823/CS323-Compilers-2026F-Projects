"""Supplemental hotspot workloads. Valid C and SPL, bounded signed arithmetic."""


def workloads():
    yield 'hot-tail', '''int sum(int n,int acc){
 if(n<=0){return acc;}return sum(n-1,acc+n%7);
}
int main0(){int n=read();int s=0;while(n>0){s=s+sum(500,0);n=n-1;}write(s);return 0;}
''', '9000\n'
    yield 'hot-gcd', '''int gcd(int a,int b){
 if(b==0){return a;}return gcd(b,a%b);
}
int main0(){int i=read();int s=0;while(i>0){s=s+gcd(i,97);i=i-1;}write(s);return 0;}
''', '700000\n'
    pair = 'struct Pair {int x;int y;};'
    for name, decl, init, body, result in [
        ('scalar', pair, 'struct Pair p;p.x=1;p.y=3;',
         'p.x=(p.x+p.y)%101;p.y=(p.y+v)%53;', 'p.x+p.y'),
        ('slots', '', 'int z[4];z[0]=0;z[3]=1;',
         'if(v<x){z[0]=z[0]+v;}else{z[3]=z[3]+v;}', 'z[0]+z[3]'),
        ('sum', '', '', 's=s+v;', 's'),
        ('dot', '', '', 's=s+v*b[i];', 's'),
        ('factor', '', '', 's=s+(v*x+b[i]*x);', 's'),
        ('difference', '', '', 's=s+(v*x-v*b[i]);', 's'),
        ('test', '', '', 'if(v<x){if(v<x){s=s+v;}}else{s=s+1;}', 's'),
        ('equal', '', '', 'if(v==3){s=s+v*v+x;}else{s=s+v;}', 's'),
        ('fields', pair + 'struct Pair p[1024];', '',
         'p[i].x=v;p[i].y=b[i];s=s+p[i].x+p[i].y;', 's+p[100].x+p[7].y'),
        ('indices', 'int m[1024][3];', '',
         'm[i][0]=v;m[i][2]=b[i];s=s+m[i][0]*m[i][2];', 's+m[100][0]+m[7][2]'),
        ('nested', 'int m[16][64];', 'i=0;while(i<1024){m[i/64][i%64]=a[i];i=i+1;}',
         's=s+m[v][i%64];', 's'),
        ('member', pair + 'struct Pair p[1024];', 'i=0;while(i<1024){p[i].y=b[i];i=i+1;}',
         's=s+p[i].y+v;', 's'),
        ('zero', 'int debug;', '', 'if(debug){s=s+b[i];}else{s=s+v;}', 's'),
        ('table', 'int mask[1024];', '', 's=s+v+mask[i]*x;', 's'),
        ('thread', '', '', 'int t=0;if(v<x){t=1;}if(t){s=s+v;}else{s=s+1;}', 's'),
        ('partial', '', '', 'int t=b[i];if(v<x){t=0;}if(t==0){s=s+v;}else{s=s+1;}', 's'),
        ('prefix', '', '', 'a[i]=a[i-1]+b[i];', 'a[n-1]'),
        ('rolling', '', '', 'a[i]=(a[i-1]*3+v)%113;', 'a[n-1]'),
        ('min', 'int smaller(int x,int y){if(x<y){return x;}return y;}', '',
         's=s+smaller(v,b[i]);', 's'),
        ('clamp', 'int adjust(int x,int y){if(x<y){return x+3;}return x-y;}', '',
         's=s+adjust(v,x);', 's'),
    ]:
        source = f"""{decl}
int a[1024];int b[1024];
int main0(){{
 int n=read();int r=read();int x=read();int s=0;int i=0;
 while(i<1024){{a[i]=i%11;b[i]=i%7;i=i+1;}}
 {init}
 while(r>0){{i=1;while(i<n){{int v=a[i];{body}i=i+1;}}r=r-1;}}
 write({result});return 0;
}}
"""
        yield 'hot-' + name, source, '1021 5000 6\n'
