#!/usr/bin/env python3
"""compare_replay.py APP_DIR REPLAY_DIR GEN_DIR — Gate A: the app's replay outputs (<sid>.replay.json, Rc2ParityTest#parts -e replay /
VOX_RC2_REPLAY) vs the reference: GEN_DIR/<sid>.json (onepass_v2_1.py) and REPLAY_DIR/<sid>/req_NNN.json (lt_server_v2_1_rec.py).
Tokens: the replay report (prompt of every request, fed token of every step) and pass 1; characters: raw, plan, prose (merge6), pass-1 raw.
Exit 1 unless 0 token and 0 character differences."""
import json,sys,os,re,glob
app, R, G = sys.argv[1:4]
def first_diff(a,b):
    for i,(x,y) in enumerate(zip(a,b)):
        if x!=y: return i
    return None if len(a)==len(b) else min(len(a),len(b))
def ndiff(a,b):
    import difflib
    sm=difflib.SequenceMatcher(None,a,b,autojunk=False); return sum(max(i2-i1,j2-j1) for t,i1,i2,j1,j2 in sm.get_opcodes() if t!='equal')
HEAD=re.compile(r"^\s*#+\s*(決定|待辦)[^\n]*$", re.M)
def merge6(p):   # merge6.py (s12_rag_rl/lt_g1f1sp_ragrl_dev_s2), the per-part post-filter: verbatim logic
    k = HEAD.search(p); head, tail = (p[:k.start()], p[k.start():]) if k else (p, '')
    pre, bl = [], []
    for l in head.split('\n'):
        if l.startswith('## '): bl.append([l[3:].strip(), []])
        elif bl: bl[-1][1].append(l)
        else: pre.append(l)
    if len(bl) <= 6: return p
    L = lambda b: len(re.sub(r'\s', '', ''.join(b[1])))
    while len(bl) > 6:
        i = min(range(1, len(bl)), key=lambda j: L(bl[j - 1]) + L(bl[j]))
        a, b = bl[i - 1], bl[i]
        body = [l for l in a[1] if l.strip()] + [l for l in b[1] if l.strip()]
        bl[i - 1:i + 1] = [[a[0] + '；' + b[0], body + ['']]]
    h = '\n'.join(pre) + ('\n' if pre else '') + '\n'.join('## ' + t + '\n' + '\n'.join(ls) for t, ls in bl)
    return h.rstrip() + '\n' + ('\n' + tail if tail else '')
STOPS={106,1,50}
tot_tok=tot_chr=0; rows=[]
for f in sorted(glob.glob(f'{app}/*.replay.json')):
    a=json.load(open(f)); sid=a['sid']; g=json.load(open(f'{G}/{sid}.json')); g['prose_m6']=merge6(g['prose'])
    reqs=sorted(glob.glob(f'{R}/{sid}/req_*.json')); refout=[json.load(open(q)) for q in reqs]
    rep=a.get('replay_report','')
    mm=re.search(r'summary: (\d+) requests, (\d+) steps, (\d+) mismatches, (\d+) recorded steps unused',rep)
    # tokens: app pass-1 tokens vs the reference's request 0 output
    r0=refout[0]['out']; r0=json.loads(r0) if isinstance(r0,str) else r0
    at=a.get('pass1_tokens'); at=json.loads(at) if isinstance(at,str) else at
    at=list(at or []); stop_ok = (not at or at[-1] in STOPS) if refout[0].get('finish')=='stop' else True
    if refout[0].get('finish')=='stop' and at and at[-1] in STOPS: at=at[:-1]
    tokd=first_diff(at,r0) if stop_ok else 0
    fields=[('raw','raw'),('plan','plan'),('prose','prose_m6'),('pass1_raw','raw_pass1')]
    cd={k:ndiff(a.get(k) or '',g.get(r) or '') for k,r in fields}
    unexp=0
    for q in re.finditer(r'request (\d+): app stopped after (\d+) steps, (\d+) recorded steps unused',rep):
        ri,ap,un=map(int,q.groups()); ro=refout[ri]; o=ro['out']; o=json.loads(o) if isinstance(o,str) else o
        if not (ro.get('finish')=='length' and un==1 and ap==len(o)): unexp+=un
    nt=(0 if tokd is None else 1)+(int(mm.group(3)) if mm else 1)+unexp; nc=sum(cd.values())
    tot_tok+=nt; tot_chr+=nc
    rows.append((sid,len(refout),mm.groups() if mm else None,tokd,cd,a.get('fin'),g.get('finish_reason')))
    print(f"{sid}: reqs ref {len(refout)} | replay {mm.groups() if mm else 'NO SUMMARY'} | pass1 tok first diff {tokd} ({len(at or [])} vs {len(r0)}) | char diffs {cd} | fin {a.get('fin')}/{g.get('finish_reason')}")
    if nt or nc:
        for k,r in fields:
            x,y=a.get(k) or '',g.get(r) or ''; i=first_diff(x,y)
            if i is not None: print(f"   {k} @{i}: app {x[max(0,i-30):i+40]!r}\n   {' '*len(k)}      ref {y[max(0,i-30):i+40]!r}")
        print('   report:',rep.strip().replace('\n',' | ')[:1500])
print(f"TOTAL token/step mismatches {tot_tok}, char diffs {tot_chr} over {len(rows)} parts")
sys.exit(0 if tot_tok == 0 and tot_chr == 0 else 1)
