import AirlockCore
import AirlockSync
import Foundation

/// Sealed-history backup (F-52) — the native port of `backup()` in `web/src/app/session.ts`.
///
/// Guarantees (INV-7): only exchanges whose answer has a receipt are offered (the sealed text already went to
/// Gemini), built from the gate's `SealedText` and the model's placeholder text; on-device answers, pasted
/// answers, raw text, restored text and entity maps are never read here. Never blocks the UI: the push runs in
/// its own task and its failures are ignored.
extension AirlockSession {
    static var appVersion: String {
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        #if os(macOS)
            return "mac-\(version)"
        #else
            return "ios-\(version)"
        #endif
    }

    /// Whether a backup can happen at all on this build (Remote Config `feature_sync`, and a sync service).
    var backupAvailable: Bool { services.sync != nil && services.config.bool("feature_sync") }

    /// The exchanges of a conversation that already went to Gemini.
    static func exchanges(of thread: ChatThread) -> [SyncExchange] {
        var out: [SyncExchange] = []
        for i in thread.turns.indices.dropLast() {
            guard case .user(let user) = thread.turns[i], !user.local, let sealed = user.sealed, case .assistant(let answer) = thread.turns[i + 1],
                !answer.local, answer.pasted == nil, answer.status == .done, let summary = answer.summary, let receipt = summary.receipt
            else { continue }
            out.append(
                SyncExchange(
                    index: i, sealed: sealed, modelText: summary.modelText, route: summary.route, modelVersion: summary.modelVersion, receipt: receipt,
                    guessedRealDetail: !summary.fidelity.guessedEntities.isEmpty))
        }
        return out
    }

    /// Backs up a conversation's sealed turns, if the user left the backup on. Best-effort.
    func backup(_ threadID: String) {
        guard prefs.backup, backupAvailable, let sync = services.sync, let thread = thread(threadID), thread.mode == nil,
            let batch = SyncBuilder.batch(
                threadId: thread.id, title: thread.title, createdAt: thread.createdAt, exchanges: Self.exchanges(of: thread), dial: prefs.dial,
                appVersion: Self.appVersion)
        else { return }
        Task.detached(priority: .utility) { await sync.push(batch) }
    }

    /// Turning the backup off stops new copies. The cloud copy is removed with "Delete everything".
    func setBackup(_ on: Bool) {
        setPrefs { $0.backup = on }
    }
}
