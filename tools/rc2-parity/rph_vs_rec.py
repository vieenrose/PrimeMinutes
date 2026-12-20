#!/usr/bin/env python3
"""rph_vs_rec.py X.rph REC_DIR — a Gate B recording (RPH1, top 64) vs the PC reference's Gate A recording (req_000.bin, top 4096), same fed tokens."""
import struct,sys
def rph(p):
    b=open(p,'rb').read(); n,V,K=struct.unpack('<3i',b[4:16]); o=16+4*n; s=[]
    while o<len(b):
        t,pos=struct.unpack('<2i',b[o:o+8]); ids=struct.unpack(f'<{K}i',b[o+16:o+16+4*K]); vals=struct.unpack(f'<{K}f',b[o+16+4*K:o+16+8*K]); o+=16+8*K; s.append((t,pos,ids,vals))
    return s
def rec(p,N):
    f=open(p,'rb'); f.read(4); n,V,K=struct.unpack('<3i',f.read(12)); f.read(4*n); s=[]
    for _ in range(N):
        h=f.read(8)
        if len(h)<8: break
        t,pos=struct.unpack('<2i',h); ids=struct.unpack(f'<{K}i',f.read(4*K)); vals=struct.unpack(f'<{K}f',f.read(4*K)); s.append((t,pos,ids,vals))
    return s
a=rph(sys.argv[1]); r=rec(sys.argv[2]+'/req_000.bin',len(a))
fed=sum(x[:2]==y[:2] for x,y in zip(a,r)); top1=sum(x[2][0]==y[2][0] for x,y in zip(a,r)); mx=0.; ex=0; tot=0
for x,y in zip(a,r):
    d=dict(zip(y[2],y[3]))
    for i,v in zip(x[2],x[3]):
        if i in d: tot+=1; ex+= (v==d[i]); mx=max(mx,abs(v-d[i]))
print(f'vs PC reference recording: fed {fed}/{len(a)}, top-1 agree {top1}/{len(a)}, exact top-64 values {ex}/{tot}, max |dlogit| {mx:.3g}')
