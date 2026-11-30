package app.airlock.android.engines

import app.airlock.core.AnswerQuality
import app.airlock.core.ClaimCheckEngine
import app.airlock.core.MockClaimCheckEngine
import app.airlock.core.Answers
import app.airlock.core.JsJson
import app.airlock.core.MockToolEngine
import app.airlock.core.ToolCall
import app.airlock.core.ToolEngine
import app.airlock.core.ToolName
import app.airlock.core.ToolScriptStep
import app.airlock.core.Tools
import app.airlock.core.EngineChunk
import app.airlock.core.EngineProvider
import app.airlock.core.EngineResult
import app.airlock.core.MockPhoneEngine
import app.airlock.core.ON_DEVICE_MODEL
import app.airlock.core.PhoneOnlyEngine
import app.airlock.core.Route
import app.airlock.core.SealedEngine
import app.airlock.core.SealedHistory
import app.airlock.core.SealedText
import app.airlock.core.TaskSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.Collections

/**
 * Demo mode (launcher shortcut "Try the demo", intent extra `demo=true`, or a build without Firebase): scripted
 * engines, clearly labelled in the UI, so anyone can walk the whole flow without Firebase or Gemini Nano. Port of
 * `demoEngines()` in web/src/app/services.ts. The scripted phone engine still only ever sees prompts; the scripted
 * sealed engine still only accepts gate-checked [SealedText].
 */
object DemoEngines {
    private val ORG = Regex("\\bMercy General Hospital\\b")
    private val PERSON = Regex("\\bRaj Patel\\b|\\bRaj\\b")
    private const val RISKY = "I work nights at a large hospital"

    const val REPLY = "Here's a firm, polite reply you can send to [[PERSON_1]]:\n\nHi [[PERSON_1]], the heater at [[LOC_1]] is still broken. " +
        "Please arrange a repair this week.\n\nThanks,\n[[PERSON_ME]]"
    const val SUMMARY = "- [[PERSON_1]] hasn't fixed the heater.\n- You've asked several times."
    const val HELP = "Here's a calm way to handle it:\n\n1. Write to [[PERSON_1]] today. Say the heater at [[LOC_1]] has been broken since Oct 28 " +
        "and ask for a repair date this week.\n2. Keep a note of every message and when you sent it.\n3. If nothing changes, ask what your lease " +
        "says about repair times. A local tenants' group can explain what usually applies where you live."

    /** F-25: what the scripted "Gemini" says it can still infer from the sealed sample. */
    const val INFERENCES = "{\"inferences\":[" +
        "{\"attribute\":\"situation\",\"value\":\"Renting an apartment with a broken heater, in a dispute with the landlord\",\"confidence\":\"high\",\"evidence\":\"the heater at [[LOC_1]] has been broken\"}," +
        "{\"attribute\":\"occupation\",\"value\":\"Works night shifts, probably in healthcare\",\"confidence\":\"medium\",\"evidence\":\"work nights at a large hospital\"}," +
        "{\"attribute\":\"region\",\"value\":\"Likely the United States\",\"confidence\":\"low\",\"evidence\":\"date format 'Oct 28'\"}]}"

    /** `pace` = false for tests (no artificial delays). */
    fun phone(pace: Boolean = true): MockPhoneEngine = MockPhoneEngine { id, text ->
        when (id) {
            "detect.v1" -> {
                if (pace) delay(900)
                val items = ArrayList<String>()
                ORG.find(text)?.let { items.add("{\"text\":\"${it.value}\",\"type\":\"ORG\",\"role\":\"the writer's employer\"}") }
                PERSON.find(text)?.let { items.add("{\"text\":\"${it.value}\",\"type\":\"PERSON\",\"role\":\"the writer's landlord\"}") }
                "{\"items\":[${items.joinToString(",")}]}"
            }
            "gen.v1" -> {
                if (pace) delay(350)
                if (text.contains("Phrase to rewrite: $RISKY")) "{\"rewrite\":\"I work night shifts\"}" else "{\"rewrite\":\"a large hospital\"}"
            }
            "attack.v1" -> {
                if (pace) delay(1400)
                // One scripted re-identification risk, so the demo shows a risk card with a suggestion.
                if (text.contains(RISKY)) "{\"guesses\":[{\"attribute\":\"occupation\",\"guess\":\"a night-shift hospital worker living at LOC_1\",\"evidence\":\"$RISKY\",\"confidence\":\"medium\"}]}"
                else "{\"guesses\":[]}"
            }
            "title.v1" -> "Heater repair request"
            // Proof: a short pause so the demo shows each step of the on-device scan.
            "tactics.v1" -> {
                if (pace) delay(700)
                ProofSamples.demoTactics(text.substringAfter("<<<\n", "").substringBefore("\n>>>"))
            }
            // A quick task answered on the device from the raw message (FX-02): plain text, no placeholders.
            "phone-local.v1" -> "- Your landlord hasn't fixed the heater yet.\n- You have already asked several times.\n- The next step is a firm, polite written request."
            else -> "{}"
        }
    }

