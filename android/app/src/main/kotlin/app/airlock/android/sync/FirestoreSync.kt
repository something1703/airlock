package app.airlock.android.sync

import app.airlock.core.SealedSync
import app.airlock.core.SyncBatch
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sealed-history backup to Firestore (port of `web/src/ai/sync.ts`; docs/05 §6, rules in `firebase/firestore.rules`).
 * Writes ONLY what a [SyncBatch] holds, and a batch can only be built from the DTOs in `core/SyncDto.kt` (INV-7).
 * Signs in anonymously the first time something is backed up (never merely because the app started); deleting only uses an
 * existing sign-in, since a user who was never signed in has nothing in the cloud. Every method may throw: the session
 * treats backup as best effort and never waits for it.
 */
class FirestoreSync(app: FirebaseApp) : SealedSync {
    private val db = FirebaseFirestore.getInstance(app)
    private val auth = FirebaseAuth.getInstance(app)

    private suspend fun uid(signIn: Boolean): String? {
        auth.currentUser?.let { return it.uid }
        if (!signIn) return null
        return withTimeoutOrNull(SIGN_IN_MS) { auth.signInAnonymously().await().user?.uid }
    }

    override suspend fun push(batch: SyncBatch) {
        val uid = uid(signIn = true) ?: return
        val user = db.document("users/$uid")
        user.set(mapOf("dial" to batch.dial, "appVersion" to batch.appVersion), SetOptions.merge()).await()
        val thread = user.collection("threads").document(batch.threadId)
        thread.set(batch.thread.fields()).await()
        for (t in batch.turns) {
            // Turns are immutable: re-sending an existing one is rejected by the rules, which is fine.
            runCatching { thread.collection("turns").document(t.id).set(t.dto.fields()).await() }
        }
        for (r in batch.receipts) runCatching { user.collection("receipts").document(r.id).set(r.fields()).await() }
    }

    override suspend fun deleteThread(threadId: String) {
        val uid = uid(signIn = false) ?: return
        deleteThreadDoc(db.document("users/$uid/threads/$threadId"))
    }

    /** Everything the rules let the owner delete (the weekly stats need the `deleteUserData` function). */
    override suspend fun deleteAll() {
        val uid = uid(signIn = false) ?: return
        val user = db.document("users/$uid")
        for (t in user.collection("threads").get().await().documents) deleteThreadDoc(t.reference)
        for (r in user.collection("receipts").get().await().documents) r.reference.delete().await()
        user.delete().await()
    }

    private suspend fun deleteThreadDoc(thread: DocumentReference) {
        for (turn in thread.collection("turns").get().await().documents) turn.reference.delete().await()
        thread.delete().await()
    }

    private companion object {
        const val SIGN_IN_MS = 10_000L
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { t ->
        if (!c.isActive) return@addOnCompleteListener
        if (t.isSuccessful) c.resume(t.result) else c.resumeWithException(t.exception ?: IllegalStateException("task failed"))
    }
}
