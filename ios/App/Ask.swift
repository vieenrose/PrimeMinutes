import SwiftUI
import Combine

/// Ask (RAG, experimental — Android AskEngine): a question over the library, answered by the reader model
/// from the passages ranked highest by meaning (the semantic index) and by keywords (BM25), fused by
/// reciprocal rank. Each passage carries a short tag `[[k]]`, numbered across the conversation, that the
/// model cites; the answer is published with the tags expanded to `[[id@sec]]`, which the sheet turns
/// into "title · m:ss" links.
@MainActor final class AskEngine: ObservableObject {
    static let shared = AskEngine()
    nonisolated static let noteBonus: Float = 0.05, rrfK: Float = 60

    /// `reading(n)`: the model loads (when not resident) and reads the n excerpts found — the long wait;
    /// `answering` from the first token of the answer.
    enum Phase: Equatable {
        case idle, busy, retrieving, reading(Int), answering, failed(String)
        /// A question is being worked on (the sheet shows the stage and the seconds since `startedAt`).
        var working: Bool { switch self { case .retrieving, .reading, .answering: return true; default: return false } }
    }
    /// Whole seconds since `start`, never negative (Android AskEngine.elapsedSec).
    nonisolated static func elapsedSec(_ start: Date?, _ now: Date) -> Int { start.map { max(0, Int(now.timeIntervalSince($0))) } ?? 0 }
    /// `sec` is the citation tag's whole second; `at` the passage's exact start, where a tap opens it
    /// (115 for a line starting at 115.4 s opened the line before).
    /// `k` is the short tag the model sees (`[[k]]`), unique across the conversation.
    /// `a`...`b`: the transcript utterances a passage covers (-1 for a note), so neighbours can widen it.
    /// `prompt`: the text as the model reads it (each utterance with its speaker, AskHolder.speakerText), nil: `text`.
    struct Excerpt: Identifiable { let session: Session, sec: Int, text: String, score: Float, at: Double; var k = 0; var a = -1, b = -1; var prompt: String? = nil
        var id: String { session.id.uuidString + "@\(sec)" } }
    /// Retrieval knobs (AskSelect.Retrieval; Android AskEngine.retrieval).
    nonisolated static let retrieval = AskSelect.Retrieval()
    /// `pool`: every excerpt of the conversation so far, this turn's included — what a citation may point to.
    struct Turn: Identifiable { let id = UUID(); let question: String; var answer: String; let excerpts: [Excerpt]; var done: Bool; var pool: [Excerpt] = [] }

    /// The model's `[[k]]` tags rewritten `[[id@sec]]`; a number no excerpt carries is left for the sheet to drop.
    /// `current`: this turn's tags, for repairing a malformed one (AskCite.normalize, default tag syntax only).
    nonisolated static func expandTags(_ answer: String, _ pool: [Excerpt], pattern: NSRegularExpression = ModelCard.AskCard.defaultCitationPattern, current: [Int] = []) -> String {
        let answer = pattern.pattern == ModelCard.AskCard.defaultCitationPattern.pattern ? AskCite.normalize(answer, known: Set(pool.map(\.k).filter { $0 > 0 }), current: current) : answer
        let ns = answer as NSString
        var out = "", last = 0
        for m in pattern.matches(in: answer, range: NSRange(location: 0, length: ns.length)) {
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
            let k = Int(ns.substring(with: m.range(at: 1))) ?? -1
            if let x = pool.first(where: { $0.k == k }) { out += "[[\(x.session.id.uuidString)@\(x.sec)]]" } else { out += ns.substring(with: m.range) }
            last = m.range.location + m.range.length
        }
        return AskSelect.dedupeTags(out + ns.substring(from: last))
    }

    /// A follow-up continues the conversation only if its prompt and a whole answer still fit the cache.
    nonisolated static func followUpFits(seqLength: Int, promptTokens: Int, answerTokens: Int, context: Int) -> Bool {
        seqLength + promptTokens + answerTokens < context
    }

    /// Reciprocal-rank fusion of the dense and keyword passages (meeting summaries left out), one score per
    /// passage: 1/(k+rank) in each list it appears in. A note outranks a chunk at equal cosine in the dense
    /// list (noteBonus); the keyword list keeps the BM25 order.
    /// `speaks`: a transcript passage (meeting, speaker id) of a person the question names gets the note bonus too.
    nonisolated static func fuse(_ dense: [LibrarySearch.Hit], _ keyword: [LibrarySearch.Hit], k: Float = rrfK,
                                 noteBonus: Float = noteBonus, speaks: (UUID, Int?) -> Bool = { _, _ in false }) -> [Excerpt] {
        struct Key: Hashable { let id: UUID, kind: UInt8, a: Int }
        var score: [Key: Float] = [:], first: [Key: Excerpt] = [:], order: [Key] = []
        func add(_ hits: [LibrarySearch.Hit], bonus: Bool) {
            let ps = hits.flatMap { h in h.passages.filter { $0.kind != .meeting }.map { (h.session, $0) } }
            let ranked = ps.enumerated().sorted { a, b in
                func sc(_ x: (Session, LibrarySearch.Passage)) -> Float {
                    bonus ? AskSelect.denseScore(x.1.score, note: x.1.kind == .note, namedSpeaker: x.1.kind == .chunk && speaks(x.0.id, x.1.speakerId), bonus: noteBonus) : x.1.score
                }
                let sa = sc(a.element), sb = sc(b.element)
                return sa != sb ? sa > sb : a.offset < b.offset
            }.map(\.element)
            for (rank, (s, p)) in ranked.enumerated() {
                let key = Key(id: s.id, kind: p.kind.rawValue, a: p.uttIndex)
                score[key, default: 0] += 1 / (k + Float(rank + 1))
                if first[key] == nil {
                    let chunk = p.kind == .chunk
                    first[key] = Excerpt(session: s, sec: Int(p.timeSec), text: p.snippet, score: 0, at: p.timeSec, a: chunk ? p.uttIndex : -1, b: chunk ? p.uttEnd : -1)
                    order.append(key)
                }
            }
        }
        add(dense, bonus: true); add(keyword, bonus: false)
        return order.enumerated().sorted { a, b in
            let sa = score[a.element]!, sb = score[b.element]!
            return sa != sb ? sa > sb : a.offset < b.offset
        }.map { e in
            let x = first[e.element]!
            return Excerpt(session: x.session, sec: x.sec, text: x.text, score: score[e.element]!, at: x.at, a: x.a, b: x.b)
        }
    }

