import SwiftUI

/// The app's one toast (undo banners, confirmations): first in, first shown; VoiceOver hears it politely.
@MainActor final class Toasts: ObservableObject {
    static let shared = Toasts()
    @Published private(set) var queue = ToastQueue()
    private var handlers: [String: (title: String?, action: () -> Void, expire: () -> Void)] = [:]
    private var timer: Task<Void, Never>?
    private var shown: UUID?

    func push(_ key: String, _ message: String, seconds: Double = 3, actionTitle: String? = nil, action: @escaping () -> Void = {}, onExpire: @escaping () -> Void = {}) {
        handlers[key] = (actionTitle, action, onExpire)
        queue.push(ToastItem(key: key, message: message, seconds: seconds))
        changed()
    }
    func dismiss(_ key: String) { handlers[key] = nil; queue.dismiss(key: key); changed() }
    func actionTitle(_ key: String) -> String? { handlers[key]?.title }
    func act(_ key: String) { let h = handlers[key]; dismiss(key); h?.action() }

    /// A new toast on screen: announced, then timed from now.
    private func changed() {
        guard queue.current?.id != shown else { return }
        shown = queue.current?.id; timer?.cancel()
        guard let t = queue.current else { return }
        UIAccessibility.post(notification: .announcement, argument: NSAttributedString(string: t.message, attributes: [.accessibilitySpeechQueueAnnouncement: true]))
        timer = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(t.seconds * 1_000_000_000))
            guard !Task.isCancelled, let self else { return }
            let expire = self.handlers[t.key]?.expire
            withAnimation { self.dismiss(t.key) }
            expire?()
        }
    }
}

/// Draws the current toast at the bottom of a screen. `blocked`: keys whose button is off for now.
struct ToastHost: View {
    var bottom: CGFloat = 110
    var blocked: Set<String> = []
    @ObservedObject private var toasts = Toasts.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var body: some View {
        ZStack {
            if let t = toasts.queue.current {
                HStack {
                    Vox.hint(t.message); Spacer()
                    if let title = toasts.actionTitle(t.key) {
                        Button(title) { withAnimation { toasts.act(t.key) } }.bold().disabled(blocked.contains(t.key)).frame(minHeight: 44)
                    }
                }
                .padding(.horizontal, Vox.inset).padding(.vertical, 6).frame(minHeight: 44)
                .background(.thinMaterial, in: RoundedRectangle(cornerRadius: Vox.radiusMD))
                .padding(.horizontal, Vox.gutter).padding(.bottom, bottom)
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                .id(t.id)
            }
        }
        .animation(.easeOut(duration: 0.2), value: toasts.queue.current?.id)
    }
}
