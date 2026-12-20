import Foundation

struct GenerationGuardStep: Equatable {
    var eosBoost: Float = 0
    var stop = false
}

/// Pluggable per-token decoding guard (Prime8 brief guard): called after each generated piece with the text
/// written so far, returning the EOS logit boost for the next step or asking to stop immediately.
protocol GenerationGuard {
    func step(_ text: String) -> GenerationGuardStep
    func finish(_ text: String) -> String
}

extension GenerationGuard {
    func finish(_ text: String) -> String { text }
}

/// The KV-keeping session the summarizer drives (Android `ReaderLlm`): one growing
/// conversation, extended by `append` (prefill only) and `generateContinue` (its tokens join the
/// sequence), restarted by `reset`. Not thread-safe: the reader lane serializes every call.
protocol ReaderLlm: AnyObject {
    /// The model's chat template: every turn the reader writes is framed by its pieces.
    var template: ChatTemplate { get }
    /// Ids of the tokens whose piece contains any character of `chars` (to ban them, e.g. title grammar); empty when unknown.
    func idsContaining(_ chars: String) -> Set<Int>
    /// Ids whose text (`decode([id])`: byte pieces above 0x7F read U+FFFD, so they never match) satisfies `pred`; `key` caches
    /// the result per session. Empty when unknown (fakes).
    func idsWhere(_ key: String, _ pred: (String) -> Bool) -> Set<Int>
    /// Token ids of `text` without BOS; `special` parses template pieces (`<|turn>` …).
    func tokenize(_ text: String, special: Bool) -> [Int]
    /// Prefill `tokens` onto the cache. Returns the new sequence length, or -1 on failure.
    func append(_ tokens: [Int]) -> Int
    /// Decode until `stop` (kept in the sequence and at the end of the returned text), end of
    /// generation or `maxTokens`; `onToken` receives streamed pieces.
    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String
    /// Decode with the card's sampler profile, optional banned token ids, and optional per-token guard.
    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, `guard` g: GenerationGuard?, onToken: (String) -> Void) -> String
    var seqLength: Int { get }
    func reset()
    /// Stop the running call from another thread (Stop on a job): it returns early, and so does every later call.
    func cancel()
}

extension ReaderLlm {
    var template: ChatTemplate { ModelCard.default.template }
    func idsContaining(_ chars: String) -> Set<Int> { [] }
    func idsWhere(_ key: String, _ pred: (String) -> Bool) -> Set<Int> { [] }
    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int> = [], `guard` g: GenerationGuard? = nil, onToken: (String) -> Void) -> String {
        generateContinue(maxTokens: maxTokens, stop: stop, temp: sampler.temp, onToken: onToken)
    }
    func cancel() {}
}

/// A model's chat template as literal pieces (Android `ChatTemplate`): what the model's own template
/// renders around a system, user and model turn (thinking off). It comes from the `ModelCard`, so
/// weights with another template (or a fine-tune with an adjusted protocol) need no change in the
/// reader, Ask or the summarizer.
struct ChatTemplate {
    /// Text of the BOS token; the tokenizer does not parse it, so it is mapped to `bosId`.
    let bos: String, bosId: Int
    /// Open a system, user and model turn.
    let system: String, user: String, model: String
    /// Closes a turn (what the model writes at the end of its reply), and what comes before the next turn.
    let end: String, sep: String
    /// Token ids that end a reply: the engine stops on them and they are left out of the kept sequence.
    let stopIds: Set<Int>

    /// Before the system prompt; system → user; user → model; model → next user.
    var p0: String { bos + system }
    var p1: String { end + sep + user }
    var p2: String { end + sep + model }
    var p3: String { end + sep + user }
    /// Opens a conversation that has no system turn.
    var userFirst: String { bos + user }

}

enum AgentState { case starting, listening, reading, restarting, summarizing, done }
enum DropReason { case parse, citation, cap, duplicate }

/// What the agent is doing, for the live Agent panel.
enum AgentEvent {
    case state(AgentState, window: Int = 0, ctxTokens: Int = 0, notes: Int = 0, windowMax: Int = 0, ctxMax: Int = 0)
    case fed(window: Int, what: String, tokens: Int, ms: Int, ctxTokens: Int)
    case turnToken(window: Int, piece: String)
    case turnDone(window: Int, reply: String, kept: Int, ms: Int)
    case noteKept(Note)
    case noteDropped(window: Int, line: String, reason: DropReason)
    case restart(count: Int, ctxBefore: Int, ctxAfter: Int)
    case runStarted(isPrime8: Bool)
    case phase(SummaryPhase, part: Int = 1, totalPartsEst: Int = 1, readerDeferred: Bool = false, prefilledChars: Int = 0, totalChars: Int = 0, prefillTokens: Int = 0)
    case titleReady(String)
    case partReady(part: Int, totalPartsEst: Int, cleanMarkdown: String)
    case streamUpdate(part: Int, settledBlocks: [String], activeTail: String, decodedChars: Int)
    case runCompleted(elapsedMs: Int, partsCount: Int, modelLabel: String, isPrime8: Bool = false)
}

struct ReaderError: Error, CustomStringConvertible { let description: String }
