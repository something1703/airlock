package app.airlock.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow

/** What the user asked for. Each kind has a prompt `task.<kind>.v1`. */
sealed interface TaskKind {
    val kind: String

    data object Help : TaskKind { override val kind = "help" }
    data object Explain : TaskKind { override val kind = "explain" }
    data object Questions : TaskKind { override val kind = "questions" }
    data object Summary : TaskKind { override val kind = "summary" }
    data object Actions : TaskKind { override val kind = "actions" }
    data class Reply(val tone: String) : TaskKind { override val kind = "reply" }
    data class Rewrite(val tone: String) : TaskKind { override val kind = "rewrite" }
    data object Custom : TaskKind { override val kind = "custom" }

    /** "Propose a meeting time": a reply draft (`task.reply.v1`) with [Answers.MEETING_TONE]; the private tools supply the dates. */
    data object Meeting : TaskKind { override val kind = "meeting" }

    val promptId: String get() = if (this is Meeting) "task.reply.v1" else "task.$kind.v1"
    /** Quick tasks run phone-first; deep ones cloud-first (docs/02-ARCHITECTURE.md §5). */
    val isQuick: Boolean get() = this is Summary || this is Actions || this is Rewrite || this is Explain
    val writesAsUser: Boolean get() = this is Reply || this is Rewrite || this is Meeting

    /** Tasks where Gemini may call private tools (dates, roles, free time): drafting replies and proposing meetings. */
    val usesTools: Boolean get() = this is Reply || this is Meeting
}

/** Private tools for one answer. Only used for `usesTools` tasks on a cloud route (never phone-only). */
class ToolSetup(
    val tools: List<PrivateTool>, val context: ToolContext, val gate: EgressGate, val broker: ConsentBroker, val maxRounds: Int, val alwaysAllow: Set<ToolName> = emptySet(),
)

/** The user's answer preference (Settings). */
enum class AnswerPreference(val wire: String) { AUTO("auto"), PHONE_ONLY("phoneOnly"), BEST("best") }

/** Result of a finished answer. `modelText` is the only answer text that may ever sync (INV-7); `restored` is local only. */
data class AnswerOutcome(
    val modelText: String,
    val restored: RestoreResult,
    val fidelity: FidelityReport,
    val route: Route,
    val modelVersion: String,
    val ranOnDevice: Boolean,
    val fellBackToPhone: Boolean,
    val latencyMs: Double,
    val receipt: Receipt?,
    /** Private tool calls made while answering (with the exact gate-checked JSON that was returned to Gemini). */
    val tools: List<ToolActivity> = emptyList(),
) {
    override fun toString(): String = "AnswerOutcome(${route.wire}, $modelVersion)"
}

/** Events of one answer: started → partial* → finished. */
sealed interface AnswerEvent {
    data class Started(val route: Route) : AnswerEvent
    data class Partial(val text: String, val segments: List<RestoredSegment>) : AnswerEvent
    data class Tools(val activity: List<ToolActivity>) : AnswerEvent
    data class Finished(val outcome: AnswerOutcome) : AnswerEvent
}

/** Inputs for [Answers.answer]. Only SealedText reaches an engine; restore happens on device. */
data class AnswerRequest(
    val engines: EngineProvider,
    val prompts: PromptLibrary,
    val ledger: ReceiptLedger,
    val sealed: SealedText,
    val task: TaskKind,
    /** Required for custom tasks; must itself be sealed. */
    val question: SealedText? = null,
    val history: SealedHistory? = null,
    val restore: RestoreContext,
    val preference: AnswerPreference = AnswerPreference.AUTO,
    val threadId: String,
    val sealMs: Double = 0.0,
    val armorExpected: Boolean = false,
    val tools: ToolSetup? = null,
)

/** Routing and answering (port of answer.ts / AnswerService.swift). */
object Answers {
    /** Sealed text above this (UTF-16) goes cloud-only: too big for the on-device window with instructions and output. */
    const val ON_DEVICE_LIMIT = 16_000

    const val MEETING_TONE = "friendly and clear, proposing 2 specific meeting times that work for me"

    fun route(task: TaskKind, sealed: SealedText, preference: AnswerPreference): Pair<Route, AnswerQuality> {
        if (preference == AnswerPreference.PHONE_ONLY) return Route.PHONE_ONLY to AnswerQuality.AUTO
        val size = sealed.value.length + sealed.renderedLegend().length
        val quality = if (preference == AnswerPreference.BEST && !task.isQuick) AnswerQuality.BEST else AnswerQuality.AUTO
        if (size > ON_DEVICE_LIMIT) return Route.CLOUD_ONLY to quality
        return (if (task.isQuick) Route.PHONE_FIRST else Route.CLOUD_FIRST) to quality
    }

