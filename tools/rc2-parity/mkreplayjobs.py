"""mkreplayjobs.py REPLAY_DIR JOBS_ALL GEN_DIR OUT [astral.txt] — Gate A jobs: each recorded part's prompt ids (req_000.bin) and transcript
(from the app jobs file, or the synthetic non-BMP part's text), for Rc2ParityTest#parts -e replay / VOX_RC2_REPLAY."""
import json,struct,sys
R=sys.argv[1]; J=json.load(open(sys.argv[2]))['jobs']; by={j['sid']:j for j in J}; GEN=sys.argv[3]; OUT=sys.argv[4]; AST=sys.argv[5] if len(sys.argv)>5 else None
sids=['ivod_16741__p0','ivod_17061__p0','moneyshow_20260709__p0','alimeeting_R2108_M3206__p0','alimeeting_R8006_M8012__p0','moneyshow_20260616__p0','ivod_16741__astral']
out=[]
for s in sids:
    b=open(f'{R}/{s}/req_000.bin','rb').read(16+4*40000)
    assert b[:4]==b'RPL1'; n,V,K=struct.unpack('<3i',b[4:16]); ids=list(struct.unpack(f'<{n}i',b[16:16+4*n]))
    if s in by:
        tx=by[s]['transcript']; same=by[s]['ids']==ids; dom=by[s]['dom']
    else:
        tx=open(AST,encoding='utf-8').read(); same=None; dom='q12'
    g=json.load(open(f'{GEN}/{s}.json'))
    print(s,n,V,K,'ids==jobs54' if same else same, 'prompt_tokens', g.get('usage',{}).get('prompt_tokens'))
    out.append(dict(sid=s,dom=dom,transcript=tx,ids=ids))
json.dump({'jobs':out},open(OUT,'w'),ensure_ascii=False)
