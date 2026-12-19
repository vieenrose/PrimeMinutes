#!/usr/bin/env python3
"""Test vectors for the Kotlin port of restart_guard v2.1 (RestartGuard.guardV21).

Runs the reference `restart_guard_v2_1.py` (SamplerProfile v2.1, item 164; it imports `restart_guard.py` from its own
directory; neither is in this repository, pass the path of the first) on hand-written cases and on seeded random
replies, through `_cut2` exactly as onepass_v2_1.py wires it (plan line split off, guard(body, plan, valid_ts, t_end),
plan line put back), and writes what it kept and why. Also writes `restart_guard.state` vectors.

  python3 -I tools/restart-guard/gen_vectors_v21.py /path/to/restart_guard_v2_1.py app/src/test/resources/restart_guard/v21_vectors.json
"""
import importlib.util, json, os, random, re, sys

ref, out = sys.argv[1], sys.argv[2]
sys.path.insert(0, os.path.dirname(os.path.abspath(ref)))
spec = importlib.util.spec_from_file_location("restart_guard_v2_1", ref)
rg = importlib.util.module_from_spec(spec); spec.loader.exec_module(rg)
assert not rg.TSWRAP and rg.RECAP_ON and not rg.SENT_CHECKS, "published profile: ts_wrap off, recap on, opt-in sentence checks off"


def split_plan(prose):   # onepass_v2_1.py split_plan, verbatim
    m = re.match(r"\s*(# ?計畫[：:][^\n]*)\n+", prose)
    return (m.group(1), prose[m.end():].strip()) if m else (None, prose)


def cut2(text):          # onepass_v2_1.py _cut2 with --rd-plan (valid_ts / t_end only feed the opt-in ts_wrap)
    pl, bd = split_plan(text.strip())
    kept, c, why = rg.guard(bd, pl or "", None, 0)
    return ((pl + "\n\n") if pl else "") + kept, c, why


P2 = "# 計畫：預算（0:10–1:00）；人事（2:00–3:00）\n\n"
S1 = "## 預算\n\n預算定為三萬元，下週再議細節 [0:10]。財務部提出分期付款的方案 [0:40]。\n\n"
S2 = "## 人事\n\n小王下個月加入研發團隊 [2:00]。主管同意增加一名實習生 [2:30]。\n"
UN = ["建議領導的詩朗誦內容可結合各地區方言，反映公司天南海西北的多元化 [7:22]。", "建議領導的活動時間應在七點至十點，可彈性調整安排 [26:29]。", "建議領導的節目應選優質節目，並盡量挑選優質節目 [29:05]。"]
HEAD = "## 甲\n\n甲開頭的一些正常內容寫在這裡 [0:30]。" + "".join(UN)
LOOP1 = "## 甲\n\n甲開頭的一些正常內容寫在這裡 [0:30]。" + "".join(f"委員不確定是否{x}某個要點 [3:03:53]。" for x in "具熟認了清明確掌握")
PLAN2 = "# 計畫：甲（0:00–10:00）；乙（10:00–20:00）\n\n"
HAND = [
    ("divider_dropped_before_conclusion", P2 + S1 + "---\n\n" + S2),
    ("divider_after_plan_kept_out", P2 + S1 + S2 + "\n---\n\n## 預算二\n\n另一段不同的內容在這裡 [5:00]。"),
    ("post_conclusion_divider", P2 + S1 + S2 + "\n## 待辦\n\n- 事項一 [19:00]。\n\n---\n\n## 重新開始\n"),
    ("post_conclusion_bold_ts", P2 + S1 + S2 + "\n## 決定\n\n- 通過 [1:00]。\n\n**會議摘要**（0:00）\n"),
    ("replan", P2 + S1 + "# 計畫：重寫\n"),
    ("replan_bold", P2 + S1 + "**計畫：重來\n"),
    ("title_overlap_4gram", "## 部長質詢交通部長問題\n\n甲 [1:00]。\n\n## 部長質詢交通部長問題二\n\n乙 [2:00]。\n"),
    ("title_overlap_short_equal", "## 結論\n\n甲 [1:00]。\n\n## 乙乙乙\n\n乙 [2:00]。\n\n## 結論\n\n丙 [3:00]。\n"),
    ("title_short_different", "## 結論\n\n甲 [1:00]。\n\n## 結果\n\n乙 [2:00]。\n"),
    ("title_dup_todo", "## 甲\n\n內容很長很長 [1:00]。\n\n## 待辦\n\n- 事項 [5:00]。\n\n## 乙\n\n乙乙乙乙乙乙乙 [6:00]。\n\n## 待辦\n\n- 另一 [7:00]。\n"),
    ("sent_varied_no_cut", "## 甲\n\n" + "".join(f"委員先說明第{i}項內容有所不同 [1:{i:02d}]。" for i in range(1, 24)) + "\n\n## 乙\n\n乙 [2:00]。\n"),
    ("sent_same_anchor_5th", LOOP1),
    ("sent_replay_three_not_gated", PLAN2 + HEAD + "".join(UN)),
    ("sent_replay_three_offset_gated", (PLAN2 + HEAD + "".join(UN)).replace("## 甲\n\n", "## 甲\n\n" + "填充" * 280)),
    ("sent_two_replayed_then_new", PLAN2 + HEAD + "".join(UN[:2]) + "另有一句全新的內容在這裡說明 [30:00]。"),
    ("sent_replay_sections_ge_plan", PLAN2 + "## 甲\n\n" + "".join(UN) + "\n\n## 乙\n\n" + "".join(UN) + "\n"),
    ("sent_replay_dangling_title", PLAN2 + "## 甲\n\n" + "".join(UN) + "\n\n## 乙\n\n" + "".join(UN)),
    ("recap_after_plan", PLAN2 + "## 甲\n\n" + "".join(UN) + "\n\n## 乙\n\n乙的內容完全不同 [40:00]。\n\n## 丙\n\n" + UN[0] + UN[1] + "\n"),
    ("recap_two_sentences", "# 計畫：甲\n\n## 甲\n\n" + "".join(UN) + "\n\n## 乙\n\n" + UN[0] + UN[1] + "\n"),
    ("empty", ""), ("plan_only", "# 計畫：甲（0:00–1:00）\n"), ("no_plan_text", "## 甲\n\n內容 [1:00]。\n"),
    ("supplementary", PLAN2 + "## 甲\n\n" + "".join(chr(0x20000 + k) for k in range(24)) + "。" + "".join(chr(0x20000 + k) for k in range(24)) + "。" + "".join(chr(0x20000 + k) for k in range(24)) + "。"),
    ("fullwidth_anchor_sentence", PLAN2 + HEAD.replace("[7:22]", "[７:２２]") + "".join(UN)),
]