    @Published private(set) var phase = Phase.idle
    @Published private(set) var turns: [Turn] = []
    /// When the question in progress was asked.
    @Published private(set) var startedAt: Date?
    var busy: () -> Bool = { false }
    var recording: () -> Bool = { false }
    static var enabled: Bool { Prefs.askEnabled }
    /// Both models are on disk on a supported iPhone: Prime6 v2 (`ReaderModel.rc2`) and the search model (`EmbedHost`)
    /// whose index the excerpts come from (its keyword pass too).
    static var available: Bool { Prefs.summarizerSupported && EmbedHost.ready && Storage.ready(.rc2) }

    private let holder = AskHolder()
    private var task: Task<Void, Never>?
    private var nextK = 1
    /// The card key of the conversation's system prompt: the first question's language (`AskLanguage`).
    var convKey: String?

    /// Milliseconds the last question's retrieval took (status.log, the latency report).
    private(set) var lastRetrievalMs = 0
    /// `meeting`: the in-meeting Ask (docs/design/in-session-search-ask.md) — retrieval over that one meeting,
    /// no meeting routing, and the answered question kept in its AskHistory.
    func ask(_ sessions: [Session], question: String, meeting: Session? = nil) {
        task?.cancel()
        holder.cancel()
        if busy() { phase = .busy; return }
        let lang = AppLanguage.current.resolved
        let card = Prefs.askModel.card
        let first = turns.isEmpty
        // The answer follows the question; the system prompt is the first question's language, and a follow-up
        // in another language gets the card's word for its own (the conversation's prefix stays as it is).
        let ui = Self.key(lang), want = AskLanguage.answerKey(question, ui: ui)
        if first || convKey == nil { convKey = want }
        let sys = convKey ?? want
        task = Task { [holder] in
            startedAt = Date(); phase = .retrieving
            let t0 = Date()
            var excerpts = await Task.detached(priority: .userInitiated) { meeting.map { holder.retrieveIn($0, question) } ?? holder.retrieve(sessions, question) }.value
            if Task.isCancelled { return }
            lastRetrievalMs = Int(Date().timeIntervalSince(t0) * 1000)
            StatusLog.add("ask retrieved \(excerpts.count) excerpts in \(lastRetrievalMs) ms (\(meeting != nil ? "this meeting" : "\(sessions.count) meetings"))")
            for i in excerpts.indices { excerpts[i].k = nextK; nextK += 1 }
            let current = excerpts.map(\.k)
            let pool = turns.flatMap(\.excerpts) + excerpts
            turns.append(Turn(question: question, answer: "", excerpts: excerpts, done: false, pool: pool))
            phase = .reading(excerpts.count)
            let isBusy = busy
            let inner = Task.detached(priority: .userInitiated) { () -> Result<String, Error> in
                do {
                    let s = try holder.open()
                    s.resume()
                    let t = s.template
                    let asked = AskLanguage.asked(question, ui: ui, system: sys, answerIn: card.ask.answerIn)
                    let zh = want.hasPrefix("zh")
                    var prompt = first ? t.p0 + card.withHeader(AskCite.systemPrompt(card.ask.system[sys] ?? Self.system(lang, card), answerKey: sys)) + t.p1 : t.p3
                    prompt += Self.excerptsAndQuestion(card, excerpts, zh, asked) + t.p2
                    let tPrompt = Date()
                    let toks = s.tokenize(prompt, special: true)
                    // A follow-up that would leave no room for a whole answer, or that the cache refuses, starts a
                    // fresh conversation with this question only (the answer was cut short before).
                    if !first && !Self.followUpFits(seqLength: s.seqLength, promptTokens: toks.count, answerTokens: card.ask.answerTokens, context: s.context)
                        || s.append(toks) < 0 {
                        StatusLog.add("ask: prompt does not fit the conversation (\(s.seqLength) + \(toks.count) + \(card.ask.answerTokens)): fresh conversation")
                        s.reset()
                        let fresh = t.p0 + card.withHeader(AskCite.systemPrompt(card.ask.system[want] ?? Self.system(lang, card), answerKey: want)) + t.p1 + Self.excerptsAndQuestion(card, excerpts, zh, AskLanguage.asked(question, ui: ui, system: want, answerIn: card.ask.answerIn)) + t.p2
                        DispatchQueue.main.async { AskEngine.shared.convKey = want }
                        if s.append(s.tokenize(fresh, special: true)) < 0 { throw ReaderError(description: "prompt does not fit") }
                    }
                    let pre = s.lastStats   // the prompt's prefill (append runs its own generate call)
                    var sb = ""
                    let askSampler = card.askSampler
                    _ = s.generateGuarded(maxTokens: card.ask.answerTokens, stop: "", sampler: askSampler, ban: [], guard: nil) { piece in
                        if Task.isCancelled || isBusy() { s.cancel() }
                        if sb.isEmpty { DispatchQueue.main.async { if AskEngine.shared.phase.working { AskEngine.shared.phase = .answering } } }
                        sb += piece
                        let now = Self.expandTags(OpenCC.polishAskAnswer(sb, answerKey: want), pool, pattern: card.ask.citationPattern, current: current)
                        DispatchQueue.main.async { AskEngine.shared.publish(now, done: false) }
                    }
                    let st = s.lastStats; StatusLog.add(String(format: "ask answered in %.1f s: prefilled %d (reused %d) in %.1f s, generated %d in %.1f s; seq %d / ctx %d", Date().timeIntervalSince(tPrompt), Int(pre[0]), Int(pre[1]), pre[3], Int(st[2]), st[4], s.seqLength, s.context))
                    let finalAnswer = Self.expandTags(OpenCC.polishAskAnswer(sb.trimmingCharacters(in: .whitespacesAndNewlines), answerKey: want), pool, pattern: card.ask.citationPattern, current: current)
                    #if VOX_DEV
                    // DEV: the excerpt tags and the answer, so a device run can be checked from status.log (Android logcat).
                    StatusLog.add("ask excerpts: " + excerpts.map { "[[\($0.k)]]=\($0.session.title.prefix(16))@\($0.sec)" }.joined(separator: " "))
                    StatusLog.add("ask answer: " + finalAnswer.replacingOccurrences(of: "\n", with: " ⏎ "))
                    #endif
                    return .success(finalAnswer)
                } catch { return .failure(error) }
            }
            let result = await withTaskCancellationHandler {
                await inner.value
            } onCancel: {
                inner.cancel()
                holder.cancel()
            }
            switch result {
            case .success(let a):
                publish(a, done: true); phase = isBusy() && a.isEmpty ? .busy : .idle
                if let m = meeting, !a.isEmpty, !Task.isCancelled, Dev.env["VOX_ASK_NOHISTORY"] == nil {   // DEV: device checks on a real library leave it untouched
                    let item = AskHistory.Item(q: question.trimmingCharacters(in: .whitespacesAndNewlines), a: a, t: Date().timeIntervalSince1970, x: excerpts.map { [Double($0.sec), $0.at] })
                    Task.detached { AskHistory.append(m.id, item) }
                }
            case .failure(let e) where Task.isCancelled: StatusLog.add("ask cancelled: \(e)")   // Cancel / a new question: no error to show
            case .failure(let e): publish(turns.last?.answer ?? "", done: true); StatusLog.add("ask failed: \(e)"); phase = .failed("\(e)")
            }
        }
    }

