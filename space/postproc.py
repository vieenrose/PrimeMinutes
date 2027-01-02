"""restart_guard v2.1, the timestamp-rollback cut and the v2nocap post-processing.

Port of the Android app (core/reader/RestartGuard.kt, PostProcV2.kt, OptionCDecoder.kt).
"""
import re

ANCHOR = re.compile(r"\[(\d{1,3}(?::\d{2}){1,2})\]")
ANCHOR_WS = re.compile(r"\s*\[[\d:, ]+\]")
PLAN = re.compile(r"^\s*(# ?計畫[：:][^\n]*)\n+")
DIV = re.compile(r"^\s*(?:-{3,}|\*{3,}|_{3,})\s*$")
REPLAN = re.compile(r"^\s*[#*]*\s*計畫[：:]")
BOLD_TS = re.compile(r"^\s*\*\*[^*\n]+\*\*\s*[(（]\d+:\d+")
TODO_HEAD = re.compile(r"^\s*#+\s*(?:待辦|決定)")
SENT = re.compile(r"[^。！？\n]+[。！？]?")
DANGLING = re.compile(r"(?:^|\n)[ \t]*##[^\n]*$")
BULLET = re.compile(r"^\s*(?:[-*•](?![-*•])|\d+[.、)](?!\d))\s*(.*\S)\s*$")
EMPTY_HEADING = re.compile(r"(?m)^#+\s*(?:決定|待辦)\s*\n(?=\s*(?:#|\Z))")
META = re.compile("備註|字數|句數|符合要求|依要求|根據要求|格式與內容|已嚴格遵守|時間錨點均|\\*\\*[（(]|^\\s*[（(]|"
                  "^\\s*\\[[\\d:–\\-, ]+\\][；。]?\\s*$", re.M)


def to_sec(a):
    n = 0
    for x in a.split(":"):
        n = n * 60 + int(x)
    return n


def split_plan(text):
    m = PLAN.match(text)
    return (m.group(1), text[m.end():].strip()) if m else (None, text)


def _norm(s):
    return "".join(c for c in s if not c.isspace() and c not in ",，、")


def _grams(s, n):
    return {s[j:j + n] for j in range(len(s) - n + 1)}


def _grams8(s):
    return _grams(_norm(ANCHOR.sub("", s)), 8)


def _sent_loop(line, seen, plan_done, anchor_g4, extra_section):
    groups, spos, run, run_first, rrun, rrun_first = {}, 0, 0, -1, 0, -1
    for m in SENT.finditer(line):
        sent = m.group(0)
        k = line.find(sent, spos)
        k = spos if k < 0 else k
        spos = k + len(sent)
        if not sent.strip():
            continue
        sg = _grams8(sent)
        if (plan_done or k >= 550) and len(sg) >= 10 and len(sg & seen) / len(sg) >= 0.68:
            if run == 0:
                run_first = k
            run += 1
        else:
            run = 0
        if run >= 3:
            return run_first
        anchors = set(ANCHOR.findall(sent))
        bare = ANCHOR.sub("", sent)
        pre, sg4 = _norm(bare)[:4], _grams(_norm(bare), 4)
        recap = bool(anchors and sg4 and all(a in anchor_g4 for a in anchors)
                     and all(max(len(sg4 & o) / len(sg4) for o in anchor_g4[a]) >= 0.35 for a in anchors))
        if recap and extra_section:
            if rrun == 0:
                rrun_first = k
            rrun += 1
        else:
            rrun = 0
        for a in anchors:
            anchor_g4.setdefault(a, []).append(sg4)
        if rrun >= 2:
            return rrun_first
        if anchors and len(pre) >= 4:
            for a in anchors:
                groups[a, pre] = groups.get((a, pre), 0) + 1
                if groups[a, pre] >= 5:
                    return k
        seen |= sg
    return None


