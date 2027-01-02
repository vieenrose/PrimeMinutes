"""What the app does to the model's text before showing it (Prime Minutes Android: ZhTidy.kt, MinutesTidy.kt,
SpeakerRefs.kt, ModelCard.TitleCard, TitleLength.kt)."""
import re

import zhcc

REDUP = set("""常常 天天 人人 謝謝 谢谢 漸漸 渐渐 慢慢 看看 試試 试试 剛剛 刚刚 往往 紛紛 纷纷 偏偏 僅僅 仅仅 個個 个个 一一 處處 处处 時時 时时 年年 月月 日日 家家 事事 步步 層層 层层 輕輕 轻轻 好好 多多 早早 稍稍 默默 明明 大大 小小 滿滿 满满 統統 统统 恰恰 屢屢 屡屡 頻頻 频频 種種 种种 樣樣 样样 件件 條條 条条 項項 项项 次次 點點 点点 分分 秒秒 久久 遲遲 迟迟 代代 源源 井井 津津 堂堂 彬彬 匆匆 爸爸 媽媽 妈妈 哥哥 姐姐 弟弟 妹妹 寶寶 宝宝 星星 哈哈 嘻嘻 平平 生生 世世 節節 节节 聲聲 声声 高高 長長 长长 深深 遠遠 远远 緩緩 缓缓 悄悄 靜靜 静静 淡淡 足足 整整 白白 區區 区区 每每 頭頭 头头 面面 洋洋 熊熊 亭亭 楚楚 落落 濟濟 济济 赫赫 鼎鼎 蒸蒸 欣欣 勃勃 綿綿 绵绵 隆隆 重重 層層 茫茫 冉冉 翩翩 姍姍 姗姗 喃喃 嘖嘖 啧啧""".split())
TAIL_BLOCK = set("""最優 擇優 卓優 指針 方針 秒針 時針 分針 打針 磁針 參與 給與 涉及 普及 提及 顧及 波及 目的 標的 有的 別的 總之 反之 之之 的的""".split())
LEXICON = dict([["集大成", "集大成"], ["積體電路", "積體電路"], ["好消息", "好消息"], ["壞消息", "壞消息"], ["最新消息", "最新消息"], ["消息人士", "消息人士"], ["質量守恆", "質量守恆"], ["優化", "優化"], ["遠程程式設計", "遠端程式設計"], ["遠程控制", "遠端控制"], ["遠程辦公", "遠端辦公"], ["遠程連線", "遠端連線"], ["遠程", "遠端"], ["用戶友好", "使用者友善"], ["用戶體驗", "使用者體驗"], ["用戶介面", "使用者介面"], ["用戶界面", "使用者介面"], ["用戶", "使用者"], ["發送消息", "傳送訊息"], ["發送訊息", "傳送訊息"], ["傳遞消息", "傳遞訊息"], ["收到消息", "收到訊息"], ["即時消息", "即時訊息"], ["推播消息", "推播訊息"], ["語音消息", "語音訊息"], ["消息佇列", "訊息佇列"], ["語音識別", "語音辨識"], ["人臉識別", "人臉辨識"], ["圖像識別", "影像辨識"], ["響應速度", "回應速度"], ["響應時間", "回應時間"], ["響應", "回應"], ["集成", "整合"], ["示例", "範例"], ["圖像控制", "畫面控制"], ["丟失", "遺失"], ["默認", "預設"], ["交互", "互動"], ["反饋", "回饋"], ["質量", "品質"]])
LONGEST = max(map(len, LEXICON))
HAN = "\u3400-\u9fff\uf900-\ufaff\U00020000-\U0002ffff"
_FOREIGN = re.compile("[\uac00-\ud7a3\u1100-\u11ff\u3130-\u318f\u3041-\u3096\u30a1-\u30fa]")
_GAP = re.compile(f"(?<=[{HAN}])[ \u3000]+(?=[{HAN}])")


def is_han(c):
    return re.match(f"[{HAN}]", c) is not None


def is_chinese(t):
    han = len(re.findall(f"[{HAN}]", t))
    return han > 0 and len(_FOREIGN.findall(t)) * 10 <= han


def tidy_prose(t):
    return _GAP.sub("", _FOREIGN.sub("", t)) if is_chinese(t) else t


def tidy_title(t, minutes):
    if not is_chinese(t):
        return t
    out = []
    for c in tidy_prose(t):
        if out and out[-1] == c and is_han(c) and c + c not in REDUP and c + c not in minutes:
            continue
        out.append(c)
    t, n = "".join(out), len(out)
    while n > 2:
        c = t[n - 1]
        if c in "，、；：,;: \u3000" or (c in "優針按依透與及並暨的之" and is_han(t[n - 2]) and t[n - 2:n] not in TAIL_BLOCK):
            n -= 1
        else:
            break
    return t[:n]


