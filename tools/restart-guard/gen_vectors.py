#!/usr/bin/env python3
"""Test vectors for the Kotlin port of restart_guard v1 (app/.../core/reader/RestartGuard.kt).

Runs the reference `restart_guard.py` (Sloth/Opus q12 audit 2026-12-17; not in this repository, pass its path) on
hand-written cases and on seeded random replies, through `_rg_apply` exactly as onepass_v6_guard.py wires it
(plan line split off, guard(body, plan, None, "v1"), plan line put back), and writes what it kept and why.

  python3 -I tools/restart-guard/gen_vectors.py /path/to/restart_guard.py app/src/test/resources/restart_guard/v1_vectors.json
"""
import hashlib, importlib.util, json, random, re, sys

ref, out = sys.argv[1], sys.argv[2]
spec = importlib.util.spec_from_file_location("restart_guard", ref)
rg = importlib.util.module_from_spec(spec); spec.loader.exec_module(rg)


def split_plan(prose):   # onepass_v6_guard.py split_plan, verbatim
    m = re.match(r"\s*(# ?計畫[：:][^\n]*)\n+", prose)
    return (m.group(1), prose[m.end():].strip()) if m else (None, prose)


def rg_apply(text):      # onepass_v6_guard.py _rg_apply with --rd-plan, mode v1
    pl, body = split_plan(text.strip())
    kept, cut, why = rg.guard(body, pl or "", None, "v1")
    if not why:
        return text, None, None
    return ((pl + "\n\n") if pl else "") + kept, cut, why


P2 = "# 計畫：預算（0:10–1:00）；人事（2:00–3:00）\n\n"
S1 = "## 預算\n\n預算定為三萬元，下週再議細節 [0:10]。財務部提出分期付款的方案 [0:40]。\n\n"
S2 = "## 人事\n\n小王下個月加入研發團隊 [2:00]。主管同意增加一名實習生 [2:30]。\n"
HAND = [
    ("divider_after_plan", P2 + S1 + S2 + "\n---\n\n## 預算\n\n重寫一次。"),
    ("stars_divider_after_plan", P2 + S1 + S2 + "\n***\n總結。"),
    ("underscore_divider_after_plan", P2 + S1 + S2 + "\n  ___  \n總結。"),
    ("bold_restart", P2 + S1 + S2 + "\n**會議摘要**\n\n重新開始寫。"),
    ("bold_too_long_no_cut", P2 + S1 + S2 + "\n**" + "很" * 41 + "**\n"),
    ("replan", P2 + S1 + S2 + "\n# 計畫：預算（0:10–1:00）\n"),
    ("replan_bold", P2 + S1 + S2 + "\n**計畫：再來一次\n"),
    ("replan_star_hash", P2 + S1 + S2 + "\n*# 計畫: 又一次\n"),
    ("dup_title_after_plan", P2 + S1 + S2 + "\n## 預算\n\n又寫了一次預算。"),
    ("dup_title_before_plan_done", "# 計畫：甲；乙；丙\n\n## 甲\n\n內容 [0:01]。\n\n## 甲\n\n重複 [0:02]。"),
    ("dup_title_normalized", P2 + "## 預算，人事\n\n內容一 [0:01]。\n\n## 預算 人事\n\n內容二 [0:02]。"),
    ("replay_8gram", P2 + S1 + S2 + "\n預算定為三萬元，下週再議細節 [0:10]。財務部提出分期付款的方案 [0:40]。\n"),
    ("replay_8gram_other_anchors", P2 + S1 + S2 + "\n預算定為三萬元，下週再議細節 [9:59]。財務部提出分期付款的方案 [1:2:03]。"),
    ("divider_before_plan_done_no_cut", P2 + S1 + "---\n\n" + S2),
    ("bold_before_plan_done_no_cut", P2 + S1 + "**重點**\n\n" + S2),
    ("benign_prose_after_plan", P2 + S1 + S2 + "\n另外，會後將寄出會議紀錄給所有與會者 [2:59]。\n"),
    ("benign_extension_multi_section", "# 計畫：甲；乙；丙\n\n## 甲\n\n甲的內容 [0:01]。\n\n## 乙\n\n乙的內容 [0:02]。\n---\n\n## 丙\n\n丙的內容 [0:03]。"),
    ("no_plan_six_sections_then_divider", "".join(f"## 主題{k}\n\n第{k}段內容寫在這裡 [0:0{k}]。\n\n" for k in range(1, 7)) + "---\n再一次。"),
    ("no_plan_five_sections_divider_no_cut", "".join(f"## 主題{k}\n\n第{k}段內容 [0:0{k}]。\n\n" for k in range(1, 6)) + "---\n"),
    ("plan_only", "# 計畫：甲（0:00–1:00）\n"),
    ("empty", ""),
    ("leading_ws_and_crlf", "  \n" + P2.replace("\n", "\r\n") + S1 + S2 + "\r\n---\r\n"),
    ("ideographic_spaces", P2 + S1 + S2 + "\n\u3000---\u3000\n"),
    ("fullwidth_digit_anchor_replay", P2 + S1 + S2 + "\n預算定為三萬元，下週再議細節 [０:１０]。財務部提出分期付款的方案。"),
    ("supplementary_chars", P2 + "## 預算😀\n\n𠀀𠀁𠀂𠀃𠀄𠀅𠀆𠀇𠀈𠀉𠀊𠀋 內容 [0:01]。\n\n## 人事\n\n內容 [0:02]。\n𠀀𠀁𠀂𠀃𠀄𠀅𠀆𠀇𠀈𠀉𠀊𠀋 內容。\n"),
    ("supplementary_replay", P2 + S1 + "## 人事\n\n" + "".join(chr(0x20000 + k) for k in range(20)) + " [0:01]。\n" + "".join(chr(0x20000 + k) for k in range(18)) + "。\n"),
    ("supplementary_nine_grams_no_cut", P2 + S1 + "## 人事\n\n" + "".join(chr(0x20000 + k) for k in range(16)) + "\n" + "".join(chr(0x20000 + k) for k in range(16)) + "\n"),
    ("trailing_divider_unterminated", P2 + S1 + S2 + "\n---"),
    ("plan_no_space", "#計畫:甲；乙\n\n## 甲\n\n甲 [0:01]。\n\n## 乙\n\n乙 [0:02]。\n\n---\n"),
    ("plan_not_first_line", "前言一句。\n# 計畫：甲\n\n## 甲\n\n甲 [0:01]。\n---\n"),
    ("heading_without_space", P2 + S1 + S2 + "\n##預算\n---\n"),
]

