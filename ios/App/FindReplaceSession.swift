import Foundation

/// The meeting's title, summary and action items with the marks of a hand-edit: what one Undo of a "find and replace"
/// restores beside the lines (Android SessionTexts).
struct SessionTexts: Equatable {
    var title: String, summary: String, actions: String?
    var titleUserSet: Bool?, summaryUserSet: Bool?, linesUserEdited: Bool?
    init(_ s: Session) {
        title = s.title; summary = s.summary; actions = s.actionsEdited
        titleUserSet = s.titleUserSet; summaryUserSet = s.summaryUserSet; linesUserEdited = s.linesUserEdited
    }
    /// Puts these texts back into `s`, each only where it is still what the step (undone or redone) left: a title or a
    /// summary written since then stays.
    func restore(_ s: inout Session, from left: SessionTexts) {
        if s.title == left.title, title != left.title { s.title = title; s.titleUserSet = titleUserSet }
        let sum = s.summary == left.summary && summary != left.summary, act = s.actionsEdited == left.actions && actions != left.actions
        if sum { s.summary = summary }
        if act { s.actionsEdited = actions }
        if sum || act { s.summaryUserSet = summaryUserSet }
        s.linesUserEdited = linesUserEdited
    }
}

extension FindReplace {
    /// The texts "find and replace" searches: the lines, then the title, the summary and the action items.
    static func sources(_ s: Session) -> [Source] {
        var out = s.lines.enumerated().map { Source(key: Key(field: .transcript, line: $0.offset), text: $0.element.text) }
        out.append(Source(key: Key(field: .title, line: 0), text: s.title))
        if !s.summary.isEmpty { out.append(Source(key: Key(field: .summary, line: 0), text: s.summary)) }
        if let a = s.actionItems { out.append(Source(key: Key(field: .actions, line: 0), text: a)) }
        return out
    }

    /// `s` with `matches` (found in `shown`, the meeting as the screen shows it) replaced; nil: nothing changed. Only
    /// texts change: times, token times, speakers and speaker names stay.
    static func apply(_ s: Session, shown: Session, _ matches: [Match], _ replacement: String, script: ChineseScript) -> (session: Session, count: Int, lines: Bool)? {
        let on = ScreenScript.of(script), off = ScreenScript.of(script == .traditional ? .simplified : .traditional)
        let r = apply(stored: sources(s), shown: sources(shown), matches, replacement,
                      show: { $0 == .transcript ? on.tr($1) : on.gen($1) }, toOther: { off.tr($0) })
        guard !r.texts.isEmpty else { return nil }
        var out = s, lines = false
        for (k, t) in r.texts {
            switch k.field {
            case .transcript: out.lines[k.line].text = t; lines = true
            case .title: out.title = t; out.titleUserSet = true
            case .summary: out.summary = t; out.summaryUserSet = true
            case .actions: out.actionsEdited = t; out.summaryUserSet = true
            }
        }
        if lines { out.linesUserEdited = true }
        return (out, r.count, lines)
    }
}