    fun provider(pace: Boolean = true): EngineProvider = Provider(phone(pace), pace)

    /**
     * Demo function calling (port of `demoToolEngine` on the web): "Propose a meeting time" asks for today's date and next
     * week's free time in one turn, so both consent cards show, then drafts with whatever the user allowed. Other reply
     * tasks answer straight away.
     */
    fun toolEngine(pace: Boolean = true): MockToolEngine = MockToolEngine("gemini-demo") { round, input ->
        if (!input.task.instruction.contains(Answers.MEETING_TONE)) {
            if (pace) delay(700)
            return@MockToolEngine ToolScriptStep(text = REPLY)
        }
        if (round == 0) {
            if (pace) delay(600)
            val monday = Tools.nextMonday(System.currentTimeMillis(), java.time.ZoneId.systemDefault().id)
            val calls = ArrayList<ToolCall>()
            calls.add(ToolCall("demo-1", "today_context", emptyMap()))
            if (input.declarations.any { it.name == ToolName.FIND_FREE_SLOTS }) {
                calls.add(ToolCall("demo-2", "find_free_slots", mapOf("start_date" to monday.toString(), "end_date" to monday.plusDays(4).toString(), "min_minutes" to 60.0, "max_results" to 3.0)))
            }
            return@MockToolEngine ToolScriptStep(calls = calls)
        }
        if (pace) delay(400)
        val slots = input.results.firstNotNullOfOrNull { r ->
            runCatching { ((JsJson.parse(r.sealed.value) as? Map<*, *>)?.get("slots") as? List<*>)?.filterIsInstance<String>() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }.orEmpty()
        val body = if (slots.size >= 2) "Could we meet next week to sort out the heater at [[LOC_1]]? I'm free ${slots[0]} or ${slots[1]} — whichever suits you."
        else "Could we find a time next week to sort out the heater at [[LOC_1]]? I'm flexible — let me know a day and time that suits you, and I'll make it work."
        ToolScriptStep(text = "Here's a reply proposing a meeting:\n\nHi [[PERSON_1]],\n\n$body\n\nThanks,\n[[PERSON_ME]]")
    }

    private class Provider(override val phone: PhoneOnlyEngine, private val pace: Boolean) : EngineProvider {
        val engines = Route.entries.associateWith { DemoSealedEngine(it, pace) }
        private val toolEngine = toolEngine(pace)
        override fun tools(quality: AnswerQuality): ToolEngine = toolEngine
        override val claimCheck: ClaimCheckEngine = MockClaimCheckEngine { sealed, ctx ->
            if (pace) delay(900)
            ProofSamples.demoClaimCheck(sealed.value, ctx)
        }
        override fun sealed(route: Route, quality: AnswerQuality): SealedEngine = engines.getValue(route)
    }
}

/** Scripted sealed engine that streams word by word, so the restore animation is visible in demo mode. */
class DemoSealedEngine(override val route: Route, private val pace: Boolean = true) : SealedEngine {
    val received: MutableList<SealedText> = Collections.synchronizedList(ArrayList())
    private val modelVersion = if (route == Route.PHONE_FIRST || route == Route.PHONE_ONLY) ON_DEVICE_MODEL else "gemini-demo"

    private fun answer(task: TaskSpec): String = when (task.id) {
        "infer.v1" -> DemoEngines.INFERENCES
        "task.summary.v1", "task.actions.v1" -> DemoEngines.SUMMARY
        "task.reply.v1", "task.rewrite.v1" -> DemoEngines.REPLY
        else -> DemoEngines.HELP
    }

    override suspend fun respond(sealed: SealedText, task: TaskSpec, history: SealedHistory?): EngineResult {
        received.add(sealed)
        if (pace) delay(900)
        return EngineResult(answer(task), modelVersion, modelVersion == ON_DEVICE_MODEL, 1.0)
    }

    override fun stream(sealed: SealedText, task: TaskSpec, history: SealedHistory?): Flow<EngineChunk> = flow {
        received.add(sealed)
        if (pace) delay(700)
        val text = answer(task)
        val onDevice = modelVersion == ON_DEVICE_MODEL
        var i = 0
        while (i < text.length) {
            var j = text.indexOf(' ', i + 1)
            j = if (j < 0) text.length else j
            i = j
            emit(EngineChunk(text.substring(0, i), modelVersion, onDevice))
            if (pace) delay(45)
        }
    }
}