    /** Renders `task.*.v1`; `question` (required for custom) must itself be sealed. */
    fun taskSpec(prompts: PromptLibrary, t: TaskKind, question: SealedText? = null): TaskSpec {
        val id = t.promptId
        val instruction = when (t) {
            is TaskKind.Reply -> prompts.render(id, mapOf("tone" to t.tone))
            is TaskKind.Rewrite -> prompts.render(id, mapOf("tone" to t.tone))
            TaskKind.Meeting -> prompts.render(id, mapOf("tone" to MEETING_TONE))
            TaskKind.Custom -> prompts.render(id, mapOf("user_question" to (question?.value ?: "Help me with this.")))
            else -> prompts.render(id)
        }
        return TaskSpec(id, instruction, if (t.isQuick) 600 else 1500)
    }

    private fun now(): Double = System.nanoTime() / 1e6

    /**
     * Answers a sealed request: route → engine → streaming restore → receipt. A receipt is written whenever the request
     * may have left the device (including a Model Armor block), but not for a phone-first answer that ran on device.
     * With `tools` (and a reply/meeting task on a cloud route) the answer runs cloud-only through the tool loop: function
     * responses are consented and gate-sealed (INV-5) before they leave.
     */
    fun answer(a: AnswerRequest): Flow<AnswerEvent> = flow {
        val (planned, quality) = route(a.task, a.sealed, a.preference)
        val setup = a.tools
        val toolEngine = if (setup != null && setup.tools.isNotEmpty() && a.task.usesTools && (planned == Route.CLOUD_FIRST || planned == Route.CLOUD_ONLY)) a.engines.tools(quality) else null
        // Function responses can't be answered on device, so the tool loop is cloud-only.
        val r = if (toolEngine != null) Route.CLOUD_ONLY else planned
        val spec = taskSpec(a.prompts, a.task, a.question)
        emit(AnswerEvent.Started(r))

        val ctx = a.restore.copy(writingAsUser = a.task.writesAsUser)
        var restorer = StreamingRestorer(ctx)
        var modelText = ""
        var modelVersion = ""
        var ranOnDevice = false
        var activity: List<ToolActivity> = emptyList()
        val t0 = now()
        try {
            if (toolEngine != null && setup != null) {
                var result: ToolLoopResult? = null
                channelFlow<AnswerEvent> {
                    result = Tools.runToolLoop(
                        toolEngine, setup.tools, setup.context, setup.gate, setup.broker, setup.maxRounds, a.prompts.template("tools-addendum.v1"),
                        a.sealed, spec, a.history, setup.alwaysAllow,
                        onText = { t ->
                            // Each model turn has its own text; a new turn starts a fresh restore.
                            if (!t.startsWith(modelText)) restorer = StreamingRestorer(ctx)
                            modelText = t
                            restorer.update(t)
                            trySend(AnswerEvent.Partial(restorer.text, restorer.segments))
                        },
                        onActivity = { trySend(AnswerEvent.Tools(it)) },
                    )
                }.buffer(Channel.UNLIMITED).collect { emit(it) }
                val res = result ?: throw EngineError(EngineErrorCode.OTHER, "tool-loop-no-answer")
                activity = res.activity
                if (res.text != modelText) {
                    if (!res.text.startsWith(modelText)) restorer = StreamingRestorer(ctx)
                    modelText = res.text
                    restorer.update(modelText)
                }
                modelVersion = res.modelVersion
                ranOnDevice = res.ranOnDevice
            } else a.engines.sealed(r, quality).stream(a.sealed, spec, a.history).collect { chunk ->
                modelText = chunk.cumulativeText
                chunk.modelVersion?.let { if (it.isNotEmpty()) modelVersion = it }
                chunk.ranOnDevice?.let { ranOnDevice = it }
                restorer.update(modelText)
                emit(AnswerEvent.Partial(restorer.text, restorer.segments))
            }
        } catch (e: EngineError) {
            if (e.code == EngineErrorCode.ARMOR_BLOCKED) {
                a.ledger.append(a.sealed, a.threadId, r, "blocked", ArmorStatus.BLOCKED, a.sealMs, now() - t0)
            }
            throw e
        }
        restorer.finish()
        emit(AnswerEvent.Partial(restorer.text, restorer.segments))
        val latencyMs = now() - t0
        if (modelVersion == ON_DEVICE_MODEL) ranOnDevice = true
        val leftDevice = r != Route.PHONE_ONLY && !(r == Route.PHONE_FIRST && ranOnDevice)
        val receipt = if (leftDevice) {
            a.ledger.append(a.sealed, a.threadId, r, modelVersion, if (a.armorExpected) ArmorStatus.PASS else ArmorStatus.NOT_CONFIGURED, a.sealMs, latencyMs)
        } else {
            a.ledger.recordOnDeviceAnswer()
            null
        }
        emit(
            AnswerEvent.Finished(
                AnswerOutcome(
                    modelText = modelText, restored = Restorer.resultFrom(restorer), fidelity = Restorer.fidelityCheck(modelText, ctx), route = r,
                    modelVersion = modelVersion, ranOnDevice = ranOnDevice,
                    fellBackToPhone = ranOnDevice && (r == Route.CLOUD_FIRST || r == Route.CLOUD_ONLY), latencyMs = latencyMs, receipt = receipt,
                    tools = activity,
                ),
            ),
        )
    }
}
