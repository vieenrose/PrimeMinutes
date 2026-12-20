import json,os,re,sys
from transformers import AutoTokenizer
R="/home/luigi/.cache/optC_q12fix/decode_v2_1/arms/rc2_v2_1"
OUT=sys.argv[1]
tok=AutoTokenizer.from_pretrained("/dev/shm/g0m_rco")
card=json.load(open(sys.argv[2]))
PROMPT=card["one_pass"]["prompt"].replace("{len}","1500 至 1900")
jobs=json.load(open(R+"/jobs.json"))
dom={j["sid"]:j["dom"] for j in jobs}
sids=sys.argv[3].split(",")
dev=[];ref={}
for sid in sids:
    tx=open(f"/home/luigi/meeting-summarizer/data/v5/n32k/{dom[sid]}/transcripts/{sid}.txt").read()
    msg=PROMPT.replace("{transcript}",tx)
    text=tok.apply_chat_template([{"role":"user","content":msg}],tokenize=False,add_generation_prompt=True,enable_thinking=False)
    ids=tok(text,add_special_tokens=False)["input_ids"]
    g=json.load(open(f"{R}/gen/all/{sid}.json"))
    ok=len(ids)==g["usage"]["prompt_tokens"]
    print(sid,len(ids),g["usage"]["prompt_tokens"],"PROMPT_OK" if ok else "PROMPT_MISMATCH",flush=True)
    ref_ids=tok(g["raw_pass1"],add_special_tokens=False)["input_ids"]
    dev.append({"sid":sid,"transcript":tx,"ids":ids,"ref_ids":ref_ids})
    ref[sid]={"dom":dom[sid],"prompt_tokens":g["usage"]["prompt_tokens"],"raw":g["raw"],"raw_pass1":g["raw_pass1"],
      "raw_pass1_ids":tok(g["raw_pass1"],add_special_tokens=False)["input_ids"],"prose":g["prose"],"plan":g.get("plan"),
      "finish_reason":g["finish_reason"],"fin_pass1":g.get("fin_pass1"),"restart_guard":g.get("restart_guard"),"v2_meta":g.get("v2_meta"),"usage":g["usage"]}
SYS="你是會議助理。只能根據下列會議摘錄回答問題，不得加入摘錄以外的資訊。每個論點後面附上出處標籤，格式與摘錄開頭的標籤完全相同，例如 [[2]]。問題的用詞可能和摘錄不同，請找意思相同的內容。只有在每段摘錄都沒有相關內容時，才說「會議記錄中沒有提到」。回答請簡短，使用繁體中文。"
sys.path.insert(0,"/tmp/rc2par"); 
import importlib.util
sp=importlib.util.spec_from_file_location("probe","/home/luigi/.orca/bots/sloth/scratch/prime6_optC/q12fix_chain/harvest/rc2_parity/probe.py")
pr=importlib.util.module_from_spec(sp); sp.loader.exec_module(pr)
probes=[]
for name,user,system,mt in (("rag_answerable",pr.RAG_USER,pr.SYS,200),("rag_abstention",pr.ABSTAIN_USER,pr.SYS,200),("title",pr.TITLE_Q,None,64)):
    msgs=([{"role":"system","content":system}] if system else [])+[{"role":"user","content":user}]
    text=tok.apply_chat_template(msgs,tokenize=False,add_generation_prompt=True,enable_thinking=False)
    probes.append({"name":name,"ids":tok(text,add_special_tokens=False)["input_ids"],"max_tokens":mt})
json.dump({"jobs":dev,"probes":probes},open(OUT+"/jobs_dev.json","w"),ensure_ascii=False)
json.dump(ref,open(OUT+"/jobs_ref.json","w"),ensure_ascii=False)
