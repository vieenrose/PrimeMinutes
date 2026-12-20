#!/usr/bin/env python3
"""rphdiff.py A.rph B.rph — Gate B: step-by-step comparison of two logit recordings (logit_rec.h RPH1)."""
import struct,sys
def read(p):
    b=open(p,'rb').read(); assert b[:4]==b'RPH1'; n,V,K=struct.unpack('<3i',b[4:16]); o=16+4*n; prompt=b[16:o]; steps=[]
    while o<len(b):
        t,pos=struct.unpack('<2i',b[o:o+8]); h=struct.unpack('<Q',b[o+8:o+16])[0]; ids=struct.unpack(f'<{K}i',b[o+16:o+16+4*K]); vals=struct.unpack(f'<{K}f',b[o+16+4*K:o+16+8*K]); o+=16+8*K
        steps.append((t,pos,h,ids,vals))
    return prompt,steps
pa,a=read(sys.argv[1]); pb,b=read(sys.argv[2])
print('prompt identical' if pa==pb else 'PROMPT DIFFERS', '| steps', len(a), len(b))
same=sum(x[2]==y[2] for x,y in zip(a,b)); top1=sum(x[3][0]==y[3][0] for x,y in zip(a,b)); fed=sum(x[:2]==y[:2] for x,y in zip(a,b))
mx=0.
for x,y in zip(a,b):
    dy=dict(zip(y[3],y[4]))
    for i,v in zip(x[3],x[4]):
        if i in dy: mx=max(mx,abs(v-dy[i]))
first=next((k for k,(x,y) in enumerate(zip(a,b)) if x[2]!=y[2]),None)
print(f'bit-identical steps {same}/{len(a)}, first differing step {first}, top-1 agree {top1}/{len(a)}, fed tokens agree {fed}/{len(a)}, max |dlogit| over shared top-64 {mx:.3g}')