# -- sentences repeated in a later section ------------------------------------------------------------------------
def _anchor_secs(s):
    out = []
    for a in re.findall(r"\[(\d{1,3}(?::\d{2}){1,2})\]", s):
        total = 0
        for p in a.split(":"):
            total = total * 60 + int(p)
        out.append(total)
    return out


def _sentence(s):
    return {s[k:k + 2] for k in range(len(s) - 1) if is_han(s[k]) and is_han(s[k + 1])}, _anchor_secs(s)


def _dup(a, b, same):
    (x, xt), (y, yt) = a, b
    if len(x) < 4 or len(y) < 4:
        return False
    i = len(x & y)
    u = len(x) + len(y) - i
    if i * 100 >= 60 * u:
        return True
    if same:
        return False
    gap = min((abs(p - q) for p in xt for q in yt), default=1 << 30)
    return (gap == 0 and i * 100 >= 28 * u) or (gap <= 12 and i * 100 >= 40 * u)


def _split(line):
    return [p for p in re.findall(r"[^。！？]*[。！？]|[^。！？]+$", line) if p]


def _blank(s):
    return not s.strip(" \t\u3000")


def _is_list(heading):
    return heading[3:].strip().startswith(("決定", "待辦", "决定", "待办"))


def dedup(text):
    sections = [[None, []]]
    for line in text.split("\n"):
        if line.startswith("## "):
            sections.append([line, []])
        else:
            sections[-1][1].append(line)
    seen, shrunk = [], set()
    for n, (heading, lines) in enumerate(sections):
        if heading and _is_list(heading):
            continue
        for k, line in enumerate(lines):
            kept, drop = [], False
            for p in _split(line):
                if _blank(p):
                    kept.append(p)
                    continue
                s = _sentence(p)
                if any(_dup(q, s, m == n) for m, q in seen):
                    drop = True
                    continue
                seen.append((n, s))
                kept.append(p)
            if drop:
                shrunk.add(n)
                lines[k] = "".join(kept).lstrip(" \u3000")
    if not shrunk:
        return text
    out = []
    for n, (heading, lines) in enumerate(sections):
        count = sum(not _blank(p) for line in lines for p in _split(line))
        if heading and n in shrunk and count == 0:
            continue
        prev = out[-1] if out else None
        if heading and n in shrunk and count == 1 and prev and prev[0] and not _is_list(prev[0]):
            body = "".join(x for x in lines if not _blank(x))
            full = [i for i, x in enumerate(prev[1]) if not _blank(x)]
            if full:
                prev[1][full[-1]] += body
            else:
                prev[1].append(body)
            continue
        out.append([heading, lines])
    result = []
    for line in "\n".join(x for h, ls in out for x in ([h] if h else []) + ls).split("\n"):
        if not (_blank(line) and result and _blank(result[-1])):
            result.append(line)
    return "\n".join(result).rstrip("\n ")


# -- Taiwan wording -----------------------------------------------------------------------------------------------
def tw_lexicon(text):
    if not is_chinese(text):
        return text
    out, i = [], 0
    while i < len(text):
        for size in range(min(LONGEST, len(text) - i), 0, -1):
            if text[i:i + size] in LEXICON:
                out.append(LEXICON[text[i:i + size]])
                i += size
                break
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def quotes(text):
    return re.sub(f"“([^“”\n]*[{HAN}][^“”\n]*)”", r"「\1」", text)


def minutes(text):
    return quotes(tw_lexicon(zhcc.generated_traditional(dedup(tidy_prose(text)))))


def title(text, source_minutes):
    return quotes(tw_lexicon(zhcc.generated_traditional(tidy_title(text, source_minutes))))