def guard_v21(prose, plan):
    """(kept text, reason or None)."""
    n_plan = plan.count("；") + 1 if plan else 6
    lines = prose.split("\n")
    titles, seen, seen_sent, anchor_g4, dividers = [], set(), set(), {}, set()
    sections, pos, todo = 0, 0, False
    for i, line in enumerate(lines):
        s = line.strip()
        cut = lambda why: (prose[:pos].rstrip(), why)
        if s and REPLAN.match(s):
            return cut("replan")
        if s.startswith("## "):
            t, tn = _grams(_norm(s[3:]), 4), _norm(s[3:])
            for old, oldn in titles:
                if (t and old and len(t & old) / len(t | old) >= 0.65) or (len(tn) >= 2 and tn == oldn):
                    return cut("title_overlap")
            titles.append((t, tn))
            sections += 1
        if TODO_HEAD.match(s):
            todo = True
        if todo and s and (DIV.match(s) or BOLD_TS.match(s)):
            return cut("post_conclusion")
        if DIV.match(s) and not todo:
            dividers.add(i)
            pos += len(line) + 1
            continue
        if s and not s.startswith("## ") and not DIV.match(s):
            k = _sent_loop(line, seen_sent, sections >= n_plan, anchor_g4, sections > n_plan)
            if k is not None:
                return DANGLING.sub("", prose[:pos + k].rstrip()).rstrip(), "sent_replay"
        if sections >= n_plan and s and not s.startswith("## "):
            g = _grams8(s)
            if len(g) >= 10 and len(g & seen) / len(g) >= 0.6:
                return cut("replay_8gram")
        seen |= _grams8(s)
        pos += len(line) + 1
    if dividers:
        return "\n".join(l for j, l in enumerate(lines) if j not in dividers), None
    return prose, None


def _rollback(prose, t_start, t_end):
    span = t_end - t_start
    if span <= 0:
        return None
    sec_max, covered, pos = -1, False, 0
    for line in prose.split("\n"):
        if line.strip().startswith("## "):
            sec_max, covered = -1, False
            pos += len(line) + 1
            continue
        for m in re.finditer(r"[^。！？]*[。！？]?", line):
            for a in map(to_sec, ANCHOR.findall(m.group(0))):
                if covered and a + 120 < sec_max and (a - t_start) * 4 <= span:
                    return pos + m.start()
                sec_max = max(sec_max, a)
                if (sec_max - t_start) * 100 >= span * 88 or sec_max + 30 >= t_end:
                    covered = True
        pos += len(line) + 1
    return None


TRAILING_DIVIDERS = re.compile(r"(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$")


def drop_trailing_dividers(text):
    """OptionC.dropTrailingDividers: remove trailing markdown divider lines after a meta cut."""
    return TRAILING_DIVIDERS.sub("", text.rstrip())


def cut_v21(text):
    """RestartGuard.cutV21: whole reply (plan line first) through guard_v21 only: (kept text, reason or None)."""
    plan, body = split_plan(text.strip())
    kept, why = guard_v21(body, plan or "")
    return (plan + "\n\n" if plan else "") + kept, why


def cut_ts_rollback(text, t_start, t_end):
    """RestartGuard.cutTsRollback: cut before the first timestamp rollback in a covered section."""
    plan, body = split_plan(text.strip())
    k = _rollback(body, t_start, t_end)
    if k is None:
        return text, None
    kept = DANGLING.sub("", body[:k].rstrip()).rstrip()
    return (plan + "\n\n" if plan else "") + kept, "ts_rollback"


def has_rollback(text, t_start, t_end):
    """RestartGuard.RollbackOnline check on a prefix ending at a sentence terminator or newline."""
    return cut_ts_rollback(text, t_start, t_end)[1] is not None


def guard(text, t_start, t_end):
    """A whole reply (plan line first) through both guards: (kept text, reason or None)."""
    plan, body = split_plan(text.strip())
    kept, why = guard_v21(body, plan or "")
    k = _rollback(kept, t_start, t_end)
    if k is not None:
        kept = DANGLING.sub("", kept[:k].rstrip()).rstrip()
        why = why or "ts_rollback"
    return (plan + "\n\n" if plan else "") + kept, why


def meta_guard(new):
    m = META.search(new)
    if not m:
        return new, False
    nl = new.rfind("\n", 0, m.start())
    return (new[:nl + 1].rstrip() if nl >= 0 else ""), True


def body_chars(text):
    return len(ANCHOR_WS.sub("", split_plan(text)[1]))


def min_prose(source):
    cjk = len(re.findall("[\u3400-\u9fff\uf900-\ufaff]", source))
    target = max(1150, min(2000, int(0.080 * cjk + 640)))
    return max(850, min(1480, int(0.74 * target)))


def merge6(prose, max_topics=6):
    k = re.search(r"(?m)^\s*#+\s*(決定|待辦)[^\n]*$", prose)
    head, tail = (prose[:k.start()], prose[k.start():]) if k else (prose, "")
    pre, titles, bodies = [], [], []
    for line in head.split("\n"):
        if line.startswith("## "):
            titles.append(line[3:].strip())
            bodies.append([])
        else:
            (bodies[-1] if bodies else pre).append(line)
    if len(titles) <= max_topics:
        return prose
    size = lambda b: len(re.sub(r"\s", "", "".join(b)))
    while len(titles) > max_topics:
        best = min(range(1, len(titles)), key=lambda j: (size(bodies[j - 1]) + size(bodies[j]), j))
        a = best - 1
        bodies[a] = [x for x in bodies[a] + bodies[best] if x.strip()] + [""]
        titles[a] += "；" + titles[best]
        del titles[best], bodies[best]
    out = "".join(x + "\n" for x in pre) + "\n".join(f"## {t}\n" + "\n".join(b) for t, b in zip(titles, bodies))
    return out.rstrip() + "\n" + ("\n" + tail if tail else "")


