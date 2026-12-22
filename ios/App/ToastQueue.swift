import Foundation

struct ToastItem: Equatable, Identifiable {
    var id = UUID()
    /// Toasts of one kind never stack.
    var key: String
    var message: String
    var seconds = 3.0
}

/// One toast on screen at a time, the others wait in arrival order.
struct ToastQueue {
    private(set) var current: ToastItem?
    private(set) var waiting: [ToastItem] = []
    /// A toast of a kind already shown or waiting takes its place.
    mutating func push(_ t: ToastItem) {
        if current?.key == t.key { current = t }
        else if let i = waiting.firstIndex(where: { $0.key == t.key }) { waiting[i] = t }
        else if current == nil { current = t }
        else { waiting.append(t) }
    }
    mutating func dismiss(key: String) {
        waiting.removeAll { $0.key == key }
        if current?.key == key { current = waiting.isEmpty ? nil : waiting.removeFirst() }
    }
}
