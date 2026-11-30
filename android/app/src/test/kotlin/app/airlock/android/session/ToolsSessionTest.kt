package app.airlock.android.session

import app.airlock.android.AppConfig
import app.airlock.android.engines.DemoEngines
import app.airlock.android.engines.EngineMode
import app.airlock.android.engines.HybridEngines
import app.airlock.android.engines.ModelCaller
import app.airlock.android.engines.Piece
import app.airlock.android.engines.ToolReply
import app.airlock.android.engines.ToolResultOut
import app.airlock.android.engines.ToolSession
import app.airlock.android.session.Harness.RAW
import app.airlock.android.session.Harness.SAMPLE
import app.airlock.core.AnswerQuality
import app.airlock.core.ConsentDecision
import app.airlock.core.EgressGate
import app.airlock.core.EngineError
import app.airlock.core.EngineErrorCode
import app.airlock.core.EngineProvider
import app.airlock.core.EntityMap
import app.airlock.core.MockToolEngine
import app.airlock.core.PatternDetector
import app.airlock.core.PhoneAvailability
import app.airlock.core.PhoneOptions
import app.airlock.core.PromptLibrary
import app.airlock.core.Route
import app.airlock.core.SealDraft
import app.airlock.core.SealedEngine
import app.airlock.core.SealedToolResponse
import app.airlock.core.TaskKind
import app.airlock.core.TaskSpec
import app.airlock.core.ToolCall
import app.airlock.core.ToolDeclaration
import app.airlock.core.ToolEngine
import app.airlock.core.ToolName
import app.airlock.core.ToolStatus
import app.airlock.core.Tools
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Private tools in the session: consent cards, the imported calendar, and the SDK seam (INV-5). */
class ToolsSessionTest {
    private class Rig(val services: Services, val tools: MockToolEngine)

    private fun rig(online: Boolean = true, stores: app.airlock.android.store.AirlockStores = Harness.stores()): Rig {
        val demo = DemoEngines.provider(pace = false)
        val tools = DemoEngines.toolEngine(pace = false)
        val engines = object : EngineProvider {
            override val phone = demo.phone
            override fun sealed(route: Route, quality: AnswerQuality): SealedEngine = demo.sealed(route, quality)
            override fun tools(quality: AnswerQuality): ToolEngine = tools
        }
        val base = Harness.services(engines, stores = stores)
        return Rig(Services(base.config, base.prompts, base.patterns, base.engines, base.stores, base.prefs, base.mode, base.demoReason, base.availability, online = { online }), tools)
    }

    @Test fun proposeAMeetingTimeAsksFirstAndSharesOnlyFreeTimesFromTheImportedCalendar() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        assertTrue(s.useSampleCalendar())
        s.startReview(SAMPLE, TaskKind.Meeting)
        val sending = launch { s.send() }
        // Both requests show together; the answer waits for the user.
        val asking = s.state.first { it.consents.size == 2 }.consents
        assertEquals(setOf(ToolName.TODAY_CONTEXT, ToolName.FIND_FREE_SLOTS), asking.map { it.tool }.toSet())
        assertTrue(r.tools.sentResults.isEmpty(), "nothing goes back to Gemini before the user decides")
        assertTrue(s.current.threads.first().busy)
        asking.forEach { s.answerConsent(it.id, ConsentDecision.ALLOW) }
        sending.join()

        val answer = s.current.threads.first().turns.last() as Turn.Assistant
        assertEquals(Turn.Status.DONE, answer.status)
        assertTrue(answer.text.contains("I'm free"), answer.text)
        assertTrue(answer.text.contains("Raj") && answer.text.contains("14 Elm St"), "restored on the phone")
        assertEquals(listOf(ToolStatus.ALLOWED, ToolStatus.ALLOWED), answer.tools.map { it.status })
        assertEquals(Route.CLOUD_ONLY, answer.outcome!!.route)
        assertNotNull(answer.outcome!!.receipt)
        assertTrue(s.current.consents.isEmpty())
        val sent = (r.tools.received.map { it.outbound() } + r.tools.sentResults).joinToString("\n")
        for (raw in RAW + listOf("Dentist", "Planning workshop", "Lunch with a friend", "sample.airlock")) assertFalse(sent.contains(raw), "$raw never leaves")
        assertTrue(r.tools.sentResults.any { it.contains("\"slots\"") })
        for (resp in r.tools.responses.flatten()) assertFalse(resp.sealed.gateReport.bypassed)