# -- TitleLength.kt + ModelCard.TitleCard.{clean,fit} --------------------------------------------------------------
_TITLE_FOREIGN = re.compile(
    "[\uac00-\ud7af\u1100-\u11ff\u3130-\u318f\ua960-\ua97f\ud7b0-\ud7ff\uffa0-\uffdc"
    "\u3040-\u309f\u30a0-\u30fa\u30fc-\u30ff\u31f0-\u31ff\uff66-\uff9f"
    "\u0400-\u052f\u0600-\u06ff\u0900-\u097f\u0e00-\u0e7f]"
)
_TITLE_HEADING = re.compile(r"^#+\s*")
_TITLE_TS = re.compile(r"[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]")
_TITLE_QUOTE_PAIRS = (('"', '"'), ("'", "'"), ("「", "」"), ("『", "』"), ("《", "》"), ("“", "”"), ("‘", "’"))
_TITLE_SEP = set("，。！？、；：,.!?;:…—–|｜/／·")
_TITLE_OPEN = set("（(《〈【「『［[“‘")
_TITLE_CLOSE = set("）)》〉】」』］]”’")
_TITLE_CONN = set("與及並和暨或")
_TITLE_STOP = frozenset(("and", "or", "of", "the", "for", "with", "to", "a", "an", "in", "on", "at", "by", "from", "vs"))
_TITLE_CONN_BLOCK = frozenset(
    "參與 給與 贈與 授與 賦與 参与 给与 赠与 授与 赋与 "
    "涉及 普及 波及 危及 顧及 顾及 提及 觸及 触及 論及 论及 遍及 溯及 不及 以及 "
    "溫和 温和 緩和 缓和 調和 调和 平和 總和 总和 柔和 謙和 谦和 祥和 附和 "
    "隨和 随和 講和 讲和 求和 議和 议和 共和 中和 飽和 饱和 違和 违和 "
    "合並 吞並 兼並 歸並 一並 抑或".split()
)
_TITLE_PART = set("的之是對於对于")
_TITLE_PART2 = frozenset("關於 對於 由於 至於 基於 針對 有關 及其 关于 对于 由于 至于 基于 针对 有关".split())
_TITLE_PART_BLOCK = frozenset(
    "目的 標的 标的 有的 別的 别的 總之 总之 反之 但是 就是 還是 还是 可是 或是 總是 总是 "
    "凡是 於是 于是 正是 真是 也是 都是 只是 不是 面對 面对 絕對 绝对 相對 相对 應對 应对 "
    "核對 核对 比對 比对 配對 配对 反對 反对 等於 等于 終於 终于 屬於 属于 在於 在于 "
    "位於 位于 處於 处于 善於 善于 易於 易于 過於 过于 便於 便于 樂於 乐于 勇於 勇于".split()
)


def title_units(t):
    return sum(2 if ord(c) >= 0x2E80 and not (0xFF61 <= ord(c) <= 0xFFDC) else (0 if c == "\n" else 1) for c in t)


def title_has_foreign(t):
    return _TITLE_FOREIGN.search(t) is not None


def _title_is_ws(c):
    o = ord(c)
    return o == 0x20 or 0x09 <= o <= 0x0D or o == 0xA0 or o == 0x3000


def _title_is_latin(c):
    return ("A" <= c <= "Z") or ("a" <= c <= "z")


def _title_is_han(c):
    o = ord(c)
    return 0x3400 <= o <= 0x9FFF or 0xF900 <= o <= 0xFAFF or 0x20000 <= o <= 0x2FFFF


def _has_wrapping_quotes(t, open_ch, close_ch):
    if len(t) < 2 or t[0] != open_ch or t[-1] != close_ch:
        return False
    if open_ch == close_ch:
        return open_ch not in t[1:-1]
    depth = 0
    for i, c in enumerate(t):
        if c == open_ch:
            depth += 1
        elif c == close_ch:
            depth -= 1
        if i < len(t) - 1 and depth <= 0:
            return False
    return depth == 0