def flatten_lists(text):
    lines, out, i = text.split("\n"), [], 0
    while i < len(lines):
        if not BULLET.match(lines[i]):
            out.append(lines[i])
            i += 1
            continue
        items, j = [], i
        while j < len(lines):
            m = BULLET.match(lines[j])
            if m:
                items.append(m.group(1).strip())
            elif not (not lines[j].strip() and j + 1 < len(lines) and BULLET.match(lines[j + 1])):
                break
            j += 1
        kept = [x.rstrip("。；;,， ") for x in items if x not in ("無", "无")]
        if kept:
            out.append("；".join(kept) + "。")
        i = j
    res = re.sub(r"\n{3,}", "\n\n", "\n".join(out)).rstrip() + "\n"
    return EMPTY_HEADING.sub("", res).rstrip() + "\n"


NOTE_START = re.compile(r"^[（(]註[：:]")
PLAN_LINE = re.compile(r"^\s*# ?計畫[：:]")


def _self_note(line, last):
    if not NOTE_START.match(line):
        return False
    depth = 0
    for i, c in enumerate(line):
        if c in "（(":
            depth += 1
        elif c in "）)":
            depth -= 1
            if depth == 0:
                return i == len(line) - 1
    return last


def strip_self_notes(text):
    """Port of OnePass.stripSelfNotes: drop whole-line private notes and repeated plan lines."""
    lines = text.split("\n")
    filled = [i for i, x in enumerate(lines) if x.strip()]
    first, last = (filled[0], filled[-1]) if filled else (-1, -1)
    out, cut, found = [], False, False
    for i, x in enumerate(lines):
        if _self_note(x.strip(), i == last) or (i != first and PLAN_LINE.search(x)):
            cut = found = True
            continue
        if cut and not x.strip() and (not out or not out[-1].strip()):
            continue
        cut = False
        out.append(x)
    return "\n".join(out).rstrip() if found else text


def part_prose(raw):
    """PostProcV2.partProse on a part's reply: (plan line, its minutes after merge6)."""
    plan, body = split_plan(strip_self_notes(raw).strip())
    return plan, merge6(body)


HEAD = re.compile(r"(?m)^\s*(?:#+\s*)?(決定|待辦)[^\n]*$")
BYPASS_MAX = 2400


def _split_lists(prose):
    """PostProcV2.splitLists: the body and the `-` items under each list heading."""
    heads = list(HEAD.finditer(prose))
    if not heads:
        return prose.strip(), {}
    lists = {}
    for j, h in enumerate(heads):
        seg = prose[h.end():heads[j + 1].start() if j + 1 < len(heads) else len(prose)]
        lists.setdefault(h.group(1), []).extend(
            x for x in (y.strip() for y in seg.split("\n")) if x.startswith("-") and x not in ("- 無", "-無"))
    return prose[:heads[0].start()].strip(), lists


def merge_meeting(parts):
    """PostProcV2.mergeMeeting: the parts' minutes as the meeting's."""
    if len(parts) == 1:
        m = HEAD.search(parts[0])
        body = parts[0][:m.start()] if m else parts[0]
        if len(re.sub(r"\s", "", ANCHOR_WS.sub("", body))) <= BYPASS_MAX:
            return flatten_lists(parts[0]).strip()
    bodies, lists = [], {"決定": [], "待辦": []}
    for p in parts:
        body, found = _split_lists(p)
        bodies.append(body)
        for key, acc in lists.items():
            acc += [x for x in found.get(key, []) if x not in acc]
    prose = "\n\n".join(bodies) + "".join(f"\n\n## {k}\n\n" + ("\n".join(v) or "- 無") for k, v in lists.items())
    return flatten_lists(prose).strip()


def title_outline(text):
    out = []
    for m in re.finditer(r"(?m)^##\s*(.+)\n+([^\n]*)", text):
        t = m.group(1).strip()
        if not t.startswith(("決定", "待辦")):
            out.append(f"- {t}：" + re.sub(r"\[[\d:]+\]", "", m.group(2)).split("。")[0].strip())
    return "\n".join(out)