    private func publish(_ answer: String, done: Bool) {
        guard !turns.isEmpty else { return }
        turns[turns.count - 1].answer = answer; turns[turns.count - 1].done = done
    }
    /// Stops the answer in progress (the model stays loaded for a follow-up).
    func cancel() { holder.cancel(); task?.cancel(); task = nil; if !turns.isEmpty { turns[turns.count - 1].done = true }; if phase != .busy { phase = .idle } }
    /// Forgets the conversation and frees the reader model (the sheet closed).
    func release() { cancel(); turns = []; nextK = 1; convKey = nil; phase = .idle; let h = holder; Task.detached { h.close() } }
    func reset() { cancel(); turns = []; nextK = 1; convKey = nil; phase = .idle; holder.reset() }

    /// The excerpts as the reader sees them. For an answer outside Chinese, amounts are written in digits (ChineseAmounts).
    nonisolated static func render(_ xs: [Excerpt], _ zh: Bool, _ card: ModelCard) -> String {
        if xs.isEmpty { return card.ask.noExcerpts + "\n" }
        return card.ask.ordered(xs).map { x in
            let t = (x.prompt ?? x.text).trimmingCharacters(in: .whitespacesAndNewlines)
            return "\(card.ask.tag(x.k)) \(x.session.title) · \(ReaderProtocol.formatTs(x.sec))\n\(zh ? t : ChineseAmounts.toDigits(t))\n\n"
        }.joined()
    }
    /// The user turn's body: optional `questionBefore`, the excerpts (in the card's order, with its tags),
    /// then the question in `questionAfter`.
    nonisolated static func excerptsAndQuestion(_ card: ModelCard, _ xs: [Excerpt], _ zh: Bool, _ question: String) -> String {
        var out = ""
        if let b = card.ask.before(question) { out += b + "\n" }
        out += render(xs, zh, card) + "\n\n" + card.ask.after(question)
        return out
    }
    nonisolated static func cardRetrieval(_ card: ModelCard) -> AskSelect.Retrieval {
        var r = retrieval
        if let k = card.ask.maxExcerpts { r.maxExcerpts = k }
        if let b = card.ask.excerptTokens { r.budgetTokens = b }
        return r
    }
    /// The card's system prompt for an interface language (the fallback when the card lacks a key).
    nonisolated static func system(_ lang: AppLanguage, _ card: ModelCard) -> String { card.ask.system[key(lang)]! }
    /// The card's answer-language key of an interface language.
    nonisolated static func key(_ lang: AppLanguage) -> String { lang == .zhHans ? "zh-Hans" : lang == .zhHant ? "zh-Hant" : "en" }
}

/// The reader model and tokenizer Ask keeps while the sheet is open (background threads only).
final class AskHolder: @unchecked Sendable {
    private let lock = NSLock()
    #if VOX_REAL_READER
    private var engine: MfaEngine?, tok: SpTokenizer?, session: MfaSession?, modelId: String?
    func tokenizer() throws -> SpTokenizer {
        if let tok { return tok }
        let m = ReaderModel.rc2
        let t = try SpTokenizer(path: Storage.modelsRoot.appendingPathComponent(m.id).appendingPathComponent(m.tokenizerFile).path)
        tok = t; return t
    }
    func open() throws -> MfaSession {
        lock.lock(); defer { lock.unlock() }
        let m = ReaderModel.rc2
        if let session, modelId == m.id { return session }
        closeLocked()
        guard Prefs.summarizerSupported else { throw ReaderError(description: L("ask_unsupported_ram")) }
        guard Storage.ready(m) else { throw ReaderError(description: L("ask_no_model")) }
        let dir = Storage.modelsRoot.appendingPathComponent(m.id).path
        let t0 = Date()
        let e = try MfaEngine(dir: dir, ctx: m.card.askContext,   // Ask never opens a summarizer's 32k context
                               threads: Prefs.effectiveThreads, weightCache: dir + "/" + ModelStore.weightCache, stopIds: m.template.stopIds, main: m.mainFile)
        StatusLog.add(String(format: "reader loaded for Ask in %.1f s", Date().timeIntervalSince(t0)))
        let s = MfaSession(engine: e, tok: try tokenizer(), template: m.template)
        engine = e; session = s; modelId = m.id
        return s
    }
    func cancel() { session?.cancel() }
    func reset() { session?.reset(); session?.resume() }
    private func closeLocked() { session = nil; modelId = nil; engine = nil; tok = nil }
    func close() { lock.lock(); closeLocked(); lock.unlock() }
    private func count(_ text: String) -> Int { ((try? tokenizer())?.encode(text).count) ?? text.count / 3 }
    func countTokens(_ text: String) -> Int { count(text) }
    #else
    func open() throws -> StubLlm { throw ReaderError(description: "reader not built") }
    func cancel() {}
    func reset() {}
    func close() {}
    private func count(_ text: String) -> Int { text.count / 3 }
    func countTokens(_ text: String) -> Int { count(text) }
    #endif

