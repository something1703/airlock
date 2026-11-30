package app.airlock.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.Collections

/** Scriptable on-device engine (tests, previews, demo mode). Records every call so tests can prove what reached which engine. */
class MockPhoneEngine(
    private val avail: PhoneAvailability = PhoneAvailability.AVAILABLE,
    private val handler: suspend (promptId: String, text: String) -> String,
) : PhoneOnlyEngine {
    /** One recorded call. */
    data class Call(val promptId: String, val text: String)

    val calls: MutableList<Call> = Collections.synchronizedList(ArrayList())

    override suspend fun availability(): PhoneAvailability = avail

    override suspend fun respond(prompt: PhonePrompt, options: PhoneOptions): EngineResult {
        calls.add(Call(prompt.promptId, prompt.text))
        if (avail != PhoneAvailability.AVAILABLE) throw EngineError(EngineErrorCode.UNAVAILABLE, avail.wire)
        val text = handler(prompt.promptId, prompt.text)
        return EngineResult(text, ON_DEVICE_MODEL, true, 0.0)
    }

    val calledPromptIds: List<String> get() = synchronized(calls) { calls.map { it.promptId } }

    companion object {
        fun answering(text: String, avail: PhoneAvailability = PhoneAvailability.AVAILABLE) = MockPhoneEngine(avail) { _, _ -> text }
    }
}

/** Scriptable sealed engine; records every SealedText it receives; streams cumulative snapshots. */
class MockSealedEngine(
    override val route: Route,
    private val modelVersion: String = "mock-gemini",
    private val handler: suspend (sealed: SealedText, task: TaskSpec) -> String,
) : SealedEngine {
    val received: MutableList<SealedText> = Collections.synchronizedList(ArrayList())

    override suspend fun respond(sealed: SealedText, task: TaskSpec, history: SealedHistory?): EngineResult {
        received.add(sealed)
        val text = handler(sealed, task)
        return EngineResult(text, modelVersion, modelVersion == ON_DEVICE_MODEL, 1.0)
    }

    override fun stream(sealed: SealedText, task: TaskSpec, history: SealedHistory?): Flow<EngineChunk> = flow {
        val r = respond(sealed, task, history)
        val acc = StringBuilder()
        for (ch in Js.codePoints(r.text)) {
            acc.append(ch)
            if (acc.length % 12 == 0) emit(EngineChunk(acc.toString(), r.modelVersion, r.ranOnDevice))
        }
        emit(EngineChunk(acc.toString(), r.modelVersion, r.ranOnDevice))
    }
}

/** What a scripted tool model does in one round: answer with text, or ask for tools. */
data class ToolScriptStep(val text: String? = null, val calls: List<ToolCall> = emptyList())

/** What the script sees: the sealed request, and the sealed function responses of the previous round. */
class ToolScriptInput(val sealed: SealedText, val task: TaskSpec, val results: List<SealedToolResponse>, val declarations: List<ToolDeclaration>)

/** Scriptable function-calling engine; records every sealed request, declaration list and function response it is given. */
class MockToolEngine(private val modelVersion: String = "mock-gemini", private val script: suspend (round: Int, input: ToolScriptInput) -> ToolScriptStep) : ToolEngine {
    override val route: Route = Route.CLOUD_ONLY
    val received: MutableList<SealedText> = Collections.synchronizedList(ArrayList())
    val responses: MutableList<List<SealedToolResponse>> = Collections.synchronizedList(ArrayList())
    val declarations: MutableList<List<ToolDeclaration>> = Collections.synchronizedList(ArrayList())
    val addenda: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** Every function-response JSON that was returned to the model. */
    val sentResults: List<String> get() = synchronized(responses) { responses.flatten().map { it.sealed.value } }

    override fun chat(declarations: List<ToolDeclaration>, addendum: String): ToolChat {
        this.declarations.add(declarations)
        addenda.add(addendum)
        var round = 0
        var request: Pair<SealedText, TaskSpec>? = null
        suspend fun turn(results: List<SealedToolResponse>, onText: ((String) -> Unit)?): ToolTurn {
            val (sealed, task) = request ?: throw EngineError(EngineErrorCode.OTHER, "respond-before-send")
            val out = script(round++, ToolScriptInput(sealed, task, results, declarations))
            val text = out.text ?: ""
            if (text.isNotEmpty() && onText != null) {
                onText(text.substring(0, (text.length + 1) / 2))
                onText(text)
            }
            return ToolTurn(text, out.calls, modelVersion, false)
        }
        return object : ToolChat {
            override suspend fun send(sealed: SealedText, task: TaskSpec, history: SealedHistory?, onText: ((String) -> Unit)?): ToolTurn {
                received.add(sealed)
                request = sealed to task
                return turn(emptyList(), onText)
            }

            override suspend fun respond(results: List<SealedToolResponse>, onText: ((String) -> Unit)?): ToolTurn {
                responses.add(results)
                return turn(results, onText)
            }
        }
    }
}

/** Scriptable search-grounded claim check; records each sealed claim and context it receives. */
class MockClaimCheckEngine(private val handler: suspend (sealed: SealedText, context: ClaimContext) -> GroundedResult) : ClaimCheckEngine {
    /** One recorded call. */
    data class Call(val sealed: SealedText, val context: ClaimContext)

    val received: MutableList<Call> = Collections.synchronizedList(ArrayList())

    override suspend fun check(sealedClaim: SealedText, context: ClaimContext): GroundedResult {
        received.add(Call(sealedClaim, context))
        return handler(sealedClaim, context)
    }
}

/** Engine provider over mocks; routes without a scripted engine get a canned reply. */
class MockEngines(
    override val phone: PhoneOnlyEngine = MockPhoneEngine.answering("{\"items\":[]}"),
    private val sealedEngines: Map<Route, SealedEngine> = emptyMap(),
    override val claimCheck: ClaimCheckEngine? = null,
    private val toolEngine: ToolEngine? = null,
) : EngineProvider {
    override fun tools(quality: AnswerQuality): ToolEngine? = toolEngine

    override fun sealed(route: Route, quality: AnswerQuality): SealedEngine =
        sealedEngines[route] ?: MockSealedEngine(route) { _, _ -> "Here's a reply for [[PERSON_1]]." }
}
