// All app state and actions, independent of Android and Compose (port of web/src/app/session.ts). The UI collects
// `state` and calls these methods; nothing here touches a view.
package app.airlock.android.session

import app.airlock.android.BuildConfig
import app.airlock.android.engines.DownloadEvent
import app.airlock.android.store.StoredOutcome
import app.airlock.android.store.StoredSealed
import app.airlock.android.store.StoredTurn
import app.airlock.android.store.TaskDto
import app.airlock.android.store.ThreadRecord
import app.airlock.android.store.routeOf
import app.airlock.core.Js
import app.airlock.core.ReviewReason
import app.airlock.core.ANALYSIS_OPTIONS
import app.airlock.core.Action
import app.airlock.core.AnswerEvent
import app.airlock.core.AnswerOutcome
import app.airlock.core.FidelityReport
import app.airlock.core.LocalAnswer
import app.airlock.core.RestoreResult
import app.airlock.core.Route
import app.airlock.core.AnswerRequest
import app.airlock.core.Answers
import app.airlock.core.ChainVerification
import app.airlock.core.EgressGate
import app.airlock.core.EngineError
import app.airlock.core.EngineErrorCode
import app.airlock.core.EntityMap
import app.airlock.core.GateBlocked
import app.airlock.core.GateHit
import app.airlock.core.Infer
import app.airlock.core.InferResult
import app.airlock.core.Inference
import app.airlock.core.LedgerStats
import app.airlock.core.PhoneAvailability
import app.airlock.core.PhonePrompt
import app.airlock.core.PlaceholderId
import app.airlock.core.PrivacyCategory
import app.airlock.core.Proof
import app.airlock.core.ProofDeps
import app.airlock.core.ProofMode
import app.airlock.core.ProofResult
import app.airlock.core.ProofStage
import app.airlock.core.Receipt
import app.airlock.core.ReceiptLedger
import app.airlock.core.RedTeam
import app.airlock.core.RestoreContext
import app.airlock.core.RestoredSegment
import app.airlock.core.Restorer
import app.airlock.core.Risk
import app.airlock.core.SealDraft
import app.airlock.core.SealPipeline
import app.airlock.core.RulesPreview
import app.airlock.core.SealProgress
import app.airlock.core.SealResult
import app.airlock.core.SealSettings
import app.airlock.core.SealedHistory
import app.airlock.core.SealedText
import app.airlock.core.SealedTurn
import app.airlock.core.TaskKind
import app.airlock.core.CalendarData
import app.airlock.core.ConsentBroker
import app.airlock.core.ConsentDecision
import app.airlock.core.ToolActivity
import app.airlock.core.ToolContext
import app.airlock.core.ToolName
import app.airlock.core.ToolSetup
import app.airlock.core.ToolStatus
import app.airlock.core.Tools
import app.airlock.android.store.StoredCalendar
import app.airlock.android.store.StoredTool
import kotlinx.coroutines.CompletableDeferred
import app.airlock.core.UserOverride
import app.airlock.core.VaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.UUID

enum class Screen { ONBOARDING, ASK, REVIEW, THREAD, PROOF, LEDGER, VAULT, SETTINGS, EVIDENCE }

/** One conversation turn. User turns keep what was written locally; only `sealed` can ever be sent again. */
sealed interface Turn {
    data class User(
        /** What the user wrote — shown locally only. */
        val raw: String,
        /** The sealed text as it left (for display). */
        val display: String,
        /** Gate-checked sealed text for follow-up history; null if a reloaded turn no longer passes the gate. */
        val sealed: SealedText?,
        val stored: StoredSealed,
        /** FX-02: answered on the device from this raw text. There is no sealed version (`sealed` is null) and nothing was sent. */
        val local: Boolean = false,
    ) : Turn

    data class Assistant(
        val task: TaskKind,
        val status: Status,
        val text: String,
        val segments: List<RestoredSegment>,
        val outcome: AnswerOutcome?,
        val error: EngineErrorCode?,
        /** FX-02: written by the on-device model from the raw message, so it may hold real names; never sent or backed up. */
        val local: Boolean = false,
        /** F-27: the text the user pasted (placeholders) before it was restored on this device. Null for model answers. */
        val pasted: String? = null,
        /** Private tool calls made for this answer. */
        val tools: List<ToolActivity> = emptyList(),
    ) : Turn

    enum class Status { STREAMING, DONE, ERROR }
}

data class Thread(
    val id: String, val title: String, val task: TaskKind, val entities: EntityMap, val turns: List<Turn>, val createdAt: Long,
    /** F-27: the user copied the sealed text to use elsewhere; answers are pasted back and restored here. Nothing was sent. */
    val scrub: Boolean = false,
) {
    val busy: Boolean get() = turns.any { it is Turn.Assistant && it.status == Turn.Status.STREAMING }
}

data class Review(
    val raw: String,
    val task: TaskKind,
    val threadId: String?,
    val progress: SealProgress?,
    /** FX-02: Vault and rule hits, known before the model starts (local only). */
    val found: RulesPreview?,
    val result: SealResult?,
    val overrides: Map<PlaceholderId, UserOverride>,
    val accepted: List<Risk>,
    val dismissed: Set<Int>,
    val blocked: List<GateHit>?,
    /** The on-device read failed outright; nothing was sent. */
    val failed: Boolean,
    /** `System.nanoTime()` when sealing started (elapsed timer). */
    val startedAtNanos: Long,
    /** FX-07: in rules-only mode the user ticked "I've read this and it's safe to send". */
    val acknowledged: Boolean = false,
) {
    /** Rules only (no on-device model): rules can't find names, so sending waits for the user's confirmation (FX-07). */
    val rulesOnly: Boolean get() = result?.reasons?.any { it is ReviewReason.PhoneUnavailable } == true
    val needsAck: Boolean get() = rulesOnly && !acknowledged
}

/** What the UI shows about the imported calendar (never its contents). */
data class CalendarInfo(val events: Int, val skipped: Int, val importedAt: Long, val sample: Boolean)

/** A tool call waiting for the user's decision (shown as a consent card in its conversation). */
data class PendingConsent(val id: String, val threadId: String, val tool: ToolName, val title: String, val shares: String)