def fit_title(t, max_chars, min_chars):
    if len(t) <= max_chars or max_chars <= 0:
        return t
    keep = max(min_chars, max_chars // 3)

    def strong(i):
        a, b = t[i - 1], t[i]
        return (b in _TITLE_SEP or b in _TITLE_OPEN or a in _TITLE_CLOSE or _title_is_ws(b)
                or (_title_is_latin(a) and _title_is_han(b)) or (_title_is_han(a) and _title_is_latin(b)))

    def weak(i):
        b = t[i]
        if b == "以" and i + 1 < len(t) and t[i + 1] == "及":
            return True
        if b not in _TITLE_CONN:
            return False
        return t[i - 1:i + 1] not in _TITLE_CONN_BLOCK

    cut = next((i for i in range(max_chars, keep - 1, -1) if strong(i)), None)
    if cut is None:
        cut = next((i for i in range(max_chars, keep - 1, -1) if weak(i)), None)
    out = t[:max_chars if cut is None else cut]
    if cut is not None:
        n = len(out)
        while n > 0:
            x = out[n - 1]
            pair = out[n - 2:n] if n >= 2 else ""
            if n >= 2 and pair in _TITLE_PART2:
                n -= 2
                continue
            drop_conn = x in _TITLE_CONN and (n < 2 or pair not in _TITLE_CONN_BLOCK)
            drop_part = x in _TITLE_PART and (n < 2 or pair not in _TITLE_PART_BLOCK)
            if x in _TITLE_SEP or x in _TITLE_OPEN or _title_is_ws(x) or drop_conn or drop_part:
                n -= 1
            else:
                break
        open_idx, depth = -1, 0
        for i in range(n - 1, -1, -1):
            if out[i] in _TITLE_CLOSE:
                depth += 1
            elif out[i] in _TITLE_OPEN:
                if depth == 0:
                    open_idx = i
                    break
                depth -= 1
        if open_idx >= 0:
            n = open_idx
            while n > 0 and (out[n - 1] in _TITLE_SEP or _title_is_ws(out[n - 1])):
                n -= 1
        out = out[:n]
        while True:
            e = len(out)
            while e > 0 and _title_is_ws(out[e - 1]):
                e -= 1
            k = e
            while k > 0 and _title_is_latin(out[k - 1]):
                k -= 1
            if k > 0 and k < e and _title_is_ws(out[k - 1]) and out[k:e].lower() in _TITLE_STOP:
                m = k
                while m > 0 and _title_is_ws(out[m - 1]):
                    m -= 1
                out = out[:m]
            else:
                break
        if len(out) < min_chars:
            out = t[:max_chars]
    a, e = 0, len(out)
    while a < e and _title_is_ws(out[a]):
        a += 1
    while e > a and _title_is_ws(out[e - 1]):
        e -= 1
    return out[a:e]


def clean_title(reply, card):
    t = reply.split("<turn|>", 1)[0]
    stop = card.get("stop")
    if stop:
        t = t.lstrip()
        if stop in t:
            t = t.split(stop, 1)[0]
    t = next((line.strip() for line in t.strip().splitlines() if line.strip()), "")
    if not t:
        return ""
    label = card.get("label")
    while True:
        prev = t
        t = _TITLE_HEADING.sub("", t).strip()
        t = _TITLE_TS.sub("", t).strip()
        if label:
            t = re.sub(label, "", t, count=1).strip()
        for open_ch, close_ch in _TITLE_QUOTE_PAIRS:
            if _has_wrapping_quotes(t, open_ch, close_ch):
                t = t[1:-1].strip()
                break
        if t == prev:
            break
    exclude = set(card.get("exclude_chars", "\n#[]「」\""))
    t = "".join(c for c in t if c not in exclude).strip()
    t = fit_title(t, card["max_chars"], card["min_chars"])
    return t if len(t) >= card["min_chars"] else ""


# -- S1, S2 in generated text: the app shows neutral wording until the user names a speaker -------------------------
_ROLE = re.compile(r"(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(強調|表示|提到|認為|指出|補充|說明|建議|詢問|回應|分享|提出)"
                   r"作為([\u3400-\u9fff\uf900-\ufaff]{2,8})([，。；\n])")
_PAIR = re.compile(r"(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(?:與|和|及|、)\s*S(\d{1,2})(?![A-Za-z0-9._+-])")
_REF = re.compile(r"(?<![A-Za-z0-9_./-])S(\d{1,2})(?![A-Za-z0-9._+-])")
_CUES = tuple("明日 明天 下週 下周 這週 这周 將 将 會 会 負責 负责 預計 预计 承諾 承诺 需 須 须".split())


def neutral_speakers(text, known):
    """`known`: speaker numbers (from 1) present in the transcript."""
    def product(s, start, end):
        before = s[:start]
        return (before.lower().endswith(("galaxy ", "aws ", "iphone ")) or before.endswith(("第", "Q")) or
                s[end:].lstrip(" \u3000").startswith(("階段", "版本", "型號", "賽季", "晶片", "季", "代", "級", "區", "棟")))

    chinese = is_chinese(text)
    if chinese:
        s0 = text
        text = _ROLE.sub(lambda m: m[0] if int(m[1]) not in known or product(s0, m.start(), m.start() + 1 + len(m[1]))
                         else m[3] + m[2] + m[4], s0)
        s1 = text

        def pair(m):
            if int(m[1]) not in known or int(m[2]) not in known or product(s1, m.start(), m.end()):
                return m[0]
            glued = m.start() >= 2 and s1[m.start() - 1] == " " and is_han(s1[m.start() - 2])
            return ("\0" if glued else "") + "與會人員"

        text = _PAIR.sub(pair, s1).replace(" \0", "")
    out, last = [], 0
    for m in _REF.finditer(text):
        start, end = m.span()
        if int(m[1]) not in known or product(text, start, end):
            continue
        if not chinese:
            out += [text[last:start], "a participant"]
            last = end
            continue
        after = end + len(text[end:]) - len(text[end:].lstrip(" \u3000"))
        label = "一位與會者" if text[after:].startswith(_CUES) else "與會者"
        before = start >= 2 and text[start - 1] == " " and is_han(text[start - 2])
        glued = after > end and after < len(text) and is_han(text[after])
        out += [text[last:start - 1 if before else start], label]
        last = after if glued else end
    return "".join(out) + text[last:]
