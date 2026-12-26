import Foundation

/// The reader backend: the real mobile engine when built with VOX_REAL_READER (device, or the simulator
/// with LiteRT), the stub otherwise.
enum ReaderFactory {
    /// `dir` holds the reader model files (see ModelStore); nil/missing → stub.
    static func make(dir: String?, model: ReaderModel = Prefs.reader, threads: Int = Prefs.effectiveThreads) -> (llm: ReaderLlm, systemPrompt: String, real: Bool) {
        let fallback = "你是會議記錄助理。"
        #if !VOX_REAL_READER
        return (StubLlm(), fallback, false)
        #else
        guard let dir else { return (StubLlm(), fallback, false) }
        let tok: SpTokenizer, eng: MfaEngine
        do {
            tok = try SpTokenizer(path: dir + "/" + model.tokenizerFile)
            eng = try MfaEngine(dir: dir, ctx: model.maxCtx, threads: threads, weightCache: dir + "/" + ModelStore.weightCache, stopIds: model.template.stopIds, main: model.mainFile)
        } catch {
            FileHandle.standardError.write(Data("primeminutes-reader: load failed, using the stub: \(error)\n".utf8))
            Prefs.reportReadFailure()
            return (StubLlm(), fallback, false)
        }
        StatusLog.add("reader on the CPU")
        // One pass (Prime6, 32k, sliding-window graph): the session only ever extends its cache; parts start with a reset.
        // The one-pass lane only appends; the guard makes any backward edit a full re-prefill instead of a corrupt ring
        // (512 = the Prime6 SWA ring; the split-cache engine also finds its ring at load and always guards it).
        if model.card.mode == .onePass {
            eng.setSwaGuard(512)
            eng.setSwaSnapshots(model.card.onePass?.swaSnapshots ?? model.card.brief?.swaSnapshots ?? 0)
            StatusLog.add("trace one-pass engine, per-token KV \(eng.perTokenKv)")
        } else if model.card.mode == .brief {
            eng.setSwaGuard(512)
            if let swa = model.card.brief?.swaSnapshots, swa > 0 {
                eng.setSwaSnapshots(swa)
            }
        }
        let prompt = (try? String(contentsOfFile: dir + "/system_prompt.txt", encoding: .utf8)) ?? fallback
        return (MfaSession(engine: eng, tok: tok, template: model.template), prompt, true)
        #endif
    }
}
