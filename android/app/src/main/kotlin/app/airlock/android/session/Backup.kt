package app.airlock.android.session

import app.airlock.core.DialPreset
import app.airlock.core.ReceiptDto
import app.airlock.core.Route
import app.airlock.core.SyncBatch
import app.airlock.core.SyncDto
import app.airlock.core.SyncTurn
import java.time.Instant

/**
 * Builds the sealed-history backup of one conversation (port of `AirlockSession.backup` in `web/src/app/session.ts`).
 *
 * Only a user turn that has a [app.airlock.core.SealedText] and an answer with a receipt is included, i.e. a request whose
 * sealed text already went to Gemini, so "On this device, nothing sent" stays true for on-device answers. An answer in which
 * Gemini wrote a real detail it guessed is left out. Everything written comes from the DTO builders in `core/SyncDto.kt`
 * (INV-7); nothing here reads `Turn.User.raw`, restored text or the entity map.
 */
object Backup {
    fun batch(thread: Thread, dial: DialPreset, appVersion: String, now: Long = System.currentTimeMillis()): SyncBatch? {
        val turns = ArrayList<SyncTurn>()
        val receipts = ArrayList<ReceiptDto>()
        var lastRoute = Route.CLOUD_FIRST
        thread.turns.forEachIndexed { i, turn ->
            val answer = thread.turns.getOrNull(i + 1)
            if (turn !is Turn.User || turn.local || turn.sealed == null || answer !is Turn.Assistant || answer.local) return@forEachIndexed
            val o = answer.outcome ?: return@forEachIndexed
            val r = o.receipt ?: return@forEachIndexed
            // A reply in which Gemini wrote a real detail it guessed is not backed up (PR-14): only placeholder text syncs.
            if (o.fidelity.guessedEntities.isNotEmpty()) return@forEachIndexed
            val at = runCatching { Instant.parse(r.createdAt).toEpochMilli() }.getOrDefault(now)
            turns.add(SyncTurn("${i.toString().padStart(3, '0')}-user", SyncDto.userTurn(turn.sealed, o.route, o.modelVersion, r.id, at)))
            turns.add(SyncTurn("${(i + 1).toString().padStart(3, '0')}-assistant", SyncDto.assistantTurn(o.modelText, o.route, o.modelVersion, r.id, at)))
            receipts.add(SyncDto.receipt(r))
            lastRoute = o.route
        }
        if (turns.isEmpty()) return null
        return SyncBatch(thread.id, SyncDto.thread(thread.title, thread.createdAt, now, lastRoute, turns.size), turns, receipts, dial.wire, appVersion)
    }
}