WORDS = ["委員", "部長", "預算", "報告", "決定", "計畫", "公司", "數據", "系統", "會議", "提出", "建議", "同意", "討論", "專案", "時程", "成本", "風險", "進度", "目標"]
ANCH = ["[0:10]", "[0:40]", "[2:00]", "[3:03:53]", "[12:30]", "[29:05]", "[７:２２]", "[7:22]"]


def sentence(r, pool):
    if pool and r.random() < 0.35: return r.choice(pool)                        # a replayed sentence
    s = "".join(r.choice(WORDS) + r.choice(["", "的", "與", "，"]) for _ in range(r.randint(4, 9)))
    s += (" " + r.choice(ANCH) if r.random() < 0.8 else "") + r.choice(["。", "。", "！", "？", ""])
    return s


def paragraph(r, pool):
    k = r.randint(1, 14); ss = [sentence(r, pool) for _ in range(k)]
    pool.extend(ss[:3]); return "".join(ss)


def rand_case(r):
    plan = r.choice(["", "# 計畫：甲；乙\n\n", "# 計畫：甲；乙；丙\n\n", "# 計畫：甲（0:00–10:00）\n\n", "  # 計畫: 甲；乙；丙；丁\n"])
    pool, lines = [], []
    for _ in range(r.randint(0, 14)):
        c = r.random()
        if c < 0.22: lines.append("## " + r.choice(["預算", "人事", "研發進度", "預算，人事", "行銷", "結論", "待辦", "決定", "預算 人事", "部長質詢交通部長問題"]))
        elif c < 0.27: lines.append(r.choice(["---", "***", "___", "  ---  ", "------"]))
        elif c < 0.30: lines.append(r.choice(["**會議摘要**（0:00）", "**重點** (1:00)", "# 計畫：重來", "**計畫：又一次"]))
        elif c < 0.33: lines.append("")
        elif c < 0.37: lines.append(r.choice(["- 事項一 [0:05]", "- 無"]))
        else:
            p = paragraph(r, pool)
            if r.random() < 0.15: p = "填充" * r.randint(100, 300) + p
            lines.append(p)
    return plan + "\n".join(lines) + r.choice(["", "\n", "\n\n"])


cases = [{"name": n, "text": t} for n, t in HAND]
r = random.Random(20261219)
for i in range(600): cases.append({"name": f"fuzz{i}", "text": rand_case(r)})
res = []
for c in cases:
    kept, line, why = cut2(c["text"])   # without a cut the text is still rewritten (stray dividers dropped, plan re-joined)
    res.append(dict(c, kept=kept, line=line, reason=why))
states = [{"text": c["text"], "max_ts": (s := rg.state(split_plan(c["text"].strip())[1]))["max_ts"], "todo": s["todo_seen"], "sections": s["sections"]} for c in cases[:150]]
json.dump({"reference": "restart_guard_v2_1.py", "cases": res, "states": states}, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=0)
from collections import Counter
print(len(res), "cases", dict(Counter(c["reason"] for c in res)))