    /// Hybrid retrieval: dense (when the embedder is there) and keyword passages, meeting routing
    /// (AskSelect.routeMeetings), AskEngine.fuse, then AskSelect.select with AskEngine.retrieval.
    func retrieve(_ sessions: [Session], _ question: String) -> [AskEngine.Excerpt] {
        let card = Prefs.askModel.card
        let p = AskEngine.cardRetrieval(card)
        let depth = p.routeMeetings > 0 ? max(p.perMeeting, p.routeDepth) : p.perMeeting
        let qv = EmbedHost.use(threads: 2, { $0.embed(EmbedPrompts.query(question)) }) ?? nil
        let dense = qv.map { LibrarySearch.dense(sessions, qv: $0, maxPassages: depth, snippetChars: 1200) } ?? []
        let english = Self.englishQuestion(question)
        let keyword = Self.lexical(english, question, dense, LibrarySearch.keyword(sessions, query: question, maxPassages: depth, snippetChars: 1200))
        // "What did Mark say": the meetings Mark is linked in are routed first, and his lines get the note bonus
        // (retrieval only: the excerpts already carry "Mark:", the prompt is unchanged).
        let personMeetings = PeopleStore.meetingsNaming(question, sessions)
        let routed = AskSelect.routeMeetings(
            dense: dense.map { h in (h.session.id.uuidString, h.passages.filter { $0.kind != .meeting }.map(\.score)) },
            keyword: keyword.map { h in (h.session.id.uuidString, h.passages.map(\.score)) }, p.routeMeetings, people: Set(personMeetings.keys))
        // The other meetings keep perMeeting candidates per list (the passages are in score order).
        func trim(_ hs: [LibrarySearch.Hit]) -> [LibrarySearch.Hit] {
            hs.map { h in routed.contains(h.session.id.uuidString) ? h : LibrarySearch.Hit(session: h.session, score: h.score, passages: Array(h.passages.prefix(p.perMeeting))) }
        }
        let fused = AskEngine.fuse(trim(dense), trim(keyword), k: p.rrfK, noteBonus: english ? 0 : AskEngine.noteBonus) { id, sid in sid.map { personMeetings[id.uuidString]?.contains($0) == true } ?? false }
        let inRoute: (AskEngine.Excerpt) -> Bool = { routed.contains($0.session.id.uuidString) }
        let ranked = Self.anchored(fused.filter(inRoute) + fused.filter { !inRoute($0) }, question, routed: inRoute)
        let byId = Dictionary(sessions.map { ($0.id.uuidString, $0) }, uniquingKeysWith: { a, _ in a })
        let items = ranked.map { AskSelect.Item(meeting: $0.session.id.uuidString, sec: $0.sec, at: $0.at, text: $0.text, score: $0.score, a: $0.a, b: $0.b) }
        func speak(_ x: AskSelect.Item) -> String { byId[x.meeting].map { Self.speakerText($0, x.a, x.b, x.text, card) } ?? x.text }
        var q = p
        q.noteShare = AskCite.noteShare(questionIsEnglish: english)
        let chosen = AskSelect.select(items, q, tokens: { self.count($0) }, src: AskTranscripts(byId: byId), prompt: speak)
        return chosen.compactMap { x in
            byId[x.meeting].map { AskEngine.Excerpt(session: $0, sec: x.sec, text: x.text, score: x.score, at: x.at, a: x.a, b: x.b, prompt: speak(x)) }
        }
    }

    static func englishQuestion(_ question: String) -> Bool { AskLanguage.answerKey(question, ui: "") == "en" }
    /// The keyword hits that join the ranking: all of them (AskCite.usesKeywords), else only the passages holding a
    /// Latin anchor of the question as a whole word.
    static func lexical(_ english: Bool, _ question: String, _ dense: [LibrarySearch.Hit], _ keyword: [LibrarySearch.Hit]) -> [LibrarySearch.Hit] {
        if AskCite.usesKeywords(questionIsEnglish: english, densePassages: dense.flatMap { $0.passages.filter { $0.kind == .chunk }.map(\.snippet) }) { return keyword }
        let holds = AskCite.holdsLatinAnchor(question, fold: { Keywords.fold($0, OpenCC.simplifiedChars) })
        return keyword.compactMap { h in
            let ps = h.passages.filter { holds($0.snippet) }
            return ps.isEmpty ? nil : LibrarySearch.Hit(session: h.session, score: h.score, passages: ps)
        }
    }
    /// The fused passages with those holding the question's rare words first (AskCite.anchored).
    static func anchored(_ xs: [AskEngine.Excerpt], _ question: String, routed: (AskEngine.Excerpt) -> Bool = { _ in true }) -> [AskEngine.Excerpt] {
        AskCite.anchored(xs, question: question, fold: { Keywords.fold($0, OpenCC.simplifiedChars) }, text: \.text, routed: routed)
    }

    /// An excerpt's text as the model reads it when the card asks for speakers (Android AskEngine.speakerText): a
    /// transcript excerpt line by line, each utterance with its speaker as the meeting shows it (the user's name, else
    /// "語者 N" / "Speaker N" in the interface language); a note's S-numbers resolved the same way.
    nonisolated static func speakerText(_ s: Session, _ a: Int, _ b: Int, _ text: String, _ card: ModelCard) -> String {
        guard card.ask.speakerLine != nil else { return text }
        if a < 0 { return SpeakerRefs.resolve(text, label: { s.name($0) }, known: Set(s.lines.map(\.speaker))) }
        guard s.lines.indices.contains(a) else { return text }
        // One line per speaker turn: consecutive utterances of the same speaker are joined under one label.
        var out: [String] = [], cur: Int? = nil, buf = ""
        for l in s.lines[a...min(max(b, a), s.lines.count - 1)] {
            if !buf.isEmpty && l.speaker != cur { out.append(card.ask.line(s.name(cur!), buf)); buf = "" }
            buf += (buf.isEmpty ? "" : " ") + l.text; cur = l.speaker
        }
        if !buf.isEmpty, let c = cur { out.append(card.ask.line(s.name(c), buf)) }
        return out.joined(separator: "\n")
    }
}

extension AskHolder {
    /// The in-meeting retrieval (Android AskEngine.retrieveIn): dense (when the meeting is indexed and the embedder is
    /// there) and keyword passages of `s` only, routeDepth candidates per list (what a routed meeting gets), no routing,
    /// AskEngine.fuse, then AskSelect.select. A meeting not indexed yet is cut on the fly for the keyword half.
    func retrieveIn(_ s: Session, _ question: String) -> [AskEngine.Excerpt] {
        let card = Prefs.askModel.card
        let p = AskEngine.cardRetrieval(card)
        let depth = max(p.perMeeting, p.routeDepth)
        let indexed = LibrarySearch.index(s.id) != nil
        // Not indexed yet: the keyword half only, and the index is asked for meanwhile (Android parity).
        if !indexed, EmbedHost.ready, Dev.env["VOX_NOINDEX"] == nil { DispatchQueue.main.async { LibraryIndexer.shared.request(s) } }
        let qv = indexed ? (EmbedHost.use(threads: 2, { $0.embed(EmbedPrompts.query(question)) }) ?? nil) : nil
        let dense = qv.map { LibrarySearch.dense([s], qv: $0, maxPassages: depth, snippetChars: 1200) } ?? []
        let english = Self.englishQuestion(question)
        let keyword = Self.lexical(english, question, dense, LibrarySearch.keyword([s], query: question, maxPassages: depth, snippetChars: 1200, unindexed: true))
        StatusLog.add("ask this meeting: indexed \(indexed), dense \(dense.flatMap(\.passages).count), keyword \(keyword.flatMap(\.passages).count)")
        let speakers = PeopleStore.meetingsNaming(question, [s])[s.id.uuidString] ?? []
        let fused = AskEngine.fuse(dense, keyword, k: p.rrfK, noteBonus: english ? 0 : AskEngine.noteBonus) { _, sid in sid.map { speakers.contains($0) } ?? false }
        let ranked = Self.anchored(fused, question)
        let id = s.id.uuidString
        let items = ranked.map { AskSelect.Item(meeting: id, sec: $0.sec, at: $0.at, text: $0.text, score: $0.score, a: $0.a, b: $0.b) }
        func speak(_ x: AskSelect.Item) -> String { Self.speakerText(s, x.a, x.b, x.text, card) }
        var q = p
        q.noteShare = AskCite.noteShare(questionIsEnglish: english)
        let chosen = AskSelect.select(items, q, tokens: { self.countTokens($0) }, src: AskTranscripts(byId: [id: s], unindexed: true), prompt: speak)
        return chosen.map { AskEngine.Excerpt(session: s, sec: $0.sec, text: $0.text, score: $0.score, at: $0.at, a: $0.a, b: $0.b, prompt: speak($0)) }
    }
}

