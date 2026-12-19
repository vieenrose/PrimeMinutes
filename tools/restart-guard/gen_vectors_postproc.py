#!/usr/bin/env python3
"""Test vectors for the Kotlin port of the v2nocap post-processing (PostProcV2.kt).

Runs the reference `postproc_v2.py` (`flatten_lists`, `merge_meeting(cap=False)`) and `merge6.py` (its per-part loop, copied
verbatim below; the script itself reads a directory) on hand-written and seeded random part summaries.

  python3 -I tools/restart-guard/gen_vectors_postproc.py /path/to/postproc_v2.py app/src/test/resources/restart_guard/postproc_v2_vectors.json
"""
import importlib.util, json, random, re, sys

ref, out = sys.argv[1], sys.argv[2]
spec = importlib.util.spec_from_file_location("postproc_v2", ref)
pp = importlib.util.module_from_spec(spec); spec.loader.exec_module(pp)
HEAD6 = re.compile(r"^\s*#+\s*(決定|待辦)[^\n]*$", re.M)          # distill/nl_util.py HEAD


def merge6(p):                                                    # merge6.py, the body of its loop
    k = HEAD6.search(p); head, tail = (p[:k.start()], p[k.start():]) if k else (p, '')
    pre, bl = [], []
    for l in head.split('\n'):
        if l.startswith('## '): bl.append([l[3:].strip(), []])
        elif bl: bl[-1][1].append(l)
        else: pre.append(l)
    if len(bl) > 6:
        L = lambda b: len(re.sub(r'\s', '', ''.join(b[1])))
        while len(bl) > 6:
            i = min(range(1, len(bl)), key=lambda j: L(bl[j - 1]) + L(bl[j]))
            a, b = bl[i - 1], bl[i]
            body = [l for l in a[1] if l.strip()] + [l for l in b[1] if l.strip()]
            bl[i - 1:i + 1] = [[a[0] + '；' + b[0], body + ['']]]
        h = '\n'.join(pre) + ('\n' if pre else '') + '\n'.join('## ' + t + '\n' + '\n'.join(ls) for t, ls in bl)
        return h.rstrip() + '\n' + ('\n' + tail if tail else '')
    return p


def split_plan(prose):
    m = re.match(r"\s*(# ?計畫[：:][^\n]*)\n+", prose)
    return (m.group(1), prose[m.end():].strip()) if m else (None, prose)


r = random.Random(20261219)
W = ["委員", "部長", "預算", "報告", "決定", "計畫", "公司", "數據", "系統", "會議", "提出", "建議", "同意", "討論", "專案", "時程", "成本", "風險"]
A = ["[0:10]", "[12:30]", "[1:02:03]", "[29:05]", "[3:40]"]


def para(n):
    return "".join("".join(r.choice(W) for _ in range(r.randint(3, 8))) + " " + r.choice(A) + "。" for _ in range(n))


def lists():
    out = []
    for key in r.sample(["決定", "待辦"], r.randint(0, 2)):
        head = r.choice(["## ", "## ", "# ", "### ", ""]) + key
        items = r.choice([["- 無"], ["- " + para(1)], ["- " + para(1), "- " + para(1)], ["1. " + para(1), "2、" + para(1)], ["* " + para(1), "• 項目 [1:00]；", "- 無"], []])
        out.append(head + "\n\n" + r.choice(["\n", ""]).join(items) if r.random() < 0.5 else head + "\n" + "\n".join(items))
    return "\n\n".join(out)


def part():
    n = r.choice([0, 1, 2, 3, 5, 6, 7, 8, 9, 12])
    secs = []
    for k in range(n):
        sep = r.choice(["\n", "\n\n"])
        secs.append(f"## 主題{k}" + r.choice(["", "，補充"]) + sep + para(r.randint(0, 6)) + r.choice(["", "\n", "\n\n"]) + (para(2) if r.random() < 0.3 else ""))
    pre = r.choice(["", "", "前言一句 [0:01]。\n\n"])
    body = pre + "\n\n".join(secs)
    ls = lists()
    if ls: body = (body + "\n\n" + ls)
    return r.choice(["", "\n"]) * 0 + body.strip()


cases = []
for i in range(300):
    k = r.choice([1, 1, 1, 2, 3])
    prose_in = [part() for _ in range(k)]
    m6 = [merge6(p) for p in prose_in]
    final, info = pp.merge_meeting(m6, cap=False)
    cases.append({"parts": prose_in, "merge6": m6, "final": final, "bypass": info["bypass"]})
flat = [t for t in ["- 一 [0:01]\n- 二 [0:02]\n\n## 乙\n\n- 三。\n\n- 四", "## 決定\n\n- 無\n\n## 待辦\n\n- 事項 [1:00]\n", "## 決定\n\n- 無\n", "1. 甲\n2、乙\n3) 丙", "文字\n- 甲。；\n\n- 乙，\n文字二"]]
flat_cases = [{"text": t, "flat": pp.flatten_lists(t)} for t in flat] + [{"text": c["merge6"][0], "flat": pp.flatten_lists(c["merge6"][0])} for c in cases[:80]]
body = [{"text": c["merge6"][0], "n": pp.body_chars(c["merge6"][0])} for c in cases[:80]]
json.dump({"reference": "postproc_v2.py + merge6.py", "cases": cases, "flat": flat_cases, "body": body}, open(out, "w"), ensure_ascii=False, indent=0)
print(len(cases), "meetings", sum(c["bypass"] for c in cases), "bypass", sum(len(re.findall(r"^## ", p, re.M)) > 6 for c in cases for p in c["parts"]), "parts merged by merge6")
