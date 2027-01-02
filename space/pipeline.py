"""Summary, title and Ask with the prompts, template, limits and decoding of the published model."""
import json
import os
import re
import time
from pathlib import Path

import numpy as np
import torch
from transformers import PreTrainedTokenizerFast

import apptext
import engine
import postproc
import retrieval
import transcript as tr
from sampler import STOP, Sampler, Tables

REPO = "Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT"
REVISION = os.environ.get("MODEL_REVISION", "611af12dabad862bcecaca09098bee62b196bd8c")
FILES = ["optC_phaseB_opd80_main.tflite", "optC_phaseB_opd80_main.tflite.ids", "embedder_quantized.tflite",
         "per_layer_embedder_quantized.tflite", "tokenizer.json", "divider_ids.csv", "prompts/summary_prompt.txt",
         "primeminutes_model_card.json", "auxiliary.tflite"]
CTX, MAX_SUMMARY, SLACK = 32768, 3000, 256
PENDING_MAX = 2048  # a speaker turn longer than this is committed before it ends (OnePassLane)
MAX_HIGHLIGHTS = 8
ASK_CTX, ASK_ANSWER = 4096, 320
_ASK_HAN = re.compile("[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\u3040-\u30ff\u31f0-\u31ff\uff66-\uff9d]")