/// The library's transcripts as AskSelect sees them: a meeting's indexed chunks and the text of its utterances.
/// `unindexed` (the in-meeting Ask): a meeting with no index is chunked on the fly.
private struct AskTranscripts: AskSelect.Transcripts {
    let byId: [String: Session]
    var unindexed = false
    func chunks(_ meeting: String) -> [ClosedRange<Int>] {
        guard let s = byId[meeting], let vs = LibrarySearch.index(s.id)?.vectors ?? (unindexed ? LibrarySearch.unindexedVectors(s) : nil) else { return [] }
        return vs.filter { $0.kind == .chunk }.map { Int($0.a)...Int($0.b) }.sorted { $0.lowerBound < $1.lowerBound }
    }
    func span(_ meeting: String, _ a: Int, _ b: Int) -> AskSelect.Item? {
        guard let s = byId[meeting], s.lines.indices.contains(a), a <= b else { return nil }
        let b = min(b, s.lines.count - 1)
        return AskSelect.Item(meeting: meeting, sec: Int(s.lines[a].start), at: s.lines[a].start,
                              text: s.lines[a...b].map(\.text).joined(separator: " "), score: 0, a: a, b: b)
    }
}

/// The Ask sheet: question, streamed answer with citation links, sources, follow-up.
struct AskSheet: View {
    @ObservedObject var m: Model
    @ObservedObject var ask = AskEngine.shared
    let initial: String
    /// Opens a meeting at a time (the citation tapped).
    let open: (Session, Double) -> Void
    /// The in-meeting Ask: questions over this meeting only, its earlier questions (AskHistory) shown above.
    var meeting: Session? = nil
    /// The scope switch (spec scope-redesign): ≤ 3 levels, the first the default (where Ask was opened). Empty from a
    /// meeting: this meeting, its collection / channel / source type, All (computed at appear).
    var scopes: [AskScope] = []
    /// Below the RAM gate there is no model to ask: the one tap that finds words in the transcript instead.
    var searchTranscript: (() -> Void)? = nil
    @State private var levels: [AskScope] = []
    @State private var scopeIx = 0
    /// The meeting the questions are about: the in-meeting Ask while its scope is "this meeting".
    private var here: Session? { meeting != nil && (levels.isEmpty || levels[min(scopeIx, levels.count - 1)].isMeeting) ? meeting : nil }
    private var inScope: [Session] { levels.isEmpty ? m.library.sessions : levels[min(scopeIx, levels.count - 1)].filter(m.library.sessions) }
    @State private var followup = ""
    @State private var history: [AskEngine.Turn] = []
    @State private var confirmClear = false
    /// The run was working at the previous phase change: its end is the moment to confirm by touch.
    @State private var askWasWorking = false
    /// The composer is the sheet's reason for existing: it takes focus when the sheet settles.
    @FocusState private var composer: Bool
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        if !Prefs.summarizerSupported {
                            Text(L("ask_unsupported_ram")).font(.body).foregroundStyle(Vox.ink)
                            Button(L("search_transcript"), systemImage: "magnifyingglass") { if let searchTranscript { searchTranscript() } else { dismiss() } }
                                .buttonStyle(.voxProminent).controlSize(.large).accessibilityIdentifier("askSearchTranscript")
                        }
                        if !levels.isEmpty { AskScopeBar(scopes: levels, index: $scopeIx) }
                        if Prefs.summarizerSupported, ask.turns.isEmpty, here == nil || history.isEmpty, !ask.phase.working { starters }
                        if here != nil, !history.isEmpty { Text(L("ask_meeting_earlier")).font(.caption.weight(.semibold)).foregroundStyle(.secondary) }
                        ForEach((here != nil ? history : []) + ask.turns) { t in
                            if here != nil, !history.isEmpty, t.id == ask.turns.first?.id { Divider() }
                            Text(ScreenScript.gen(t.question)).font(.headline).frame(maxWidth: .infinity, alignment: .trailing).multilineTextAlignment(.trailing)
                            VStack(alignment: .leading, spacing: 8) {
                                if t.answer.isEmpty && !t.done { phaseRow } else {
                                    if !t.done { phaseRow }
                                    CiteText(Self.linked(t.answer, t.pool)).font(.body).contentShape(Rectangle())
                                        // Not `.textSelection`: the system's Copy and Share would send the answer without its AI notice.
                                        .contextMenu {
                                            if t.done && !t.answer.isEmpty {
                                                Button { UIPasteboard.general.string = Self.copyText(t); Haptics.success() } label: { Label(L("copy"), systemImage: "doc.on.doc") }
                                                ShareLink(item: Self.copyText(t)) { Label(L("share_go"), systemImage: "square.and.arrow.up") }
                                            }
                                        }
                                        .environment(\.openURL, OpenURLAction { u in
                                            if u.scheme == "voxask", let s = t.pool.first(where: { $0.session.id.uuidString == u.host?.uppercased() }), let sec = Int(u.path.dropFirst()) { open(s.session, t.pool.first(where: { $0.session.id == s.session.id && $0.sec == sec })?.at ?? Double(sec)); return .handled }
                                            return .systemAction })
                                }
                                if t.done && !(t.excerpts.isEmpty && t.answer.isEmpty) { AskSources(turn: t, showTitles: here == nil, open: open) }
                            }.padding(12).frame(maxWidth: .infinity, alignment: .leading).background(Vox.raised, in: RoundedRectangle(cornerRadius: Vox.radiusGroup)).overlay(RoundedRectangle(cornerRadius: Vox.radiusGroup).stroke(Vox.hairline)).id(t.id)
                        }
                        if case .failed(let e) = ask.phase { Text(Self.errorText(e)).font(.footnote).voxFore(Vox.danger) }
                        if ask.phase == .busy { AskBusyRow(runner: m.runner, recording: m.capture.recording, search: { if let searchTranscript { searchTranscript() } else { dismiss() } }) }
                        if levels.count > 1, scopeIx < levels.count, case let l = levels[scopeIx], !l.isMeeting { Text(L("ask_scope_note", l.label)).font(.caption).foregroundStyle(.secondary) }
                        Text(L("ask_disclaimer")).font(.caption2).foregroundStyle(.secondary)
                    }.padding(16)
                }
                .onChange(of: ask.turns.last?.answer) { _, _ in if let id = ask.turns.last?.id { proxy.scrollTo(id, anchor: .bottom) } }
                // The answer arrived: confirm it by touch (an answer takes tens of seconds — the last line is the signal).
                // Only a run that was working counts: opening a sheet with earlier questions is silent.
                .onChange(of: ask.phase) { _, p in
                    defer { askWasWorking = p.working }
                    if askWasWorking && !p.working, let t = ask.turns.last, t.done, !t.answer.isEmpty { Haptics.success() }
                }
            }
            .scrollDismissesKeyboard(.interactively)   // dragging the answers down drops the keyboard; tap the field to ask again
            .background(Vox.bg)
            .safeAreaInset(edge: .bottom) {
                if Prefs.summarizerSupported { HStack {
                    TextField(L(!ask.turns.isEmpty ? "ask_followup_hint" : here != nil ? "ask_meeting_hint" : "ask_open_hint"), text: $followup).focused($composer).submitLabel(.send).onSubmit(send)
                    // Hides the keyboard (a .keyboard toolbar never showed for this field on iOS 26: it sits in a safeAreaInset).
                    if composer { Button { composer = false } label: { Image(systemName: "keyboard.chevron.compact.down").tapTarget() }.accessibilityLabel(L("done")) }
                    if ask.phase.working {
                        Button(L("ask_cancel")) { ask.cancel() }
                    } else {
                        Button(action: send) { Image(systemName: "paperplane.fill").tapTarget() }.disabled(followup.trimmingCharacters(in: .whitespaces).isEmpty).accessibilityLabel(L("ask_cd"))
                    }
                }
                // Redesign: the composer pill.
                .padding(.leading, 16).padding(.trailing, 6).frame(minHeight: 48)
                .background(Vox.fill, in: Capsule())
                .padding(.horizontal, 12).padding(.vertical, 8).background(Vox.bg)
                }
            }
            // The principal VStack below is the bar's title (title + subtitle); a navigationTitle under it is dead.
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) { VStack {
                    Text(L(here != nil ? "ask_meeting_title" : "ask_title")).font(.headline)
                    Text(here.map { ScreenScript.gen($0.title) + " · " + L("ask_experimental") } ?? L("ask_experimental")).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                } }
                ToolbarItem(placement: .cancellationAction) { Button(L("done")) { dismiss() } }
                // In-meeting: a new conversation also forgets this meeting's earlier questions.
                // Saved questions are lost for good, so a meeting with any asks first; nothing to clear → disabled.
                ToolbarItem(placement: .primaryAction) { Button { if here != nil, !(history.isEmpty && ask.turns.isEmpty) { confirmClear = true } else { ask.reset() } } label: { Text(L("ask_clear")) }
                    .disabled(history.isEmpty && ask.turns.isEmpty)
                    .accessibilityLabel(L(here != nil ? "ask_meeting_clear" : "ask_reset"))
                    .confirmationDialog(L("ask_meeting_clear"), isPresented: $confirmClear, titleVisibility: .visible) {
                        Button(L("ask_meeting_clear"), role: .destructive) { ask.reset(); if let m = meeting { history = []; AskHistory.clear(m.id) } }
                        Button(L("cancel"), role: .cancel) {}
                    } }
            }
        }
        .onAppear {
            if let mt = meeting {
                history = AskHistory.load(mt.id).map { i in
                    let xs = i.x.filter { $0.count == 2 }.map { AskEngine.Excerpt(session: mt, sec: Int($0[0]), text: "", score: 0, at: $0[1]) }
                    return AskEngine.Turn(question: i.q, answer: i.a, excerpts: xs, done: true, pool: xs)
                }
            }
            levels = !scopes.isEmpty ? scopes : meeting.map { AskScope.levels(for: $0, library: m.library.sessions) }
                ?? [AskScope(id: "all", label: L("ask_scope_all"), ids: nil, count: m.library.sessions.count)]
            if !Prefs.summarizerSupported { return }
            if ask.turns.isEmpty, !initial.isEmpty { ask.ask(inScope, question: initial, meeting: here) }
            else if meeting != nil, initial.isEmpty { SessionView.preloadEmbedder() }
            // The keyboard with the sheet: typing is the reason this sheet opens, and the composer lives in a
            // safe-area inset so the keyboard lifts it. 0.4 s lets the sheet finish presenting first.
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { composer = true }
        }
        .task {
            // DEV: VOX_ASK_CLEAR=<seconds> taps ↺ that long after the sheet opens (history checks without UI automation).
            if let m = meeting, let c = Dev.env["VOX_ASK_CLEAR"].flatMap(Double.init) {
                try? await Task.sleep(nanoseconds: UInt64(c * 1e9)); ask.reset(); history = []; AskHistory.clear(m.id)
                StatusLog.add("ask history cleared: \(AskHistory.load(m.id).count) left"); return
            }
            // DEV (README animation): VOX_ASK_OPEN=<seconds> taps the source at that second once the answer is in.
            guard let sec = Dev.env["VOX_ASK_OPEN"].flatMap(Int.init) else { return }
            for _ in 0..<240 {
                if let t = ask.turns.last, t.done, let x = t.excerpts.first(where: { $0.sec == sec }) {
                    try? await Task.sleep(nanoseconds: 3_000_000_000); open(x.session, x.at); return
                }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
        }
        // Another scope: another conversation (its excerpts came from the old one).
        .onChange(of: scopeIx) { _, _ in ask.reset() }
        .onDisappear { ask.release() }
    }
    /// Three questions to start from (the conversation is empty).
    private var starters: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(1...3, id: \.self) { i in
                let q = L((here != nil ? "ask_starter_meeting_" : "ask_starter_library_") + "\(i)")
                Button { followup = q; send() } label: {
                    Text(q).font(.subheadline).multilineTextAlignment(.leading).padding(.horizontal, 14).padding(.vertical, 8).frame(minHeight: 44)
                        .background(Vox.accentTint, in: Capsule()).foregroundStyle(Vox.accent).contentShape(Capsule())
                }.buttonStyle(.plain).accessibilityIdentifier("askStarter\(i)")
            }
        }
    }
    /// The engine's message in the user's words; the app's own refusals are shown as they are.
    static func errorText(_ e: String) -> String {
        if e == L("ask_no_model") || e == L("ask_unsupported_ram") { return e }
        return L(AskCite.isContextError(e) ? "ask_error_context" : "ask_error_generic")
    }
    /// The stage and the seconds since the question: a 20 s wait with a bare spinner looked hung.
    private var phaseRow: some View {
        TimelineView(.periodic(from: .now, by: 0.5)) { ctx in
            let secs = AskEngine.elapsedSec(ask.startedAt, ctx.date)
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Group {
                    switch ask.phase {
                    case .retrieving: Text(L(here != nil ? "ask_meeting_stage_searching" : "ask_stage_searching", secs))
                    case .reading(let n): Text(L(n == 1 ? "ask_stage_reading_one" : "ask_stage_reading", n, secs))
                    default: Text(L("ask_stage_answering", secs))
                    }
                }.font(.subheadline).foregroundStyle(.secondary).monospacedDigit()
            }
        }
    }
    private func send() {
        let q = followup.trimmingCharacters(in: .whitespacesAndNewlines); guard !q.isEmpty else { return }
        followup = ""; ask.ask(inScope, question: q, meeting: here)
    }
    /// An excerpt as listed under the sources: its S-numbers (a note passage) named as its meeting names them (display only).
    static func named(_ x: AskEngine.Excerpt) -> String {
        let s = x.session, known = Set(s.lines.map(\.speaker))
        // Quoted text in the app's script (display only; the model read the stored text).
        return SpeakerRefs.resolve(ScreenScript.said(x.text), label: { ScreenScript.name(s, $0) }, known: known.isEmpty ? nil : known)
    }
    /// `[[id@sec]]` → "n · m:ss" links (voxask://id/sec), checked against the excerpts; n is the order of first
    /// citation in this answer, the number the sources list shows it under.
    static func linked(_ text: String, _ xs: [AskEngine.Excerpt]) -> AttributedString {
        // A tag still being written (streaming) or cut by the token cap is hidden, not shown raw.
        // A saved answer may be in the other script (asked before a language switch): shown in the app's script.
        let cleaned = UiText.stripHanSpaces(ScreenScript.gen(text)).replacingOccurrences(of: #"\[\[[^\]\n]*$"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\[\[[^@\]\n]*\]\]"#, with: "", options: .regularExpression)   // `[[no excerpt]]`
            .replacingOccurrences(of: #"(?m)^[ \t]*[*-][ \t]+"#, with: "• ", options: .regularExpression)   // Markdown bullets, shown as text
        let rx = try! NSRegularExpression(pattern: #"\[\[([0-9A-Fa-f-]{36})@(\d+)\]\]"#)
        // The model names speakers by its S-numbers (from the notes): each as the cited meeting names it (display only).
        let text = SpeakerRefs.resolveCited(cleaned, cite: rx) { mt in
            let ns = cleaned as NSString, id = ns.substring(with: mt.range(at: 1)).uppercased()
            guard let s = xs.first(where: { $0.session.id.uuidString == id })?.session else { return nil }
            let known = Set(s.lines.map(\.speaker))
            return SpeakerRefs.Labels(label: { ScreenScript.name(s, $0) }, known: known.isEmpty ? nil : known)
        }
        var out = AttributedString()
        let ns = text as NSString
        var last = 0, numbered: [String] = []
        for mt in rx.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
            out += AttributedString(ns.substring(with: NSRange(location: last, length: mt.range.location - last)))
            let id = ns.substring(with: mt.range(at: 1)).uppercased(), sec = Int(ns.substring(with: mt.range(at: 2))) ?? 0
            // Checked against the excerpts of this conversation (Android AskEngine.cite): the exact tag, else the nearest excerpt
            // of that meeting (a made-up second), else dropped.
            let same = xs.filter { $0.session.id.uuidString == id }
            if let x = same.first(where: { $0.sec == sec }) ?? same.min(by: { abs($0.sec - sec) < abs($1.sec - sec) }) {
                // Redesign: the summary's citation pill (text on its 12 % tint, thin no-break spaces as padding).
                let n = numbered.firstIndex(of: x.id).map { $0 + 1 } ?? { numbered.append(x.id); return numbered.count }()
                var a = AttributedString("\u{202F}\(n)\u{202F}·\u{202F}\(ReaderProtocol.formatTs(x.sec))\u{202F}")
                a[Attr.Link.self] = URL(string: "voxask://\(id)/\(x.sec)"); a[Attr.Foreground.self] = Vox.accent   // Attr: Sendable-safe keys
                a[Attr.Background.self] = Vox.accent.opacity(0.12); a[Attr.Font.self] = .caption.weight(.semibold)
                out += a
            }
            last = mt.range.location + mt.range.length
        }
        out += AttributedString(ns.substring(from: last))
        out = UiText.emphasized(out)
        if UiText.hasHan(text) { out.languageIdentifier = AppLanguage.current.cjkLanguage }
        return out
    }
    /// An answer that leaves as text (copied, shared): as shown on screen, and it says itself that AI wrote it.
    static func copyText(_ t: AskEngine.Turn) -> String { ShareCore.withNotice(String(linked(t.answer, t.pool).characters), L("ask_ai_notice")) }
}

/// Under an answer: the excerpts it cites, by meeting, numbered as its chips are; the ones it was given and did
/// not cite stay folded.
private struct AskSources: View {
    let turn: AskEngine.Turn
    let showTitles: Bool
    let open: (Session, Double) -> Void
    @State private var more = false
    var body: some View {
        let citedAt = AskCite.cited(turn.answer, excerpts: turn.pool.map { AskCite.Ref($0.session.id.uuidString, $0.sec) })
        let cited = citedAt.map { turn.pool[$0] }
        let rest = AskCite.uncited(excerpts: turn.excerpts.count, pool: turn.pool.count, cited: citedAt).map { turn.excerpts[$0] }
        var meetings: [Session] = []
        for x in cited where !meetings.contains(where: { $0.id == x.session.id }) { meetings.append(x.session) }
        return VStack(alignment: .leading, spacing: 8) {
            if !cited.isEmpty { Text(L("ask_sources")).font(.caption.weight(.semibold)).foregroundStyle(.secondary).padding(.top, 4).accessibilityAddTraits(.isHeader) }
            ForEach(meetings) { s in
                if showTitles { Text(ScreenScript.gen(s.title)).font(.caption.weight(.semibold)).foregroundStyle(Vox.ink2).accessibilityAddTraits(.isHeader) }
                // By position: a note and a transcript passage at the same second share the id (session@sec).
                ForEach(Array(cited.enumerated()).filter { $0.element.session.id == s.id }, id: \.offset) { i, x in row(x, i + 1) }
            }
            if !rest.isEmpty {
                Button { more.toggle() } label: {
                    Label(L("ask_sources_more", rest.count), systemImage: more ? "chevron.up" : "chevron.down").labelStyle(.titleAndIcon).font(.caption.weight(.semibold))
                }.buttonStyle(.plain).foregroundStyle(.secondary).accessibilityIdentifier("askMoreSources")
                if more { ForEach(Array(rest.enumerated()), id: \.offset) { _, x in row(x, nil, title: showTitles) } }
            }
        }
    }
    private func row(_ x: AskEngine.Excerpt, _ n: Int?, title: Bool = false) -> some View {
        let text = (title ? ScreenScript.gen(x.session.title) + " — " : "") + AskSheet.named(x)
        return Button { open(x.session, x.at) } label: {
            HStack(alignment: .top, spacing: 6) {
                Text((n.map { "\($0) · " } ?? "") + ReaderProtocol.formatTs(x.sec)).font(Vox.fontPill.monospacedDigit()).foregroundStyle(Vox.accent)
                    .padding(.horizontal, 6).padding(.vertical, 2).background(Vox.accent.opacity(0.12), in: Capsule())
                Text(text).font(.caption).lineLimit(2).multilineTextAlignment(.leading)
            }
        }.buttonStyle(.plain)
        .accessibilityLabel(L("cite_jump_a11y", x.sec / 60, x.sec % 60) + " " + text)
    }
}

/// Ask is refused while a recording or a job holds the model: say so, how long the job has left, and offer the
/// one thing that works meanwhile.
private struct AskBusyRow: View {
    @ObservedObject var runner: JobRunner
    let recording: Bool
    let search: () -> Void
    @State private var first: (at: Date, p: Double)?
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(L("ask_busy")).font(.footnote).foregroundStyle(.secondary)
            if !recording, runner.activeJob != nil {
                TimelineView(.periodic(from: .now, by: 1)) { ctx in
                    let p = runner.jobProgress
                    let eta = first.flatMap { AskCite.eta(p0: $0.p, p: p, elapsed: ctx.date.timeIntervalSince($0.at)) }
                    Text([L("ask_busy_progress", Int((p * 100).rounded())), eta.map { $0 < 60 ? L("ask_busy_eta_sec", $0) : L("ask_busy_eta_min", ($0 + 59) / 60) }].compactMap { $0 }.joined(separator: " · "))
                        .font(.footnote.monospacedDigit()).foregroundStyle(.secondary)
                }
            }
            Button(L("search_transcript"), systemImage: "magnifyingglass", action: search).buttonStyle(.bordered).accessibilityIdentifier("askBusySearch")
        }
        .onAppear { first = (Date(), runner.jobProgress) }
        .onChange(of: runner.activeJob) { _, _ in first = (Date(), runner.jobProgress) }   // another job: its own rate
    }
}

