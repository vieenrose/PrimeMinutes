import UIKit
import UniformTypeIdentifiers

/// PM-18: Share to Prime Minutes from LINE, Voice Memos, Files… Copies the audio or video into the App Group
/// (ShareInbox) and opens the app, which imports it. No confirmation step: the tap on Prime Minutes is the choice.
@objc(ShareViewController)
final class ShareViewController: UIViewController {
    private let spinner = UIActivityIndicatorView(style: .large)
    private let label = UILabel()
    private let done = UIButton(type: .system)
    private var started = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        label.font = .preferredFont(forTextStyle: .headline); label.adjustsFontForContentSizeCategory = true
        label.numberOfLines = 0; label.textAlignment = .center
        label.text = NSLocalizedString("share_ext_saving", comment: "")
        done.setTitle(NSLocalizedString("share_ext_done", comment: ""), for: .normal)
        done.titleLabel?.font = .preferredFont(forTextStyle: .headline); done.isHidden = true
        done.addAction(UIAction { [weak self] _ in self?.finish() }, for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [spinner, label, done])
        stack.axis = .vertical; stack.spacing = 16; stack.alignment = .center
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: view.layoutMarginsGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: view.layoutMarginsGuide.trailingAnchor),
            done.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
        ])
        spinner.startAnimating()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard !started else { return }
        started = true
        Task { await stage() }
    }

    private func stage() async {
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        guard let root = ShareInbox.root else { return show("share_ext_failed") }
        let batch = root.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: batch, withIntermediateDirectories: true)
        var names: [String] = []
        for p in providers {
            guard let type = ShareInbox.mediaType(p.registeredTypeIdentifiers) else { continue }
            if let n = await copy(p, type: type, into: batch, taken: names) { names.append(n) }
        }
        guard !names.isEmpty, (try? ShareInbox.writeManifest(names, in: batch)) != nil else {
            try? FileManager.default.removeItem(at: batch)
            return show("share_ext_failed")
        }
        if openHost() { finish() } else { show("share_ext_saved") }
    }

    /// The provider's file is only there inside the callback: copied there.
    private func copy(_ p: NSItemProvider, type: String, into batch: URL, taken: [String]) async -> String? {
        let suggested = p.suggestedName
        return await withCheckedContinuation { c in
            _ = p.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
                guard let url else { return c.resume(returning: nil) }
                let ext = url.pathExtension.isEmpty ? UTType(type)?.preferredFilenameExtension : url.pathExtension
                var base = suggested ?? url.lastPathComponent
                if (base as NSString).pathExtension.lowercased() != (ext ?? "").lowercased(), let ext { base += "." + ext }
                let name = ShareInbox.unique(ShareInbox.safeName(base), taken: taken)
                c.resume(returning: (try? FileManager.default.copyItem(at: url, to: batch.appendingPathComponent(name))) != nil ? name : nil)
            }
        }
    }

    /// Share extensions have no supported "open the host app" call: the responder chain's UIApplication does it, asked
    /// by selector (`UIApplication.open` is not callable in an extension-API-only build).
    /// When that fails the app still picks the batch up the next time it comes to the front.
    private func openHost() -> Bool {
        typealias Open = @convention(c) (AnyObject, Selector, NSURL, NSDictionary, AnyObject?) -> Void
        let open = NSSelectorFromString("openURL:options:completionHandler:")
        var r: UIResponder? = self
        while let cur = r {
            if cur.responds(to: open), let imp = cur.method(for: open) {
                unsafeBitCast(imp, to: Open.self)(cur, open, ShareInbox.importURL as NSURL, [:] as NSDictionary, nil)
                return true
            }
            r = cur.next
        }
        return false
    }

    private func show(_ key: String) {
        spinner.stopAnimating()
        label.text = NSLocalizedString(key, comment: "")
        done.isHidden = false
        UIAccessibility.post(notification: .announcement, argument: label.text)
    }

    private func finish() { extensionContext?.completeRequest(returningItems: nil) }
}
