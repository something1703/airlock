package app.airlock.android.sync

import app.airlock.core.SealedSync
import app.airlock.core.SyncBatch

/**
 * Demo and test backup: keeps the batches in memory and uploads nothing (the app runs without Firebase config, tests need no
 * network). The batches are exactly what [FirestoreSync] would write, so the same checks apply to them.
 */
class MemorySync : SealedSync {
    private val _batches = ArrayList<SyncBatch>()
    private val _deletedThreads = ArrayList<String>()
    var wipes = 0
        private set
    val batches: List<SyncBatch> get() = synchronized(this) { _batches.toList() }
    val deletedThreads: List<String> get() = synchronized(this) { _deletedThreads.toList() }

    override suspend fun push(batch: SyncBatch) = synchronized(this) { _batches.add(batch); Unit }
    override suspend fun deleteThread(threadId: String) = synchronized(this) { _deletedThreads.add(threadId); Unit }
    override suspend fun deleteAll() = synchronized(this) { wipes++; _batches.clear() }
}