LINES = ["## 預算", "## 人事", "## 研發進度", "## 行銷", "## 預算，人事", "", "", "---", "***", "___", "**重點**", "**會議摘要（續）**",
         "# 計畫：甲；乙", "**計畫：重來", "預算定為三萬元，下週再議細節 [0:10]。", "財務部提出分期付款的方案 [0:40]。",
         "小王下個月加入研發團隊 [2:00]。", "主管同意增加一名實習生 [2:30]。", "另外將寄出會議紀錄 [3:00]。", "短句。",
         "預算定為三萬元，下週再議細節 [0:10]。財務部提出分期付款的方案 [0:40]。", "- 列點一 [0:05]", "（備註：字數 1500）",
         "\u3000縮排的句子 [0:07]。", "**", "------", "* * *", "## ", "研發部門說明新產品的測試進度與上市時程 [5:10]。"]
PLANS = ["", "# 計畫：甲\n\n", "# 計畫：甲；乙\n\n", "# 計畫：甲；乙；丙\n\n", "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）\n\n", "  # 計畫: 甲；乙\n"]


def rand_case(r):
    n = r.randint(0, 24)
    return r.choice(PLANS) + "\n".join(r.choice(LINES) for _ in range(n)) + r.choice(["", "\n", "\n\n"])


cases = [{"name": n, "text": t} for n, t in HAND]
r = random.Random(20261217)
cases += [{"name": f"fuzz{i}", "text": rand_case(r)} for i in range(400)]
for c in cases:
    kept, line, why = rg_apply(c["text"])
    c.update(kept=kept, line=line, reason=why)
meta = {"source": "restart_guard.py guard(mode='v1') via onepass_v6_guard.py _rg_apply",
        "restart_guard_py_sha256": hashlib.sha256(open(ref, "rb").read()).hexdigest(),
        "cuts": sum(1 for c in cases if c["reason"]), "cases": len(cases)}
json.dump({"meta": meta, "cases": cases}, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=0)
print(json.dumps(meta), {k: sum(1 for c in cases if c["reason"] == k) for k in {c["reason"] for c in cases}})
for c in cases[:len(HAND)]:
    print(c["name"], c["reason"], c["line"])