/// Chinese amounts of a thousand or more written in digits ("八萬二" → "82,000"), for the excerpts of a
/// non-Chinese Ask (Android ChineseAmounts): the small reader translated 八萬 as "eight thousand" and no
/// prompt wording fixed it, whereas digits are simply copied. Spoken shortcuts are read as said:
/// 八萬二 = 82,000, 四千五 = 4,500, 一萬零五 = 10,005. A run starts with a digit (千萬不要, 萬一 are words).
enum ChineseAmounts {
    private static let run = try! NSRegularExpression(pattern: "[0-9]+(?:\\.[0-9]+)?[千萬万億亿]+|[一二兩两三四五六七八九十][零〇一二兩两三四五六七八九十百千萬万億亿]*")

    static func toDigits(_ text: String) -> String {
        let ns = text as NSString
        var out = "", last = 0
        for m in run.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
            let s = ns.substring(with: m.range)
            if let v = value(s), v >= 1000 { out += format(v) } else { out += s }
            last = m.range.location + m.range.length
        }
        return out + ns.substring(from: last)
    }

    static func format(_ v: Int64) -> String {
        var s = String(v), r = ""
        while s.count > 3 { r = "," + s.suffix(3) + r; s.removeLast(3) }
        return s + r
    }

    private static func digit(_ c: Character) -> Int64? {
        switch c { case "零", "〇": return 0; case "一": return 1; case "二", "兩", "两": return 2; case "三": return 3; case "四": return 4
        case "五": return 5; case "六": return 6; case "七": return 7; case "八": return 8; case "九": return 9; default: return nil }
    }
    private static func unit(_ c: Character) -> Int64? {
        switch c { case "十": return 10; case "百": return 100; case "千": return 1000; case "萬", "万": return 10_000; case "億", "亿": return 100_000_000; default: return nil }
    }

    /// The run's value, or nil when it is not a well-formed number.
    static func value(_ s: String) -> Int64? {
        let cs = Array(s)
        guard let f = cs.first else { return nil }
        if f.isASCII, f.isNumber {
            let num = String(cs.prefix { ($0.isASCII && $0.isNumber) || $0 == "." })
            guard var n = Double(num) else { return nil }
            for c in cs.dropFirst(num.count) { guard let u = unit(c) else { return nil }; n *= Double(u) }
            return Int64(n.rounded())
        }
        var total: Int64 = 0, section: Int64 = 0, number: Int64 = -1, lastUnit: Int64 = 0
        for c in cs {
            if let d = digit(c) {
                if number > 0 && d != 0 { return nil }   // 二三: not a number
                if d != 0 { number = d }
                continue
            }
            guard let u = unit(c) else { return nil }
            if u >= 10_000 {
                // 萬 scales what is below it; 億 scales everything so far (一億二千萬 = 1.2 億).
                let g = (u > 10_000 ? total : 0) + section + max(number, 0)
                if g == 0 { return nil }
                total = (u > 10_000 ? 0 : total) + g * u; section = 0
            } else {
                section += (number > 0 ? number : (u == 10 ? 1 : -1)) * u
                if section < 0 { return nil }
            }
            number = -1; lastUnit = u
        }
        if number > 0 {
            // A bare digit right after a unit is the next unit down (八萬二, 四千五, 二十五); after 零 it is ones.
            let afterUnit = cs.count >= 2 && unit(cs[cs.count - 2]) != nil
            section += afterUnit ? number * max(lastUnit / 10, 1) : number
        }
        return total + section
    }
}
