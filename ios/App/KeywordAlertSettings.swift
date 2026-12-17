import SwiftUI
import UserNotifications

/// Settings › Name and keyword alerts (#53): "my name" and the keyword list (both empty = off), how the alerts work, and, when the
/// app may not post notifications, why they then only reach the user on the recording screen (chip + haptic), with a way to the
/// system switch. Saved as typed; a recording in progress watches the new words from its next settled line, so this section
/// stays editable while recording.
struct KeywordAlertsSection: View {
    @ObservedObject private var alerts = KeywordAlerts.shared
    // The field keeps its own text (a trailing space while typing a full name must survive the save).
    @State private var name = KeywordAlerts.shared.config.name
    @State private var draft = ""
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Section {
            TextField(L("alerts_my_name"), text: $name)
                .textInputAutocapitalization(.words).autocorrectionDisabled()
                .accessibilityIdentifier("alerts-name")
                .onChange(of: name) { _, n in
                    var c = alerts.config; c.name = n; alerts.save(c)
                    if !n.trimmingCharacters(in: .whitespaces).isEmpty { askForNotifications() }
                }
            ForEach(alerts.config.keywords, id: \.self) { w in
                HStack {
                    Text(w)
                    Spacer()
                    Button { remove(w) } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }
                        .buttonStyle(.borderless).frame(minWidth: 44, minHeight: 44)
                        .accessibilityLabel(L("alerts_remove", w))
                }
            }
            HStack {
                TextField(L("alerts_add_hint"), text: $draft)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.done)
                    .accessibilityIdentifier("alerts-add-field")
                    .onSubmit(add)
                Button(L("alerts_add"), action: add).buttonStyle(.borderless)
                    .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .accessibilityIdentifier("alerts-add")
            }
        } header: { Text(L("alerts_title")) } footer: {
            VStack(alignment: .leading, spacing: 8) {
                Text(L("alerts_hint"))
                if !alerts.canNotify { noNotifications }
            }
        }
        .task { await alerts.refreshAuthorization() }
        .onChange(of: scenePhase) { _, p in if p == .active { Task { await alerts.refreshAuthorization() } } }   // the user may have just switched notifications on
    }

    /// Why the alerts stop at the recording screen, and the way to fix it.
    private var noNotifications: some View {
        VStack(alignment: .leading, spacing: 6) {
            Label(L("alerts_no_notif"), systemImage: "bell.slash").foregroundStyle(Vox.warning.color)
                .accessibilityIdentifier("alerts-no-notif")
            if alerts.authorization == .notDetermined {
                Button(L("alerts_notif_allow")) { Task { await alerts.requestPermission() } }
            } else {
                Button(L("alerts_notif_settings")) { alerts.openNotificationSettings() }
            }
        }
    }

    private func add() {
        let more = KeywordAlertMatcher.parse(draft)
        guard !more.isEmpty else { return }
        var c = alerts.config
        let have = Set(c.keywords.map { $0.lowercased() })
        c.keywords += more.filter { !have.contains($0.lowercased()) }
        alerts.save(c)
        draft = ""
        askForNotifications()
    }
    private func remove(_ w: String) { var c = alerts.config; c.keywords.removeAll { $0 == w }; alerts.save(c) }

    /// A word was set: the first time, ask for the permission that lets the alerts reach the user outside the recording screen.
    private func askForNotifications() { if alerts.authorization == .notDetermined { Task { await alerts.requestPermission() } } }
}
