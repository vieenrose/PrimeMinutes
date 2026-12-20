import struct,sys,os
src,dst,K2=sys.argv[1],sys.argv[2],int(sys.argv[3])
os.makedirs(dst,exist_ok=True)
for f in sorted(os.listdir(src)):
    if not f.endswith('.bin'): continue
    b=open(f'{src}/{f}','rb').read(); n,V,K=struct.unpack('<3i',b[4:16]); o=16+4*n
    out=[b'RPL1'+struct.pack('<3i',n,V,K2)+b[16:o]]
    while o<len(b):
        hd=b[o:o+8]; ids=b[o+8:o+8+4*K]; vals=b[o+8+4*K:o+8+8*K]; o+=8+8*K
        out.append(hd+ids[:4*K2]+vals[:4*K2])   # torch.topk is sorted: the first K2 are the top-K2
    open(f'{dst}/{f}','wb').write(b''.join(out))
print('ok')