class Engine:
    device = "cpu"

    def __init__(self, model_dir, threads=0):
        path = lambda name: os.path.join(model_dir, name)
        self.mfa = engine.Mfa(model_dir, FILES[0], FILES[2], FILES[3], threads)
        ids = np.fromfile(path(FILES[1]), dtype=np.int32)[1:]  # full-vocabulary id of each row the sampler uses
        self.idx = torch.from_numpy(ids.astype(np.int64))
        self.tok = PreTrainedTokenizerFast(tokenizer_file=path("tokenizer.json"))
        with open(path("divider_ids.csv")) as f:
            dividers = [int(x) for x in re.findall(r"\d+", f.read())]
        self.tables = Tables(self.tok, ids, dividers)
        read = lambda name: open(path(name), encoding="utf-8").read()
        self.summary_prompt = read("prompts/summary_prompt.txt")
        self.app_title = json.loads((Path(__file__).parent / "app_title.json").read_text(encoding="utf-8"))
        self.card = json.loads(read("primeminutes_model_card.json"))
        self.embed = retrieval.Embedder(self.mfa.threads)

    # -- primitives --------------------------------------------------------------------------------------------------
    def encode(self, text):
        return self.tok(text, add_special_tokens=False)["input_ids"]

    def user_prompt(self, user, system=None):
        head = f"<|turn>system\n{system}<turn|>\n" if system else ""
        return self.encode(f"<bos>{head}<|turn>user\n{user}<turn|>\n<|turn>model\n")

    def decode(self, ids):
        return self.tok.decode(ids, skip_special_tokens=True)

    def stream(self, prompt_ids, max_new, ctx=CTX, allowed=None, stats=None, **controls):
        """Yield (reply text so far, stopped) after every token; `allowed(sampler)` is an optional grammar mask."""
        if len(prompt_ids) < 2 or len(prompt_ids) >= ctx:
            return
        if stats is not None and time.time() > stats.get("deadline", float("inf")):
            stats["timed_out"] = True
            return
        sampler = Sampler(self.tables, prompt_ids, max_new, ctx, **controls)
        handle = self.mfa.open(ctx)
        started = time.time()
        self.mfa.prefill(handle, prompt_ids)  # all but the last token, which the first step feeds
        if stats is not None:
            stats["prompt_tokens"] = len(prompt_ids)
            stats["prefill_s"] = stats.get("prefill_s", 0) + time.time() - started
        token, out = prompt_ids[-1], []
        while len(out) < max_new and len(prompt_ids) + len(out) < ctx:
            if stats is not None and time.time() > stats.get("deadline", float("inf")):
                stats["timed_out"] = True
                break
            logits = self.mfa.step(handle, token, len(prompt_ids) + len(out) - 1)
            logits = torch.frombuffer(logits, dtype=torch.float32)[self.idx]
            row = sampler.pick(logits, allowed(sampler) if allowed else None)
            token = self.tables.ids[row]
            if token in STOP:
                yield self.decode(out), True
                return
            sampler.push(row)
            out.append(token)
            yield self.decode(out), False
        yield self.decode(out), False

    # -- summary -----------------------------------------------------------------------------------------------------
    def plan_parts(self, lines):
        """The app's OnePassLane: whole speaker turns fill a part; a part is [(line, its token ids)]."""
        before, after = self.summary_prompt.split("{transcript}")
        head = self.encode("<bos><|turn>user\n") + self.encode(before)
        tail = self.encode(after) + self.encode("<turn|>\n<|turn>model\n")
        limit = CTX - MAX_SUMMARY - SLACK - len(tail)
        parts, cur, pending = [], [], []
        used = len(head)

        def close():
            nonlocal cur, used
            parts.append(cur)
            cur, used = [], len(head)

        def flush():
            nonlocal used, pending
            turn, pending = pending, []
            n = sum(len(t) for _, t in turn)
            if used + n > limit and cur:
                close()
            if used + n <= limit:
                cur.extend(turn)
                used += n
                return
            for line, toks in turn:  # one turn longer than a whole part: line by line
                if used + len(toks) > limit and cur:
                    close()
                toks = toks[:max(0, limit - used)]
                cur.append((line, toks))
                used += len(toks)

        for line in lines:
            if pending and pending[-1][0].speaker != line.speaker:
                flush()
            pending.append((line, self.encode(line.render() + "\n")))
            if sum(len(t) for _, t in pending) > PENDING_MAX:
                flush()
        if pending:
            flush()
        if cur:
            close()
        return [([x for x, _ in p], head + [i for _, t in p for i in t], tail) for p in parts]

    def highlight(self, lines, marks):
        """OnePass.highlightNote: the priority note for the lines being spoken at the marked seconds."""
        first, last = min(x.sec for x in lines), max(x.sec for x in lines)
        times = [max(x.sec for x in lines if x.sec <= at) for at in marks if first <= at <= last + 15]
        times = list(dict.fromkeys(times))[:MAX_HIGHLIGHTS]
        if not times:
            return []
        stamps = "、".join(f"[{tr.format_ts(t)}]" for t in times)
        return self.encode(f"（使用者在會議中標記了重點，摘要務必涵蓋這些時間的內容：{stamps}）\n")

    # -- summary -----------------------------------------------------------------------------------------------------
    def prepare(self, raw, marks=()):
        """(lines, warnings, parts as [(lines, prompt ids)])."""
        lines, warnings = tr.parse(raw)
        parts = []
        for part_lines, ids, tail in self.plan_parts(lines):
            note = self.highlight(part_lines, marks) if marks else []
            if len(ids) + len(note) + len(tail) + MAX_SUMMARY > CTX:
                note = []
            parts.append((part_lines, ids + note + tail))
        return lines, warnings, parts

    def summarize(self, parts, stats):
        """Yield (part number, minutes so far + raw reply) while it grows; the last item is (minutes, info)."""
        done, infos = [], []
        handle = self.mfa.open(CTX)
        try:
            for number, (lines, prompt) in enumerate(parts, 1):
                if time.time() > stats.get("deadline", float("inf")):
                    stats["timed_out"] = True
                    break
                self.mfa.reset(handle)
                for item in self.summarize_part(lines, prompt, stats):
                    if isinstance(item, str):
                        yield number, "\n\n".join(done + [item])
                    else:
                        raw, info = item
                prose = postproc.part_prose(raw)[1]
                if prose.strip():
                    done.append(prose)
                infos.append(info)
        finally:
            self.mfa.reset(handle)
        yield postproc.merge_meeting(done) if done else "", infos

    def summarize_part(self, lines, prompt, stats):
        """One part under SamplerProfile v2.1. Yields the raw reply while it grows, then (raw, info)."""
        source = tr.render(lines)
        t_start, t_end = min(x.sec for x in lines), max(x.sec for x in lines)
        minimum = postproc.min_prose(source)
        span = {"t_start": t_start, "t_end": t_end}

        def run(prompt_ids, prefix, max_new, online, **controls):
            """Stream one generation after `prefix`; returns (new text, stopped, reason of an online cut)."""
            if len(prompt_ids) >= CTX - 1:
                return "", False, None
            new, stopped, seen, sent_seen = "", False, 0, 0
            for new, stopped in self.stream(prompt_ids, max_new, stats=stats, **controls):
                yield prefix + new
                full = prefix + new
                if online:
                    nl = full.rfind("\n")
                    if nl > seen:
                        seen = nl
                        head = full[:nl + 1]
                        only_plan = "\n" not in head.strip() and head.strip().startswith(("# 計畫", "#計畫"))
                        if not only_plan and postproc.cut_v21(head)[1]:
                            return new, True, "online"
                    last_end = -1
                    for pos in range(len(full) - 1, sent_seen - 1, -1):
                        if full[pos] in "。！？\n":
                            last_end = pos
                            break
                    if last_end >= sent_seen:
                        sent_seen = last_end + 1
                        if postproc.has_rollback(full[:sent_seen], t_start, t_end):
                            return new, True, "online"
            return new, stopped, None

        new, stopped, online = yield from run(prompt, "", MAX_SUMMARY, True, min_prose=minimum, **span)
        c1_text, c1_why = postproc.cut_v21(new)
        finished = stopped or online is not None
        cut = c1_why
        raw = c1_text if (c1_why is not None or c1_text.strip() != new.strip()) else new
        rolled = False
        rb_text, rb_why = postproc.cut_ts_rollback(raw, t_start, t_end)
        if rb_why is not None:
            raw, finished, rolled, cut = rb_text, True, True, rb_why
        meta_hit = False
        rounds = 0
        if finished and not rolled and raw.strip():
            sections_cap = max(2, min(6, len(lines) // 15))

            def ban_section(text):
                body = postproc.split_plan(text)[1]
                stamps = [postproc.to_sec(a) for a in postproc.ANCHOR.findall(body)]
                sections = len(re.findall(r"(?m)^## ", body))
                return bool(re.search(r"(?m)^\s*#+\s*(?:待辦|決定)", body)) or sections >= sections_cap or (
                    t_end > 0 and max(stamps, default=0) >= 0.82 * t_end)

            def cut_or_raw(text):
                c_text, c_why = postproc.cut_v21(text)
                if c_why is not None:
                    t, why = c_text.rstrip(), c_why
                else:
                    t, why = (c_text if c_text.strip() != text.strip() else text), None
                r_text, r_why = postproc.cut_ts_rollback(t, t_start, t_end)
                if r_why is not None:
                    return r_text.rstrip(), (why or r_why)
                return t, why

            for i in range(2):
                if stats.get("timed_out") or postproc.body_chars(raw) >= minimum:
                    break
                missing = minimum - postproc.body_chars(raw)
                prompt_ids = prompt + self.encode(raw)
                if len(prompt_ids) >= CTX - 1:
                    break
                ban = ban_section(raw)
                new, stopped, _ = yield from run(prompt_ids, raw, max(96, int(1.6 * missing) + 96), False,
                                                 min_prose=missing, banned=(1408, 11722) if ban else (), **span)
                rounds += 1
                kept, hit = postproc.meta_guard(new)
                if hit:
                    raw, meta_hit, finished = postproc.drop_trailing_dividers(raw + kept), True, True
                    break
                checked, why = cut_or_raw(raw + new)
                if why:
                    raw, finished, cut = checked, True, why
                    break
                raw = checked
                finished = stopped
            if not finished and not meta_hit and rounds and not stats.get("timed_out"):
                prompt_ids = prompt + self.encode(raw)
                if len(prompt_ids) < CTX - 1:
                    ban = ban_section(raw)
                    new, stopped, _ = yield from run(prompt_ids, raw, 300, True,
                                                     banned=(1408, 11722) if ban else (), **span)
                    checked, why = cut_or_raw(raw + new)
                    raw = checked if why else raw + new
                    finished, cut = stopped or bool(why), why or cut
        yield raw, {"cut": cut, "rounds": rounds, "meta_cut": meta_hit, "complete": finished, "min_chars": minimum,
                    "timed_out": stats.get("timed_out", False)}

    # -- title -------------------------------------------------------------------------------------------------------
    def title(self, raw_minutes_text, stats=None):
        """The app's title call (BriefWriter.kt): greedy, its card's prompt, banned characters and length control."""
        outline = postproc.title_outline(raw_minutes_text)
        if not outline:
            return ""
        card, ctl = self.app_title, self.app_title["length_ctl"]
        texts = self.tables.text
        bad = torch.tensor([not t or any(c in t for c in card["exclude_chars"]) or apptext.title_has_foreign(t)
                            for t in texts])
        bad[self.tables.stop] = False
        stops = torch.tensor(self.tables.stop)
        joins = torch.tensor([t.lstrip(" ").startswith(tuple(ctl["connectors"])) for t in texts])
        prompt = self.user_prompt(card["prompt"].replace("{outline}", outline))
        if len(prompt) < 2 or len(prompt) >= CTX:
            return ""
        handle = self.mfa.open(CTX)
        self.mfa.reset(handle)
        try:
            self.mfa.prefill(handle, prompt)
            token, out, text, units = prompt[-1], [], "", 0
            phase2, eos_boost = False, 0.0
            while len(out) < card["max_tokens"]:
                if stats is not None and time.time() > stats.get("deadline", float("inf")):
                    stats["timed_out"] = True
                    break
                if units >= 2 * ctl["hard_stop"]:
                    break
                logits = self.mfa.step(handle, token, len(prompt) + len(out) - 1)
                x = torch.frombuffer(logits, dtype=torch.float32)[self.idx].clone()
                x = 30.0 * torch.tanh(x / 30.0)
                x[bad] = float("-inf")
                if phase2:
                    x[joins] -= ctl["connector_penalty"]
                if eos_boost > 0:
                    x[stops] += eos_boost
                row = int(x.argmax())
                token = self.tables.ids[row]
                if token in STOP:
                    break
                out.append(token)
                text = self.decode(out)
                units = apptext.title_units(text)
                if not phase2:
                    if units >= 2 * ctl["eos_from"]:
                        phase2 = True
                elif units >= 2 * ctl["hard_stop"]:
                    break
                else:
                    eos_boost = ctl["boost"][min(len(ctl["boost"]) - 1, (units - 2 * ctl["eos_from"]) // 2)]
        finally:
            self.mfa.reset(handle)
        cleaned = apptext.clean_title(text, card)
        return apptext.title(cleaned, raw_minutes_text) if cleaned else ""

    # -- Ask ---------------------------------------------------------------------------------------------------------
    def ask(self, lines, question, stats):
        """Yield (answer so far, [(tag number, start second)]): the app's first question about one meeting."""
        question = " ".join(question.split())[:500]
        ask = self.card["ask"]
        # AskEngine.answerLanguage: the answer follows the question's language, and so does the system prompt
        latin = len(re.findall("[A-Za-z]{2,}", question))
        han = len(_ASK_HAN.findall(question))
        lang = "en" if han + latin >= 4 and latin > han else "zh-Hant"
        picked = retrieval.retrieve(self.embed, lines, question, lambda t: len(self.encode(t)), ask["speaker_line"],
                                    lang=lang)
        if not picked:
            raise tr.InputError("找不到相關段落。", "No related passage was found.")
        blocks = "".join(f"[[{k}]] 會議 · {tr.format_ts(sec)}\n"
                         f"{(body if lang != 'en' else retrieval.to_digits(body)).strip()}\n\n"
                         for k, (sec, body) in enumerate(picked, 1))
        prompt = self.user_prompt(f"{blocks}\n\n{question}", ask["system"][lang])
        sources = [(k, sec) for k, (sec, _) in enumerate(picked, 1)]
        handle = self.mfa.open(ASK_CTX)
        self.mfa.reset(handle)
        try:
            for out, _ in self.stream(prompt, ASK_ANSWER, ctx=ASK_CTX, stats=stats, breakers_extra="["):
                yield out, sources
        finally:
            self.mfa.reset(handle)