        // The log of what was shared survives a restart.
        val again = Harness.session(r.services, backgroundScope)
        val reloaded = again.current.threads.first().turns.last() as Turn.Assistant
        assertEquals(answer.tools, reloaded.tools)
    }

    @Test fun sayingNoStillGivesADraftAndAlwaysAllowSkipsTheCardNextTime() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.useSampleCalendar()
        s.startReview(SAMPLE, TaskKind.Meeting)
        val first = launch { s.send() }
        s.state.first { it.consents.size == 2 }.consents.forEach { s.answerConsent(it.id, ConsentDecision.DENY) }
        first.join()
        val declined = s.current.threads.first().turns.last() as Turn.Assistant
        assertEquals(listOf(ToolStatus.DECLINED, ToolStatus.DECLINED), declined.tools.map { it.status })
        assertTrue(declined.text.contains("I'm flexible"))
        assertTrue(r.tools.sentResults.all { it == "{\"error\":\"user_declined\"}" })

        s.startReview(SAMPLE, TaskKind.Meeting)
        val second = launch { s.send() }
        val cards = s.state.first { it.consents.size == 2 }.consents
        cards.forEach { s.answerConsent(it.id, ConsentDecision.ALLOW, always = it.tool == ToolName.TODAY_CONTEXT) }
        second.join()
        assertEquals(setOf(ToolName.TODAY_CONTEXT), s.current.prefs.toolsAlwaysAllow)
        assertEquals(setOf(ToolName.TODAY_CONTEXT), r.services.prefs.load()!!.toolsAlwaysAllow, "saved")

        s.startReview(SAMPLE, TaskKind.Meeting)
        val third = launch { s.send() }
        val only = s.state.first { it.consents.isNotEmpty() }.consents
        assertEquals(listOf(ToolName.FIND_FREE_SLOTS), only.map { it.tool })
        s.answerConsent(only[0].id, ConsentDecision.ALLOW)
        third.join()
        s.resetAlwaysAllow()
        assertTrue(s.current.prefs.toolsAlwaysAllow.isEmpty())
    }

    @Test fun deletingTheConversationWhileGeminiWaitsDeclinesTheRequest() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.startReview(SAMPLE, TaskKind.Meeting)
        val sending = launch { s.send() }
        val st = s.state.first { it.consents.isNotEmpty() }
        s.deleteThread(st.currentThreadId!!)
        sending.join()
        assertTrue(s.current.consents.isEmpty())
        assertTrue(r.tools.sentResults.all { it == "{\"error\":\"user_declined\"}" })
    }

    @Test fun withoutACalendarTheFreeTimeToolIsNotOfferedAndOfflineNoToolIsUsed() = runTest {
        val r = rig()
        val s = Harness.session(r.services, backgroundScope)
        s.startReview(SAMPLE, TaskKind.Meeting)
        val sending = launch { s.send() }
        val cards = s.state.first { it.consents.isNotEmpty() }.consents
        assertEquals(listOf(ToolName.TODAY_CONTEXT), cards.map { it.tool })
        assertEquals(listOf(ToolName.TODAY_CONTEXT, ToolName.GET_ENTITY_ROLE), r.tools.declarations[0].map { it.name })
        s.answerConsent(cards[0].id, ConsentDecision.ALLOW)
        sending.join()

        val off = rig(online = false)
        val s2 = Harness.session(off.services, backgroundScope)
        s2.startReview(SAMPLE, TaskKind.Meeting)
        assertTrue(s2.send())
        assertTrue(off.tools.received.isEmpty())
        assertTrue((s2.current.threads.first().turns.last() as Turn.Assistant).tools.isEmpty())
    }

    @Test fun theCalendarKeepsOnlyBusyTimesIsEncryptedSurvivesAReloadAndCanBeRemoved() = runTest {
        val stores = Harness.stores()
        val r = rig(stores = stores)
        val s = Harness.session(r.services, backgroundScope)
        assertFalse(s.importCalendar("not a calendar"))
        assertNull(s.current.calendar)
        val ics = "BEGIN:VCALENDAR\nBEGIN:VEVENT\nUID:1\nDTSTART:20261123T100000Z\nDTEND:20261123T110000Z\nSUMMARY:Lunch with Raj Patel\nLOCATION:14 Elm St\nEND:VEVENT\nEND:VCALENDAR"
        assertTrue(s.importCalendar(ics))
        assertEquals(1, s.current.calendar!!.events)
        assertFalse(s.current.calendar!!.sample)
        val onDisk = stores.store.dir.listFiles().orEmpty().joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }
        for (leak in listOf("Raj", "Elm", "Lunch", "DTSTART")) assertFalse(onDisk.contains(leak), "$leak is not on disk in the clear")
        val kept = kotlinx.serialization.json.Json.encodeToString(app.airlock.android.store.StoredCalendar.serializer(), stores.loadCalendar()!!)
        for (leak in listOf("Raj", "Elm", "Lunch")) assertFalse(kept.contains(leak), "$leak was never kept")

        val again = Harness.session(r.services, backgroundScope)
        assertEquals(1, again.current.calendar!!.events)
        again.removeCalendar()
        assertNull(again.current.calendar)
        assertNull(stores.loadCalendar())

        again.useSampleCalendar()
        assertTrue(again.current.calendar!!.sample)
        again.deleteEverything()
        assertNull(again.current.calendar)
        assertNull(Harness.session(r.services, backgroundScope).current.calendar)
    }

    // MARK: The function-calling engine over the SDK seam

    private class ToolCaller(val failFirstModel: Boolean = false, val onDevice: Boolean = false) : ModelCaller {
        class Opened(val model: String, val system: String, val declarations: List<ToolDeclaration>)
        val opened = ArrayList<Opened>()
        val sentTexts = ArrayList<String>()
        val results = ArrayList<List<ToolResultOut>>()
        override suspend fun status() = PhoneAvailability.UNAVAILABLE
        override suspend fun onDevice(text: String, options: PhoneOptions): Piece = error("tools never run on device")
        override suspend fun once(mode: EngineMode, model: String, text: String, system: String?, maxOutputTokens: Int?): Piece = error("not a tool call")
        override fun stream(mode: EngineMode, model: String, text: String, system: String?, maxOutputTokens: Int?): Flow<Piece> = emptyFlow()
        override fun toolSession(model: String, system: String, declarations: List<ToolDeclaration>, maxOutputTokens: Int?): ToolSession {
            opened.add(Opened(model, system, declarations))
            val first = opened.size == 1
            return object : ToolSession {
                override suspend fun send(text: String): ToolReply {
                    if (failFirstModel && first) throw IOException("503 with secret text")
                    sentTexts.add(text)
                    return ToolReply("", listOf(ToolCall("id-1", "today_context", emptyMap())), onDevice)
                }

                override suspend fun respond(results: List<ToolResultOut>): ToolReply {
                    this@ToolCaller.results.add(results)
                    return ToolReply("Hi [[PERSON_1]].", emptyList(), false)
                }
            }
        }
    }

    private val gate = EgressGate(PatternDetector(), emptyList())
    private val sealed = gate.seal(SealDraft("Can we meet next week?", emptyList(), emptyList(), EntityMap(), emptyList(), emptySet(), emptySet()))
    private val task = TaskSpec("task.reply.v1", "Draft a reply.", 1500)

    @Test fun theToolChatSendsOnlySealedTextAndSealedResultsAndFallsBackOnlyOnTheFirstTurn() = runTest {
        val config = AppConfig()
        val caller = ToolCaller(failFirstModel = true)
        val engine = assertNotNull(HybridEngines(caller, config, PromptLibrary(), { true }).tools(AnswerQuality.AUTO))
        assertEquals(Route.CLOUD_ONLY, engine.route)
        val chat = engine.chat(Tools.ALL.map { it.declaration }, "ADDENDUM")
        val turn = chat.send(sealed, task, null)
        assertEquals(listOf(config.modelCloudDeep, config.modelCloudFallback), caller.opened.map { it.model })
        assertEquals(config.modelCloudFallback, turn.modelVersion)
        assertEquals("today_context", turn.calls.single().name)
        assertTrue(caller.opened.all { it.system.endsWith("\n\nADDENDUM") && it.declarations.size == 3 })
        assertTrue(caller.sentTexts.single().contains(sealed.value))

        val result = SealedToolResponse("id-1", "today_context", gate.sealToolResult("{\"today\":\"2026-11-30\"}", EntityMap()))
        val answer = chat.respond(listOf(result))
        assertEquals("Hi [[PERSON_1]].", answer.text)
        assertEquals(listOf(ToolResultOut("id-1", "today_context", "{\"today\":\"2026-11-30\"}")), caller.results.single())
        assertEquals(2, caller.opened.size, "later turns stay on the chat that started")
    }

    @Test fun aToolTurnThatDidNotComeFromTheCloudIsRejectedAndRespondNeedsSendFirst() = runTest {
        val engine = HybridEngines(ToolCaller(onDevice = true), AppConfig(), PromptLibrary(), { true }).tools(AnswerQuality.AUTO)
        assertEquals(EngineErrorCode.OTHER, assertFailsWith<EngineError> { engine.chat(emptyList(), "").send(sealed, task, null) }.code)
        assertFailsWith<EngineError> { engine.chat(emptyList(), "").respond(emptyList()) }
    }
}