/**
 * Proof mode ("Is this a scam?"). Memory only: the raw message, red flags and Gemini's grounded findings are never
 * written to storage or backed up.
 */
data class ProofState(
    val raw: String,
    val stage: ProofStage,
    /** `System.nanoTime()` when the check started (elapsed timer). */
    val startedAtNanos: Long,
    val result: ProofResult?,
    /** The check failed outright; nothing private was sent. */
    val failed: Boolean = false,
)

/** F-25: "What could Gemini still guess?" for one conversation (memory only). */
sealed interface GuessState {
    data object Asking : GuessState
    data class Done(val items: List<Inference>, val unreadable: Boolean, val receiptId: String) : GuessState
    /** A code, never a message (INV-8). */
    data class Failed(val error: EngineErrorCode) : GuessState
}

data class State(
    val screen: Screen,
    val prefs: Prefs,
    /** Null while checking. */
    val availability: PhoneAvailability?,
    val downloadProgress: Float?,
    val downloading: Boolean,
    /** The last Gemini Nano download didn't finish (shown with a Retry button). */
    val downloadFailed: Boolean,
    val vault: List<VaultEntry>,
    val threads: List<Thread>,
    val currentThreadId: String?,
    val review: Review?,
    val chain: ChainVerification?,
    val receipts: List<Receipt>,
    /** Ask's text box (also filled from the Android share sheet). */
    val draft: String,
    val draftFromShare: Boolean,
    val loaded: Boolean,
    /** F-25 results by conversation id. */
    val guesses: Map<String, GuessState> = emptyMap(),
    val proof: ProofState? = null,
    val calendar: CalendarInfo? = null,
    val consents: List<PendingConsent> = emptyList(),
)

