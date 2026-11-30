import AirlockSync
import Foundation
import os

@preconcurrency import FirebaseAuth
@preconcurrency import FirebaseFirestore

/// Sealed-history backup to Firestore (F-52, docs/05-FIREBASE-AND-GCP.md §6) — the native twin of `web/src/ai/sync.ts`.
///
/// Guarantees:
/// - Writes **only** the documents of a `SyncBatch` (INV-7): sealed turns, the model's placeholder text and
///   receipt metadata without `outboundText`. There is no method here that takes any other text.
/// - Signs in anonymously (no email, no name) the first time it is needed, and only when the backup is used.
/// - Best-effort: every failure is swallowed after a log line that carries no content (INV-8). The session
///   never waits for it. `firebase/firestore.rules` rejects anything that looks unsealed.
actor FirestoreSync: SealedSync {
    private static let log = Logger(subsystem: "app.airlock", category: "sync")
    private let db = Firestore.firestore()

    private func uid() async -> String? {
        if let user = Auth.auth().currentUser { return user.uid }
        do {
            return try await Auth.auth().signInAnonymously().user.uid
        } catch {
            Self.log.notice("Backup sign-in failed")
            return nil
        }
    }

    private static func value(_ field: SyncField) -> Any {
        switch field {
        case .string(let s): s
        case .int(let n): n
        case .bool(let b): b
        case .date(let d): Timestamp(date: d)
        case .null: NSNull()
        case .strings(let a): a
        case .map(let m): m.mapValues(value)
        }
    }

    private static func data(_ document: [String: SyncField]) -> [String: Any] { document.mapValues(value) }

    func push(_ batch: SyncBatch) async {
        guard let uid = await uid() else { return }
        let user = db.collection("users").document(uid)
        let thread = user.collection("threads").document(batch.threadId)
        do {
            try await user.setData(Self.data(batch.profile), merge: true)
            try await thread.setData(Self.data(batch.thread.document))
        } catch {
            Self.log.notice("Backup of a conversation failed")
            return
        }
        for turn in batch.turns {
            // Turns are immutable: re-sending an existing one is rejected by the rules, which is fine.
            try? await thread.collection("turns").document(turn.id).setData(Self.data(turn.dto.document))
        }
        if let receipt = batch.receipt {
            // Receipts are append-only: the same.
            try? await user.collection("receipts").document(receipt.id).setData(Self.data(receipt.document))
        }
    }

    func deleteThread(_ threadId: String) async {
        guard let uid = await uid() else { return }
        let thread = db.collection("users").document(uid).collection("threads").document(threadId)
        await deleteAll(in: thread.collection("turns"))
        try? await thread.delete()
    }

    /// Deletes everything the rules let the owner delete (weekly stats need the `deleteUserData` function).
    func deleteAll() async {
        // Nothing was ever backed up from this install if nobody is signed in: don't create an account just to delete.
        guard let uid = Auth.auth().currentUser?.uid else { return }
        let user = db.collection("users").document(uid)
        if let threads = try? await user.collection("threads").getDocuments() {
            for thread in threads.documents {
                await deleteAll(in: thread.reference.collection("turns"))
                try? await thread.reference.delete()
            }
        }
        await deleteAll(in: user.collection("receipts"))
        try? await user.delete()
    }

    private func deleteAll(in collection: CollectionReference) async {
        guard let snapshot = try? await collection.getDocuments() else { return }
        for doc in snapshot.documents { try? await doc.reference.delete() }
    }
}

/// Demo mode's stand-in: remembers what would have been backed up, so the flow can be tried and shown with no cloud.
actor DemoSync: SealedSync {
    private(set) var batches: [SyncBatch] = []
    func push(_ batch: SyncBatch) async { batches.append(batch) }
    func deleteThread(_ threadId: String) async { batches.removeAll { $0.threadId == threadId } }
    func deleteAll() async { batches = [] }
}
