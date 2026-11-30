package app.airlock.core

import java.util.Date

// Documents for sealed-history backup (port of web/src/app/syncDto.ts, docs/05 §6.1). Pure Kotlin: no Firebase types, so tests
// can check exactly what would be written. INV-7: every field comes from SealedText, the model's placeholder text, or receipt
// metadata. There is deliberately no function here that accepts raw text, restored text, an entity map or the local
// `outboundText`: the only text-bearing inputs are a SealedText and the model's own output before it is restored.

/** One backed-up conversation. The title is made on the device from the sealed first message. */
data class ThreadDto(val createdAt: Long, val updatedAt: Long, val title: String, val lastRoute: String, val turnCount: Int) {
    fun fields(): Map<String, Any?> = linkedMapOf(
        "createdAt" to Date(createdAt), "updatedAt" to Date(updatedAt), "title" to title, "lastRoute" to lastRoute, "turnCount" to turnCount,
    )
}

/** One backed-up turn: placeholders only. `legend` is the rendered legend exactly as sent (user turns only). */
data class TurnDto(
    val createdAt: Long, val role: String, val sealedText: String, val legend: String?, val route: String, val modelVersion: String, val receiptId: String?,
) {
    fun fields(): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>("createdAt" to Date(createdAt), "role" to role, "sealedText" to sealedText)
        if (legend != null) m["legend"] = legend
        m["route"] = route
        m["modelVersion"] = modelVersion
        m["receiptId"] = receiptId
        return m
    }
}

/** A receipt as hashed on the device, WITHOUT `outboundText` (the exact sealed text stays local; the hash proves it). */
data class ReceiptDto(
    val id: String, val seq: Int, val createdAt: String, val threadId: String, val route: String, val modelVersion: String, val outboundSha256: String,
    val outboundChars: Int, val counts: Map<String, Int>, val gatePassed: Boolean, val gateChecks: List<String>, val armor: String,
    val latencyMs: Map<String, Long>, val prevHash: String, val hash: String,
) {
    fun fields(): Map<String, Any?> = linkedMapOf(
        "id" to id, "seq" to seq, "createdAt" to createdAt, "threadId" to threadId, "route" to route, "modelVersion" to modelVersion,
        "outboundSha256" to outboundSha256, "outboundChars" to outboundChars, "counts" to counts,
        "gate" to linkedMapOf("passed" to gatePassed, "checks" to gateChecks), "armor" to armor, "latencyMs" to latencyMs,
        "prevHash" to prevHash, "hash" to hash,
    )
}

/** Builders for the three document shapes. */
object SyncDto {
    fun thread(title: String, createdAt: Long, updatedAt: Long, lastRoute: Route, turnCount: Int) =
        ThreadDto(createdAt, updatedAt, title.take(80), lastRoute.wire, turnCount)

    fun userTurn(sealed: SealedText, route: Route, modelVersion: String, receiptId: String?, at: Long): TurnDto {
        val legend = sealed.renderedLegend()
        return TurnDto(at, "user", sealed.value, legend.ifEmpty { null }, route.wire, modelVersion, receiptId)
    }

    /** The model's own output as it arrived: placeholders, before restore (`AnswerOutcome.modelText`). */
    fun assistantTurn(modelText: String, route: Route, modelVersion: String, receiptId: String?, at: Long) =
        TurnDto(at, "assistant", modelText, null, route.wire, modelVersion, receiptId)

    fun receipt(r: Receipt) = ReceiptDto(
        r.id, r.seq, r.createdAt, r.threadId, r.route.wire, r.modelVersion, r.outboundSha256, r.outboundChars, r.counts.toMap(), r.gatePassed,
        r.gateChecks.toList(), r.armor.wire, r.latencyMs.toMap(), r.prevHash, r.hash,
    )
}

/** What one backup writes: a thread, its turns (deterministic ids such as `003-user`, so a retry never duplicates one) and their receipts. */
data class SyncBatch(
    val threadId: String,
    val thread: ThreadDto,
    val turns: List<SyncTurn>,
    /** One per synced answer (the web sends only the newest; a turn made while backup was off would otherwise point at a missing receipt). */
    val receipts: List<ReceiptDto>,
    val dial: String,
    val appVersion: String,
)

data class SyncTurn(val id: String, val dto: TurnDto)

/** Anything that can back up sealed history (Firestore on a phone; nothing in tests). Every call may fail: callers treat it as best effort. */
interface SealedSync {
    suspend fun push(batch: SyncBatch)
    suspend fun deleteThread(threadId: String)
    suspend fun deleteAll()
}