class AirlockSession(val services: Services, private val scope: CoroutineScope) {
    private val initialPrefs = services.prefs.load() ?: Prefs(dial = services.config.dialDefault)
    private val _state = MutableStateFlow(
        State(
            screen = if (initialPrefs.onboarded) Screen.ASK else Screen.ONBOARDING, prefs = initialPrefs, availability = null, downloadProgress = null,
            downloading = false, downloadFailed = false, vault = emptyList(), threads = emptyList(), currentThreadId = null, review = null, chain = null, receipts = emptyList(),
            draft = "", draftFromShare = false, loaded = false,
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()
    val current: State get() = _state.value

    var ledger: ReceiptLedger = newLedger(emptyList())
        private set

    private fun newLedger(receipts: List<Receipt>) = ReceiptLedger(receipts) { r -> services.stores.saveReceipt(r) }

    /** Runs a long action (seal, send, download) in the session's scope, so leaving a screen doesn't cancel it. */
    fun run(block: suspend AirlockSession.() -> Unit) = scope.launch { block() }

    private fun set(f: (State) -> State) = _state.update(f)
    private fun setReview(f: (Review) -> Review) = set { s -> s.review?.let { s.copy(review = f(it)) } ?: s }
    private fun setThread(id: String, f: (Thread) -> Thread) = set { s -> s.copy(threads = s.threads.map { if (it.id == id) f(it) else it }) }

    suspend fun load() {
        val vault = services.stores.loadVault()
        ledger = newLedger(services.stores.receipts())
        val threads = loadThreads(vault)
        set { it.copy(vault = vault, threads = threads, receipts = ledger.receipts, loaded = true) }
        runCatching { services.stores.loadCalendar() }.getOrNull()?.let { setCalendar(it.data, it.sample) }
        services.stores.purgeCaptures(services.config.rawPurgeDays)
        refreshAvailability()
    }

    suspend fun refreshAvailability() {
        val a = try {
            services.availability()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PhoneAvailability.UNAVAILABLE
        }
        set { it.copy(availability = a) }
    }

    /**
     * "Download on-device model" (also "Retry" and "Show progress" when the system is already downloading): starts or
     * joins Gemini Nano's download and tracks progress. Must follow a user action. A failed or abandoned download sets
     * `downloadFailed` unless the model turned out to be ready anyway.
     */
    suspend fun enableOnDevice() {
        val download = services.download ?: return
        if (current.downloading) return
        set { it.copy(downloading = true, downloadProgress = null, downloadFailed = false) }
        var failed = false
        try {
            download().collect { ev ->
                when (ev) {
                    is DownloadEvent.Progress -> set { it.copy(downloadProgress = ev.fraction) }
                    DownloadEvent.Failed -> failed = true
                    DownloadEvent.Done -> {}
                }
            }
        } catch (e: CancellationException) {
            set { it.copy(downloading = false, downloadProgress = null) }
            throw e
        } catch (_: Exception) {
            failed = true
        }
        set { it.copy(downloading = false, downloadProgress = null) }
        refreshAvailability()
        val ready = current.availability == PhoneAvailability.AVAILABLE
        if (!ready && (failed || current.availability != PhoneAvailability.DOWNLOADING)) set { it.copy(downloadFailed = true) }
    }

    fun go(screen: Screen) = set { it.copy(screen = screen) }
    fun openThread(id: String) = set { it.copy(currentThreadId = id, screen = Screen.THREAD) }

    fun setPrefs(f: (Prefs) -> Prefs) {
        val p = f(current.prefs)
        runCatching { services.prefs.save(p) }
        set { it.copy(prefs = p) }
    }

    fun finishOnboarding() {
        setPrefs { it.copy(onboarded = true) }
        go(Screen.ASK)
    }

    fun setDraft(text: String, fromShare: Boolean = false) = set { it.copy(draft = text, draftFromShare = fromShare && text.isNotEmpty()) }

    /** Text shared from another app lands in Ask's box; nothing is read until the user taps Seal. */
    fun receiveShared(text: String) {
        setDraft(text, fromShare = true)
        if (current.prefs.onboarded) set { it.copy(screen = Screen.ASK, review = null) }
    }

    // MARK: Vault
    fun saveVault(vault: List<VaultEntry>) {
        services.stores.saveVault(vault)
        set { it.copy(vault = vault) }
    }

    // MARK: Private tools

    private var calendarData: CalendarData? = null
    private val consentWaiters = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<ConsentDecision>>()

    private fun setCalendar(data: CalendarData?, sample: Boolean) {
        calendarData = data
        set { it.copy(calendar = data?.let { d -> CalendarInfo(d.events.size, d.skipped, d.importedAt, sample) }) }
    }

    /**
     * Imports an .ics file's text. Parsed here; only busy times are kept (titles, places and people are never read) and
     * stored encrypted on this phone. Nothing is uploaded. Returns false if no events were found.
     */
    fun importCalendar(icsText: String, sample: Boolean = false): Boolean {
        val data = Tools.parseIcs(icsText)
        if (data.events.isEmpty()) return false
        runCatching { services.stores.saveCalendar(StoredCalendar(data, sample)) }
        setCalendar(data, sample)
        return true
    }

    /** Loads the built-in fictional calendar (for trying "Propose a meeting time"). */
    fun useSampleCalendar(): Boolean = importCalendar(SampleCalendar.ics(System.currentTimeMillis(), java.time.ZoneId.systemDefault().id), sample = true)

    fun removeCalendar() {
        runCatching { services.stores.deleteCalendar() }
        setCalendar(null, false)
    }

    /** The consent card's buttons. "Always" also skips the card for this tool from now on. */
    fun answerConsent(id: String, decision: ConsentDecision, always: Boolean = false) {
        val pending = current.consents.firstOrNull { it.id == id }
        if (always && pending != null && decision == ConsentDecision.ALLOW) setPrefs { it.copy(toolsAlwaysAllow = it.toolsAlwaysAllow + pending.tool) }
        set { s -> s.copy(consents = s.consents.filter { it.id != id }) }
        consentWaiters.remove(id)?.complete(decision)
    }

    fun resetAlwaysAllow() = setPrefs { it.copy(toolsAlwaysAllow = emptySet()) }

    /** Shows a consent card in the conversation and waits for the user's choice. A cancelled answer takes its card away. */
    private fun consentBroker(threadId: String) = ConsentBroker { req ->
        val id = "$threadId:${req.id}:${UUID.randomUUID().toString().take(8)}"
        val waiter = CompletableDeferred<ConsentDecision>()
        consentWaiters[id] = waiter
        set { it.copy(consents = it.consents + PendingConsent(id, threadId, req.tool, req.title, req.shares)) }
        try {
            waiter.await()
        } finally {
            consentWaiters.remove(id)
            set { s -> s.copy(consents = s.consents.filter { it.id != id }) }
        }
    }

    /** Pending cards of a conversation are declined when its answer ends or the conversation goes away. */
    private fun dropConsents(threadId: String) {
        for (c in current.consents.filter { it.threadId == threadId }) answerConsent(c.id, ConsentDecision.DENY)
    }

    /** Tools for an answer: dates and roles always; free time only with an imported calendar and the flag on. Never offline. */
    private fun toolSetup(threadId: String, entities: EntityMap): ToolSetup? {
        if (!services.online()) return null
        val cal = calendarData
        val tools = if (cal != null && services.config.calendarToolEnabled) Tools.ALL else listOf(Tools.DateContextTool, Tools.EntityRoleTool)
        return ToolSetup(
            tools, ToolContext(System.currentTimeMillis(), java.time.ZoneId.systemDefault().id, entities, cal), EgressGate(services.patterns, current.vault),
            consentBroker(threadId), services.config.toolMaxRounds, current.prefs.toolsAlwaysAllow,
        )
    }

    // MARK: Seal
    private fun sealSettings(): SealSettings {
        val c = services.config
        return SealSettings(dial = current.prefs.dial, chunkTokens = c.detectChunkTokens, today = Instant.now(), redTeamEnabled = c.redTeamEnabled, redTeamRounds = c.redTeamRounds, detectPromptId = c.detectPromptId)
    }

    private fun pipeline(): SealPipeline = SealPipeline(services.engines.phone, services.patterns, current.vault, services.prompts, sealSettings())

    /** Whether a request would be answered on the device with no seal and no Review (FX-02). For the Ask button's label. */
    fun staysOnDevice(task: TaskKind, raw: String): Boolean =
        LocalAnswer.runsOnDevice(task, current.prefs.preference, current.availability, raw.trim().length)

    /**
     * Ask and follow-up entry point. A quick task (or "This device only") with the on-device model available is answered right
     * here from the raw message: nothing leaves, so there is nothing to review. If that fails for any reason, or the request
     * needs the cloud, the normal seal → Review → gate flow runs.
     */
    suspend fun submit(raw: String, task: TaskKind, threadId: String? = null) {
        val text = raw.trim()
        if (text.isEmpty()) return
        if (staysOnDevice(task, text) && askOnDevice(text, task, threadId)) return
        startReview(text, task, threadId)
    }

    /**
     * Answers from the raw message with the phone-only engine (INV-3). The turns are `local`: no sealed version, never in the
     * history sent to Gemini, no receipt, never backed up (INV-1, INV-7). Returns false, leaving no trace in the thread, when the
     * on-device answer fails, so the caller can run the normal flow.
     */
    private suspend fun askOnDevice(raw: String, task: TaskKind, threadId: String?): Boolean {
        val existing = threadId?.let { id -> current.threads.firstOrNull { it.id == id } }
        val id = existing?.id ?: UUID.randomUUID().toString()
        val earlier = ArrayList<LocalAnswer.Exchange>()
        existing?.turns?.let { ts ->
            for (i in 0 until ts.size - 1) {
                val u = ts[i]
                val a = ts[i + 1]
                if (u is Turn.User && u.local && a is Turn.Assistant && a.local && a.status == Turn.Status.DONE && a.outcome != null) earlier.add(LocalAnswer.Exchange(u.raw, a.outcome.modelText))
            }
        }
        val stored = StoredSealed("", emptyList(), emptyList(), emptyList(), local = true)
        val turns = listOf<Turn>(
            Turn.User(raw, "", null, stored, local = true),
            Turn.Assistant(task, Turn.Status.STREAMING, "", emptyList(), null, null, local = true),
        )
        val previousScreen = current.screen
        val previousThread = current.currentThreadId
        if (existing != null) setThread(id) { it.copy(turns = it.turns + turns) }
        else set { it.copy(threads = listOf(Thread(id, localTitle(task), task, EntityMap(), turns, System.currentTimeMillis())) + it.threads) }
        set { it.copy(currentThreadId = id, screen = Screen.THREAD) }
        val result = try {
            LocalAnswer.run(services.engines.phone, services.prompts, task, raw, earlier)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Leave no trace: the normal flow starts from the same text.
            if (existing != null) setThread(id) { it.copy(turns = it.turns.dropLast(2)) }
            else set { s -> s.copy(threads = s.threads.filter { it.id != id }) }
            set { it.copy(currentThreadId = previousThread, screen = previousScreen) }
            return false
        }
        val segments = listOf<RestoredSegment>(RestoredSegment.Text(result.text))
        val outcome = AnswerOutcome(
            result.text, RestoreResult(result.text, segments, emptyList(), emptyList(), 0), FidelityReport(emptyList(), emptyList()), Route.PHONE_ONLY,
            result.modelVersion, true, false, result.latencyMs, null,
        )
        setThread(id) { t ->
            val last = t.turns.lastOrNull()
            if (last is Turn.Assistant) t.copy(turns = t.turns.dropLast(1) + last.copy(status = Turn.Status.DONE, text = result.text, segments = segments, outcome = outcome)) else t
        }
        runCatching { services.stores.saveCapture(raw, if (existing != null) "followUp" else "paste", id) }
        runCatching { services.stores.saveEntities(id, existing?.entities ?: EntityMap()) }
        persistThread(id)
        return true
    }

    /** Ask → Review: detection, policy, sealing and red-team, all on the device. Suspends until the red-team is done. */
    suspend fun startReview(raw: String, task: TaskKind, threadId: String? = null) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val source = if (threadId != null) "followUp" else if (current.draftFromShare) "share" else "paste"
        set {
            it.copy(
                screen = Screen.REVIEW,
                review = Review(text, task, threadId, null, null, null, emptyMap(), emptyList(), emptySet(), null, false, System.nanoTime()),
            )
        }
        runCatching { services.stores.saveCapture(text, source, threadId) }
        val existing = threadId?.let { id -> current.threads.firstOrNull { it.id == id }?.entities }
        val staged = try {
            pipeline().runStaged(scope, text, existing ?: EntityMap(), emptyMap()) { p ->
                setReview { r ->
                    when (p) {
                        is SealProgress.RulesReady -> r.copy(found = p.preview)
                        // FX-02: Review opens with the rules-only draft; it is read-only until the model's result replaces it.
                        is SealProgress.RulesDraft -> r.copy(result = p.result, accepted = emptyList())
                        else -> r.copy(progress = p)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            setReview { it.copy(failed = true) }
            return
        }
        val result = staged.result
        setReview { it.copy(result = result, accepted = result.acceptedRisks) }
        val later = staged.later ?: return
        // The red-team finishes while the user reads the draft (cards in Balanced, rewrites in Strict). Their chip edits are
        // re-applied on top.
        val full = try {
            later.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.copy(redTeamPending = false, redTeamUnavailable = true)
        }
        val r = current.review
        if (r?.result == null || r.result.normalised != result.normalised) return
        // Keep anything the user marked with "Protect this" meanwhile: the late result still has the first merge.
        setReview { cur ->
            val now = cur.result ?: return@setReview cur
            // Include the rewrites Strict applied (acceptedRisks), alongside anything the user accepted meanwhile.
            val accepted = cur.accepted + full.acceptedRisks.filter { x -> cur.accepted.none { it.id == x.id } }
            cur.copy(result = pipeline().reseal(full.copy(merge = now.merge, candidates = now.candidates), cur.overrides, accepted), accepted = accepted)
        }
    }

    private var warmed = false

    /** Loads Gemini Nano ahead of the first seal (once per process; no user text involved). */
    fun warmUp() {
        if (warmed || current.availability != PhoneAvailability.AVAILABLE || services.mode != AppMode.LIVE) return
        val w = services.warmUp ?: return
        warmed = true
        scope.launch { runCatching { w() } }
    }

    private fun reseal(overrides: Map<PlaceholderId, UserOverride>, accepted: List<Risk>) {
        val r = current.review ?: return
        val res = r.result ?: return
        val next = pipeline().reseal(res, overrides, accepted)
        setReview { it.copy(result = next, overrides = overrides, accepted = accepted, blocked = null) }
    }

    /** Chip/list toggle: send as written ↔ protect. Vault entries need the explicit "reveal this time" flag. */
    fun toggleEntity(id: PlaceholderId) {
        val r = current.review ?: return
        if (r.result?.modelPending == true) return
        val e = r.result?.draft?.entities?.get(id) ?: return
        if (e.category == PrivacyCategory.SECRET) return
        val overrides = HashMap(r.overrides)
        overrides[id] = if (e.action is Action.Keep) UserOverride(Action.Placeholder, false) else UserOverride(Action.Keep, e.vaultEntryId != null)
        reseal(overrides, r.accepted)
    }

    /**
     * "Protect this": mark a phrase the detectors missed; every word-bounded occurrence becomes a placeholder that is
     * restored in the answer. No model call. Returns false when the phrase is blank or isn't in the text.
     */
    fun protect(phrase: String, category: PrivacyCategory): Boolean {
        val r = current.review ?: return false
        val before = r.result ?: return false
        if (before.modelPending) return false
        if (category == PrivacyCategory.QUASI) return false
        val out = pipeline().protect(before, phrase, category, r.overrides, r.accepted)
        if (out.result === before) return false
        setReview { it.copy(result = out.result, overrides = out.overrides, blocked = null) }
        return true
    }

    fun acceptRisk(risk: Risk) {
        val r = current.review ?: return
        reseal(r.overrides, r.accepted.filter { it.id != risk.id } + risk)
    }

    /** Undo a red-team rewrite Airlock applied by default (FX-07): the original wording goes back and the card is not shown again. */
    fun undoRisk(risk: Risk) {
        val r = current.review ?: return
        setReview { it.copy(dismissed = it.dismissed + risk.id) }
        reseal(r.overrides, r.accepted.filter { it.id != risk.id })
    }

    fun dismissRisk(risk: Risk) = setReview { it.copy(dismissed = it.dismissed + risk.id) }

    /** The rules-only confirmation on Review (FX-07). */
    fun acknowledgeRulesOnly(read: Boolean) = setReview { it.copy(acknowledged = read) }

    fun pendingRisks(r: Review? = current.review): List<Risk> {
        val res = r?.result ?: return emptyList()
        val accepted = r.accepted.mapTo(HashSet()) { it.id }
        return res.risks.filter { it.id !in accepted && it.id !in r.dismissed }
    }

    fun setReviewTask(task: TaskKind) = setReview { it.copy(task = task) }

    fun clearBlocked() = setReview { it.copy(blocked = null) }

    fun cancelReview() {
        val back = if (current.review?.threadId != null) Screen.THREAD else Screen.ASK
        set { it.copy(review = null, screen = back) }
    }

    /** Seal & send: the egress gate is the only way out. Returns false if the gate blocked or sending is not allowed yet. */
    suspend fun send(): Boolean {
        val r = current.review ?: return false
        val result = r.result ?: return false
        if (result.redTeamPending == true || result.modelPending) return false
        // Rules only: nothing leaves until the user has confirmed they read it (FX-07).
        if (r.needsAck) return false
        val gate = EgressGate(services.patterns, current.vault)
        val draft = RedTeam.applyRisks(r.accepted, result.draft)
        val sealed = try {
            gate.seal(draft)
        } catch (e: GateBlocked) {
            setReview { it.copy(blocked = e.hits) }
            return false
        }
        val entities = result.draft.entities
        var threadId = r.threadId
        val isNew = threadId == null
        if (threadId == null) {
            threadId = UUID.randomUUID().toString()
            val t = Thread(threadId, titleFrom(sealed.value), r.task, entities, emptyList(), System.currentTimeMillis())
            set { it.copy(threads = listOf(t) + it.threads) }
        }
        runCatching { services.stores.saveEntities(threadId, entities) }
        val history = historyOf(current.threads.firstOrNull { it.id == threadId })
        val stored = StoredSealed(draft.text, StoredSealed.legendOf(draft.legend), draft.revealedVaultIds.toList(), draft.keptValues.toList())
        setThread(threadId) { t ->
            t.copy(
                entities = entities,
                turns = t.turns + Turn.User(r.raw, sealed.value, sealed, stored) + Turn.Assistant(r.task, Turn.Status.STREAMING, "", emptyList(), null, null),
            )
        }
        // A new turn makes an earlier "what could Gemini guess" result stale.
        set { it.copy(review = null, currentThreadId = threadId, screen = Screen.THREAD, draft = if (isNew) "" else it.draft, draftFromShare = false, guesses = it.guesses - threadId) }
        stream(threadId, sealed, r.task, entities, history, result.sealMs)
        if (isNew) nameThread(threadId, sealed)
        persistThread(threadId)
        backup(threadId)
        return true
    }

    // MARK: Sealed-history backup (F-52)

    /**
     * Backs up the sealed side of a conversation ([Backup.batch]). Best effort and never awaited by the UI: it runs in the
     * session scope, gives up after 30 s (Firestore keeps an unsent write queued), and any failure is ignored because the
     * conversation is saved on the device regardless.
     */
    private fun backup(threadId: String) {
        val sync = services.sync ?: return
        if (!current.prefs.backup) return
        val thread = current.threads.firstOrNull { it.id == threadId } ?: return
        val batch = Backup.batch(thread, current.prefs.dial, "android-${BuildConfig.VERSION_NAME}") ?: return
        scope.launch {
            try {
                withTimeoutOrNull(BACKUP_TIMEOUT_MS) { sync.push(batch) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    /**
     * F-27 Scrub & copy: the sealed version (through the egress gate, exactly like sending) for the user to paste into any
     * other tool, plus a conversation where the answer can be pasted back and restored. Airlock sends nothing, so no receipt
     * is written. Returns the text to copy (sealed text + legend), or null when the gate blocked it or copying isn't allowed yet.
     */
    fun scrubAndCopy(): String? {
        val r = current.review ?: return null
        val result = r.result ?: return null
        if (result.redTeamPending == true || result.modelPending || r.threadId != null) return null
        // Rules only: the copy leaves Airlock too, so it waits for the same confirmation as sending (FX-07).
        if (r.needsAck) return null
        val draft = RedTeam.applyRisks(r.accepted, result.draft)
        val sealed = try {
            EgressGate(services.patterns, current.vault).seal(draft)
        } catch (e: GateBlocked) {
            setReview { it.copy(blocked = e.hits) }
            return null
        }
        val entities = result.draft.entities
        val id = UUID.randomUUID().toString()
        val stored = StoredSealed(draft.text, StoredSealed.legendOf(draft.legend), draft.revealedVaultIds.toList(), draft.keptValues.toList())
        val t = Thread(id, titleFrom(sealed.value), r.task, entities, listOf(Turn.User(r.raw, sealed.value, sealed, stored)), System.currentTimeMillis(), scrub = true)
        set { it.copy(threads = listOf(t) + it.threads, review = null, currentThreadId = id, screen = Screen.THREAD, draft = "", draftFromShare = false) }
        runCatching { services.stores.saveEntities(id, entities) }
        persistThread(id)
        return sealed.outbound()
    }

    /** F-27: restore an answer the user got elsewhere, on this device, with this conversation's placeholders. Nothing is sent. */
    fun restorePasted(threadId: String, text: String) {
        val t = current.threads.firstOrNull { it.id == threadId } ?: return
        if (text.isBlank()) return
        val me = current.vault.firstOrNull { it.isUser }
        val restored = Restorer.restore(text, RestoreContext(t.entities, me?.canonical?.split(" ")?.firstOrNull(), t.task.writesAsUser))
        setThread(threadId) { it.copy(turns = it.turns + Turn.Assistant(t.task, Turn.Status.DONE, restored.text, restored.segments, null, null, pasted = text)) }
        persistThread(threadId)
    }

    /** F-25: whether "What could Gemini still guess?" is offered for this conversation. */
    fun canInferGuesses(thread: Thread?): Boolean =
        thread != null && !thread.scrub && !thread.busy && services.config.bool("feature_infer_card") && guessable(thread) != null

    /**
     * F-25: asks Gemini what it can still infer from the sealed text it already saw (cloud-only, new receipt). The outcome is
     * also kept in `State.guesses`, so the card survives leaving the screen. Returns null when it failed or isn't available.
     */
    suspend fun inferGuesses(threadId: String): InferResult? {
        val sealed = guessable(current.threads.firstOrNull { it.id == threadId }) ?: return null
        if (current.guesses[threadId] is GuessState.Asking) return null
        set { it.copy(guesses = it.guesses + (threadId to GuessState.Asking)) }
        return try {
            val r = Infer.whatCloudCanGuess(services.engines, services.prompts, ledger, sealed, threadId, services.config.armorExpected)
            set { it.copy(guesses = it.guesses + (threadId to GuessState.Done(r.inferences, r.unreadable, r.receipt.id)), receipts = ledger.receipts) }
            r
        } catch (e: CancellationException) {
            set { it.copy(guesses = it.guesses - threadId) }
            throw e
        } catch (e: Exception) {
            set { it.copy(guesses = it.guesses + (threadId to GuessState.Failed((e as? EngineError)?.code ?: EngineErrorCode.OTHER))) }
            null
        }
    }

    /** On-device title from the *sealed* first message (`title.v1`), so a title can't contain a real name. */
    private suspend fun nameThread(id: String, sealed: SealedText) {
        if (current.availability != PhoneAvailability.AVAILABLE) return
        try {
            val prompt = services.prompts.render("title.v1", mapOf("sealed_first_message" to sealed.value.take(2000)))
            val out = services.engines.phone.respond(PhonePrompt("title.v1", prompt), ANALYSIS_OPTIONS).text
            cleanTitle(out)?.let { title -> setThread(id) { it.copy(title = title) } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the rule-based title.
        }
    }

    private suspend fun stream(threadId: String, sealed: SealedText, task: TaskKind, entities: EntityMap, history: SealedHistory, sealMs: Double) {
        val me = current.vault.firstOrNull { it.isUser }
        fun updateLast(f: (Turn.Assistant) -> Turn.Assistant) = setThread(threadId) { t ->
            val last = t.turns.lastOrNull()
            if (last is Turn.Assistant) t.copy(turns = t.turns.dropLast(1) + f(last)) else t
        }
        try {
            Answers.answer(
                AnswerRequest(
                    engines = services.engines, prompts = services.prompts, ledger = ledger, sealed = sealed, task = task,
                    history = history.takeIf { it.turns.isNotEmpty() },
                    restore = RestoreContext(entities, userFirstName = me?.canonical?.split(" ")?.firstOrNull()),
                    preference = current.prefs.preference, threadId = threadId, sealMs = sealMs, armorExpected = services.config.armorExpected,
                    tools = toolSetup(threadId, entities),
                ),
            ).collect { ev ->
                when (ev) {
                    is AnswerEvent.Partial -> updateLast { it.copy(text = ev.text, segments = ev.segments) }
                    is AnswerEvent.Finished -> updateLast {
                        it.copy(status = Turn.Status.DONE, outcome = ev.outcome, text = ev.outcome.restored.text, segments = ev.outcome.restored.segments, tools = ev.outcome.tools)
                    }
                    is AnswerEvent.Tools -> updateLast { it.copy(tools = ev.activity) }
                    is AnswerEvent.Started -> {}
                }
            }
        } catch (e: CancellationException) {
            updateLast { it.copy(status = Turn.Status.ERROR, error = EngineErrorCode.CANCELLED) }
            throw e
        } catch (e: Exception) {
            updateLast { it.copy(status = Turn.Status.ERROR, error = (e as? EngineError)?.code ?: EngineErrorCode.OTHER) }
        } finally {
            dropConsents(threadId)
        }
        set { it.copy(receipts = ledger.receipts) }
    }

    // MARK: Saved conversations (encrypted, local only)

    private fun persistThread(id: String) {
        val t = current.threads.firstOrNull { it.id == id } ?: return
        val turns = t.turns.mapNotNull { turn ->
            when (turn) {
                is Turn.User -> StoredTurn(kind = "user", raw = turn.raw, sealed = turn.stored)
                is Turn.Assistant -> if (turn.status == Turn.Status.STREAMING) null else StoredTurn(
                    kind = "assistant", task = TaskDto.of(turn.task), status = if (turn.status == Turn.Status.DONE) "done" else "error",
                    modelText = turn.outcome?.modelText ?: turn.pasted ?: "", error = turn.error?.wire,
                    outcome = turn.outcome?.let { o ->
                        StoredOutcome(
                            o.route.wire, o.modelVersion, o.ranOnDevice, o.fellBackToPhone, o.latencyMs, o.receipt?.id, turn.local,
                            turn.tools.map { t -> StoredTool(t.id, t.tool, t.title, t.status.wire, t.shared) },
                        )
                    },
                )
            }
        }
        runCatching {
            services.stores.saveThread(ThreadRecord(1, t.id, t.title, TaskDto.of(t.task), t.createdAt, System.currentTimeMillis(), turns, mode = if (t.scrub) "scrub" else null))
        }
    }

    /**
     * Rebuilds saved conversations. Sealed turns are never trusted from storage: each goes back through
     * `EgressGate.seal` (INV-2). A turn that no longer passes (e.g. the Vault changed) is still shown, but it and its
     * answer are left out of the history sent with follow-ups.
     */
    private fun loadThreads(vault: List<VaultEntry>): List<Thread> {
        val gate = EgressGate(services.patterns, vault)
        val me = vault.firstOrNull { it.isUser }
        return services.stores.threads().map { rec ->
            val entities = runCatching { services.stores.loadEntities(rec.id) }.getOrElse { EntityMap() }
            val turns = rec.turns.mapNotNull { st ->
                if (st.kind == "user" && st.sealed?.local == true) {
                    // Answered on the device: there is no sealed version to re-check, and none is ever made from this turn.
                    Turn.User(st.raw ?: "", "", null, st.sealed, local = true)
                } else if (st.kind == "assistant" && st.outcome?.local == true) {
                    // Written on the device from the raw message: shown as it is, never "restored" with another conversation's details.
                    val modelText = st.modelText ?: ""
                    val o = st.outcome
                    val segments = listOf<RestoredSegment>(RestoredSegment.Text(modelText))
                    Turn.Assistant(
                        st.task?.toTask() ?: TaskKind.Help, if (st.status == "done") Turn.Status.DONE else Turn.Status.ERROR, modelText, segments,
                        AnswerOutcome(
                            modelText, RestoreResult(modelText, segments, emptyList(), emptyList(), 0), FidelityReport(emptyList(), emptyList()), routeOf(o.route),
                            o.modelVersion, true, false, o.latencyMs, null,
                        ),
                        st.error?.let { w -> EngineErrorCode.entries.firstOrNull { it.wire == w } }, local = true,
                    )
                } else if (st.kind == "user") {
                    val s = st.sealed ?: return@mapNotNull null
                    val draft = SealDraft(s.text, s.legendLines(), emptyList(), entities, emptyList(), s.revealedVaultIds.toSet(), s.keptValues.toSet())
                    val sealed = try {
                        gate.seal(draft)
                    } catch (_: GateBlocked) {
                        null
                    }
                    Turn.User(st.raw ?: "", s.text, sealed, s)
                } else {
                    val task = st.task?.toTask() ?: TaskKind.Help
                    val modelText = st.modelText ?: ""
                    val ctx = RestoreContext(entities, me?.canonical?.split(" ")?.firstOrNull(), task.writesAsUser)
                    val restored = Restorer.restore(modelText, ctx)
                    val tools = st.outcome?.tools.orEmpty().map { t -> ToolActivity(t.id, t.tool, t.title, ToolStatus.fromWire(t.status) ?: ToolStatus.INVALID, t.shared) }
                    val outcome = st.outcome?.let { o ->
                        AnswerOutcome(
                            modelText, restored, Restorer.fidelityCheck(modelText, ctx), routeOf(o.route), o.modelVersion, o.ranOnDevice, o.fellBackToPhone,
                            o.latencyMs, ledger.receipts.firstOrNull { it.id == o.receiptId }, tools,
                        )
                    }
                    Turn.Assistant(
                        task, if (st.status == "done") Turn.Status.DONE else Turn.Status.ERROR, restored.text, restored.segments, outcome,
                        st.error?.let { w -> EngineErrorCode.entries.firstOrNull { it.wire == w } },
                        // A finished turn with no outcome was pasted in by the user (F-27), not written by a model here.
                        pasted = if (outcome == null && st.status == "done") modelText else null, tools = tools,
                    )
                }
            }
            Thread(rec.id, rec.title, rec.task.toTask(), entities, turns, rec.createdAt, scrub = rec.mode == "scrub")
        }
    }

    /** Deletes a conversation, its entity map and captures. Its receipts stay: the chain must stay verifiable. */
    fun deleteThread(id: String) {
        dropConsents(id)
        services.sync?.let { sync -> scope.launch { runCatching { sync.deleteThread(id) } } }
        runCatching { services.stores.deleteThread(id) }
        set { s ->
            s.copy(threads = s.threads.filter { it.id != id }, guesses = s.guesses - id).let {
                if (s.currentThreadId == id) it.copy(currentThreadId = null, screen = Screen.ASK) else it
            }
        }
    }

    // MARK: Proof

    private var proofRun = 0
    private var proofThread = "proof"

    private fun proofDeps() = ProofDeps(
        phone = services.engines.phone, claimCheck = services.engines.claimCheck, patterns = services.patterns, vault = current.vault,
        prompts = services.prompts, settings = sealSettings(), proofEnabled = services.config.proofEnabled, armorExpected = services.config.armorExpected,
        online = services.online(), ledger = ledger, threadId = proofThread, maxTacticsInput = PROOF_MAX_INPUT,
    )

    private fun setProof(run: Int, f: (ProofState) -> ProofState) = set { s -> if (run == proofRun && s.proof != null) s.copy(proof = f(s.proof)) else s }

    /**
     * "Is this a scam?": red flags and claim sealing on the phone (INV-1, INV-3). It always stops before the cloud: the
     * result is `AWAITING_CONFIRM` at most, and only [confirmProof] can send the sealed claims (FX-06).
     */
    suspend fun startProof(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val run = ++proofRun
        proofThread = "proof-" + UUID.randomUUID().toString()
        set { it.copy(screen = Screen.PROOF, proof = ProofState(text, ProofStage.SCANNING, System.nanoTime(), null)) }
        try {
            val result = Proof.run(text, proofDeps()) { stage -> setProof(run) { it.copy(stage = stage) } }
            setProof(run) { it.copy(result = result, stage = ProofStage.DONE) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            setProof(run) { it.copy(stage = ProofStage.DONE, failed = true) }
        }
    }

    /**
     * FX-06: the user has seen the sealed claims. `send = true` checks the ticked ones (`keep`, by claim text) with Gemini and
     * Google Search; `send = false` keeps everything on this phone. Nothing reaches the cloud before this is called.
     */
    suspend fun confirmProof(send: Boolean, keep: Set<String>? = null) {
        val p = current.proof ?: return
        val prior = p.result ?: return
        if (prior.mode != ProofMode.AWAITING_CONFIRM) return
        val run = proofRun
        if (send) setProof(run) { it.copy(stage = ProofStage.CHECKING, result = null) }
        try {
            val result = Proof.continueProof(prior, proofDeps(), send, keep)
            setProof(run) { it.copy(result = result, stage = ProofStage.DONE) }
        } catch (e: CancellationException) {
            setProof(run) { it.copy(result = prior, stage = ProofStage.DONE) }
            throw e
        } catch (_: Exception) {
            setProof(run) { it.copy(result = prior, stage = ProofStage.DONE, failed = true) }
        }
        set { it.copy(receipts = ledger.receipts) }
    }

    /** Back to the empty Proof screen (the previous check is discarded, not stored). */
    fun resetProof() {
        proofRun++
        set { it.copy(proof = null) }
    }

    /** Opens Proof, optionally starting a check of text typed or shared into Ask. */
    fun openProof(text: String? = null) {
        if (!text.isNullOrBlank()) run { startProof(text) } else set { it.copy(screen = Screen.PROOF) }
    }

    /** The friendly family warning for the current verdict (fixed phrases only), or null. */
    fun proofShareText(): String? = current.proof?.result?.let { Proof.shareWarning(it.verdict, it.flags, it.senderType) }

    // MARK: Ledger and data
    fun verifyChain(): ChainVerification {
        val chain = ledger.verify()
        set { it.copy(chain = chain) }
        return chain
    }

    fun stats(days: Int = 7): LedgerStats = ledger.stats(Instant.now().minusSeconds(days * 86_400L))

    /** Settings → Delete everything: Vault, conversations, entity maps, captures, receipts and the key itself. */
    fun deleteEverything() {
        // The cloud copy goes too (best effort; what the rules let the owner delete). Started before the local wipe.
        services.sync?.let { sync -> scope.launch { runCatching { sync.deleteAll() } } }
        for (c in current.consents) answerConsent(c.id, ConsentDecision.DENY)
        calendarData = null
        services.stores.deleteEverything()
        ledger = newLedger(emptyList())
        runCatching { services.prefs.clear() }
        val prefs = Prefs(dial = services.config.dialDefault)
        set {
            it.copy(
                vault = emptyList(), threads = emptyList(), currentThreadId = null, review = null, chain = null, receipts = emptyList(), prefs = prefs,
                screen = Screen.ONBOARDING, draft = "", draftFromShare = false, guesses = emptyMap(), proof = null, calendar = null, consents = emptyList(),
            )
        }
    }

    companion object {
        /**
         * Longest message `tactics.v1` reads on Android. Gemini Nano's window is smaller than Chrome's (docs/API-NOTES.md §6c),
         * so this is below the web's 8,000; the pattern rules still read the whole message. Not yet measured on Nano hardware.
         */
        const val PROOF_MAX_INPUT = 6000
        const val BACKUP_TIMEOUT_MS = 30_000L

        /** Accepts a model title only if it is short, plain words, and free of placeholders. */
        fun cleanTitle(out: String): String? {
            val first = out.trim().split("\n").firstOrNull() ?: return null
            val line = first.replace(Regex("^(title:\\s*)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^[\"'*#\\s]+|[\"'*.\\s]+$"), "").trim()
            if (line.isEmpty() || line.length > 60 || Regex("\\[\\[|_\\d|\\bME\\b|[{}<>]").containsMatchIn(line) || !Regex("\\p{L}").containsMatchIn(line)) return null
            if (line.split(Regex("\\s+")).size > 7) return null
            return line.substring(0, 1).uppercase() + line.substring(1)
        }

        /** Thread title for a conversation that has no sealed text yet: the task, never the user's words (titles can sync). */
        fun localTitle(task: TaskKind): String = when (task) {
            TaskKind.Summary -> "Summary of a message"
            TaskKind.Explain -> "Explanation of a message"
            TaskKind.Actions -> "Actions from a message"
            is TaskKind.Rewrite -> "Rewritten message"
            TaskKind.Questions -> "Questions to ask"
            is TaskKind.Reply -> "Reply to a message"
            TaskKind.Help -> "Help with a message"
            TaskKind.Custom -> "Conversation"
            TaskKind.Meeting -> "Meeting proposal"
        }

        // The TypeScript regexes have no `u` flag: `\b`, `\d` and `/i` are ASCII, `\s` is the JavaScript set. Spelled out here
        // so the JVM (unit tests) and Android's ICU regex engine agree.
        private val TITLE_TOKEN = Regex("(?:(?<![A-Za-z0-9_])(?:[Aa][Tt]|[Ii][Nn]|[Oo][Nn]|[Tt][Oo]|[Ff][Rr][Oo][Mm]|[Ww][Ii][Tt][Hh]|[Ff][Oo][Rr]|[Oo][Ff]|[Nn][Ee][Aa][Rr]|[Bb][Yy])${Js.WS}+)?\\[\\[[A-Za-z]+_(?:[0-9]+|[Mm][Ee])]]")
        private val TITLE_PUNCT = Regex("[^\\p{L}\\p{N}' ]+")
        private val GREETINGS = setOf("hi", "hello", "hey", "dear", "team", "all", "everyone", "regards", "thanks")
        private val TRAILING = setOf("a", "an", "the", "at", "to", "of", "and", "or", "in", "on", "for", "with", "my", "your", "since", "has", "is", "was", "been")
        private fun asciiLower(w: String): String = buildString(w.length) { for (ch in w) append(if (ch in 'A'..'Z') ch + 32 else ch) }

        /**
         * First few words of the sealed text (port of web `titleFrom`; title.v1 on device refines it). Placeholders are
         * dropped, not spelled out ("Hi someone the heater at a place" read badly), and so is a greeting.
         */
        fun titleFrom(sealed: String): String {
            val words = TITLE_PUNCT.replace(TITLE_TOKEN.replace(sealed, " "), " ").split(' ').filterTo(ArrayList()) { it.isNotEmpty() }
            while (words.size > 1 && asciiLower(words[0]) in GREETINGS) words.removeAt(0)
            val head = words.take(6).toMutableList()
            while (head.size > 1 && asciiLower(head.last()) in TRAILING) head.removeAt(head.size - 1)
            val t = head.joinToString(" ")
            return if (t.length >= 3) t.substring(0, 1).uppercase() + t.substring(1) else "New conversation"
        }

        /**
         * The sealed text "What could Gemini still guess?" may send again: the latest sealed turn whose answer has a receipt,
         * i.e. text that already left this device. A turn answered on the device, or one that never got an answer, is never used.
         */
        fun guessable(thread: Thread?): SealedText? {
            val ts = thread?.turns ?: return null
            for (i in ts.size - 2 downTo 0) {
                val u = ts[i]
                val a = ts[i + 1]
                if (u is Turn.User && u.sealed != null && a is Turn.Assistant && a.outcome?.receipt != null) return u.sealed
            }
            return null
        }

        fun historyOf(thread: Thread?): SealedHistory {
            val turns = ArrayList<SealedTurn>()
            var skipAnswer = false
            for (t in thread?.turns.orEmpty()) {
                when (t) {
                    is Turn.User -> {
                        skipAnswer = t.sealed == null
                        t.sealed?.let { turns.add(SealedTurn.User(it)) }
                    }
                    is Turn.Assistant -> if (t.outcome != null && !skipAnswer) turns.add(SealedTurn.Assistant(t.outcome.modelText))
                }
            }
            return SealedHistory(turns)
        }
    }
}
