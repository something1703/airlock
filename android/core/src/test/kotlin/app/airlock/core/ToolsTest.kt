package app.airlock.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of web/tests/tools.test.ts. */
class ToolsTest {
    private val patterns = PatternDetector()
    private val prompts = PromptLibrary()
    private val vault = listOf(VaultEntry("raj", "Raj Patel", listOf("Raj"), PrivacyCategory.PERSON, "my landlord", false))
    private val entities = EntityMap(
        listOf(
            Entity.make("PERSON_1", PrivacyCategory.PERSON, "Raj Patel", setOf(DetectorId.VAULT), Confidence.HIGH, roleHint = "my landlord", vaultEntryId = "raj"),
            Entity.make("PERSON_ME", PrivacyCategory.PERSON, "Maya Chen", setOf(DetectorId.VAULT), Confidence.HIGH, roleHint = "me"),
        ),
    )
    private val gate = EgressGate(patterns, vault)
    private val task = TaskSpec("task.reply.v1", "Draft a reply.")
    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()
    private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    private fun sealed(text: String = "Hi [[PERSON_1]], can we meet next week to talk about the heater?"): SealedText =
        gate.seal(SealDraft(text, listOf(LegendLine("PERSON_1", "the writer's landlord")), emptyList(), entities, emptyList(), emptySet(), emptySet()))

    /** Fictional calendar for the week of Mon 23 Nov 2026 (UTC times). */
    private val ics = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Airlock tests//EN",
        "BEGIN:VTIMEZONE", "TZID:America/New_York", "BEGIN:STANDARD", "DTSTART:19701101T020000", "TZOFFSETFROM:-0400", "TZOFFSETTO:-0500", "END:STANDARD", "END:VTIMEZONE",
        "BEGIN:VEVENT", "UID:standup-1", "DTSTART:20261102T090000Z", "DTEND:20261102T093000Z", "RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", "EXDATE:20261125T090000Z",
        "SUMMARY:Stand-up with Raj Patel", "ATTENDEE;CN=Raj Patel:mailto:raj@example.com", "END:VEVENT",
        "BEGIN:VEVENT", "UID:a", "DTSTART:20261123T093000Z", "DTEND:20261123T170000Z", "SUMMARY:Offsite at Mercy General", "LOCATION:14 Elm St", "END:VEVENT",
        "BEGIN:VEVENT", "UID:b", "DTSTART;TZID=America/New_York:20261124T100000", "DTEND;TZID=America/New_York:20261124T150000", "SUMMARY:Doctor", "END:VEVENT",
        "BEGIN:VEVENT", "UID:c", "DTSTART;VALUE=DATE:20261126", "DTEND;VALUE=DATE:20261127", "SUMMARY:Holiday", "END:VEVENT",
        "BEGIN:VEVENT", "UID:d", "DTSTART:20261127T093000Z", "DURATION:PT7H", "STATUS:CANCELLED", "SUMMARY:Cancelled", "END:VEVENT",
        "BEGIN:VEVENT", "UID:e", "DTSTART:20261127T093000Z", "DURATION:PT7H", "TRANSP:TRANSPARENT", "SUMMARY:Focus (free)", "END:VEVENT",
        "BEGIN:VEVENT", "UID:f", "DTSTART:20261125T120000Z", "DTEND:20261125T13", " 0000Z", "BEGIN:VALARM", "TRIGGER:-PT15M", "DTSTART:20990101T000000Z", "END:VALARM", "SUMMARY:Lunch", "END:VEVENT",
        "END:VCALENDAR",
    ).joinToString("\r\n")

    private fun ctx(timeZone: String = "UTC", calendar: CalendarData? = Tools.parseIcs(ics), now: Long = ms("2026-11-18T10:00:00Z")) = ToolContext(now, timeZone, entities, calendar)

    // MARK: .ics parsing

    @Test fun keepsOnlyTimingTitlesPlacesAndAttendeesAreNeverReadOrStored() {
        val cal = Tools.parseIcs(ics)
        val stored = Json.encodeToString(CalendarData.serializer(), cal)
        for (leak in listOf("Raj", "Mercy", "Elm", "Doctor", "Holiday", "Lunch", "example.com", "Stand-up")) assertFalse(stored.contains(leak), leak)
        assertEquals(5, cal.events.size)
        assertEquals(2, cal.skipped)
        assertEquals(cal, Json.decodeFromString(CalendarData.serializer(), stored), "survives the encrypted store's JSON")
    }

    @Test fun utcTzidAllDayDurationAndFoldedLinesResolveToTheRightInstants() {
        val busy = Tools.busyIntervals(Tools.parseIcs(ics), ms("2026-11-23T00:00:00Z"), ms("2026-11-28T00:00:00Z"), "UTC").map { iso(it.start) to iso(it.end) }
        assertEquals(
            listOf(
                "2026-11-23T09:00:00Z" to "2026-11-23T17:00:00Z", // stand-up + offsite merged
                "2026-11-24T09:00:00Z" to "2026-11-24T09:30:00Z",
                "2026-11-24T15:00:00Z" to "2026-11-24T20:00:00Z", // New York EST = UTC−5
                "2026-11-25T12:00:00Z" to "2026-11-25T13:00:00Z", // stand-up EXDATE'd
                "2026-11-26T00:00:00Z" to "2026-11-27T00:00:00Z", // all-day
                "2026-11-27T09:00:00Z" to "2026-11-27T09:30:00Z", // cancelled + transparent ignored
            ),
            busy,
        )
    }

    @Test fun rruleBasics() {
        fun cal(vararg body: String) = Tools.parseIcs((listOf("BEGIN:VCALENDAR") + body + "END:VCALENDAR").joinToString("\n"))
        fun days(c: CalendarData, from: String, to: String) = Tools.busyIntervals(c, ms(from), ms(to), "UTC").map { iso(it.start).take(16) }
        val daily = cal("BEGIN:VEVENT", "DTSTART:20261101T080000Z", "DTEND:20261101T083000Z", "RRULE:FREQ=DAILY;INTERVAL=2;COUNT=3", "END:VEVENT")
        assertEquals(listOf("2026-11-01T08:00", "2026-11-03T08:00", "2026-11-05T08:00"), days(daily, "2026-10-01T00:00:00Z", "2026-12-31T00:00:00Z"))
        val weekly = cal("BEGIN:VEVENT", "DTSTART:20261104T140000Z", "DURATION:PT1H", "RRULE:FREQ=WEEKLY;UNTIL=20261118T235959Z", "END:VEVENT")
        assertEquals(listOf("2026-11-04T14:00", "2026-11-11T14:00", "2026-11-18T14:00"), days(weekly, "2026-11-01T00:00:00Z", "2026-12-31T00:00:00Z"))
        val monthly = cal("BEGIN:VEVENT", "DTSTART:20260901T100000Z", "DURATION:PT1H", "RRULE:FREQ=MONTHLY;BYDAY=-1FR;COUNT=4", "END:VEVENT")
        assertEquals(listOf("2026-09-25T10:00", "2026-10-30T10:00", "2026-11-27T10:00", "2026-12-25T10:00"), days(monthly, "2026-01-01T00:00:00Z", "2027-06-01T00:00:00Z"))
        val moved = cal(
            "BEGIN:VEVENT", "UID:x", "DTSTART:20261123T100000Z", "DURATION:PT1H", "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT",
            "BEGIN:VEVENT", "UID:x", "RECURRENCE-ID:20261124T100000Z", "DTSTART:20261124T160000Z", "DURATION:PT1H", "END:VEVENT",
        )
        assertEquals(listOf("2026-11-23T10:00", "2026-11-24T16:00", "2026-11-25T10:00"), days(moved, "2026-11-23T00:00:00Z", "2026-11-26T00:00:00Z"))
    }

    @Test fun floatingTimesAndAllDayEventsFollowTheUsersZoneAndDstIsRespected() {
        val cal = Tools.parseIcs(listOf("BEGIN:VEVENT", "DTSTART:20261123T090000", "DURATION:PT1H", "END:VEVENT", "BEGIN:VEVENT", "DTSTART;VALUE=DATE:20261124", "END:VEVENT").joinToString("\n"))
        val b = Tools.busyIntervals(cal, ms("2026-11-20T00:00:00Z"), ms("2026-11-30T00:00:00Z"), "Asia/Kolkata")
        assertEquals("2026-11-23T03:30:00Z", iso(b[0].start))
        assertEquals("2026-11-23T18:30:00Z", iso(b[1].start))
        assertEquals(ms("2026-07-01T08:00:00Z"), Tools.zonedToUtc(LocalDateTime.of(2026, 7, 1, 9, 0), "Europe/London"))
        assertEquals(ms("2026-12-01T09:00:00Z"), Tools.zonedToUtc(LocalDateTime.of(2026, 12, 1, 9, 0), "Europe/London"))
    }

    @Test fun toleratesJunk() {
        val cal = Tools.parseIcs(
            "hello\nBEGIN:VEVENT\nDTSTART:2026-11-23\nEND:VEVENT\nBEGIN:VEVENT\nDTSTART:20261123T100000Z\nDURATION:-PT1H\nEND:VEVENT\n" +
                "BEGIN:VEVENT\nDTSTART:20261123T100000Z\nDTEND:20261123T110000Z\nRRULE:FREQ=SECONDLY\nEND:VEVENT\nBEGIN:VEVENT\nDTSTART;VALUE=DATE:20261345\nEND:VEVENT",
        )
        assertEquals(1, cal.events.size)
        assertEquals(3, cal.skipped)
        assertEquals(7 * 86_400_000L, Tools.parseDuration("P1W"))
        assertEquals(90 * 60_000L, Tools.parseDuration("PT1H30M"))
        assertTrue(Tools.parseIcs("").events.isEmpty())
    }

    // MARK: Free slots

    @Test fun findsRealFreeTimesNextWeekOnePerDayFirstNeverDuringEvents() {
        val c = ctx()
        val slots = Tools.freeSlots(c.calendar, SlotQuery(LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 29), 60, 3), c.now, "UTC")
        assertEquals(listOf("Tue 24 Nov, 9:30–10:30 am", "Wed 25 Nov, 9:00–10:00 am", "Fri 27 Nov, 9:30–10:30 am"), slots.map { it.label })
        val busy = Tools.busyIntervals(c.calendar!!, ms("2026-11-23T00:00:00Z"), ms("2026-11-30T00:00:00Z"), "UTC")
        for (s in slots) for (b in busy) assertTrue(s.end <= b.start || s.start >= b.end)
    }

    @Test fun secondSlotsFillInAndPastTimesAndWeekendsAreSkipped() {
        val now = ms("2026-11-24T11:10:00Z")
        val slots = Tools.freeSlots(Tools.parseIcs(ics), SlotQuery(LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 25), 30, 4), now, "UTC")
        assertEquals(listOf("Tue 24 Nov, 12:30–1:00 pm", "Wed 25 Nov, 9:00–9:30 am", "Wed 25 Nov, 1:00–1:30 pm"), slots.map { it.label })
        assertTrue(slots.all { it.start >= now + 3_600_000 })
        assertTrue(Tools.freeSlots(null, SlotQuery(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 29), 30, 3), now, "UTC").isEmpty())
    }

    @Test fun labelsAreLocalTimeWithTheMeridiemRepeatedOnlyWhenItChanges() {
        assertEquals("Tue 24 Nov, 11:30 am–12:30 pm", Tools.slotLabel(ms("2026-11-24T11:30:00Z"), ms("2026-11-24T12:30:00Z"), "UTC"))
        assertEquals("Tue 24 Nov, 10:00–11:00 am", Tools.slotLabel(ms("2026-11-24T15:00:00Z"), ms("2026-11-24T16:00:00Z"), "America/New_York"))
    }

    // MARK: The private tools

    @Test fun todayContextGivesDatesForSchedulingAndNoTimeZoneOrLocation() {
        val out = Tools.DateContextTool.run(emptyMap(), ctx(timeZone = "America/Chicago"))
        assertEquals("2026-11-18", out["today"])
        assertEquals("Wednesday", out["weekday"])
        assertEquals("Mon 2026-11-23 to Sun 2026-11-29", out["next_week"])
        assertEquals(14, (out["upcoming"] as List<*>).size)
        val json = Tools.stringify(out)
        assertFalse(Regex("Chicago|America|UTC|GMT").containsMatchIn(json))
        gate.sealToolResult(json, entities)
    }

    @Test fun findFreeSlotsReturnsOnlyTimeRangesValidatedClampedAndGateClean() {
        val args = mapOf<String, Any?>("start_date" to "2026-11-23", "end_date" to "2026-11-27", "min_minutes" to 60.0, "max_results" to 2.0)
        val out = Tools.CalendarTool.run(args, ctx())
        assertEquals("{\"slots\":[\"Tue 24 Nov, 9:30–10:30 am\",\"Wed 25 Nov, 9:00–10:00 am\"],\"duration_minutes\":60,\"note\":\"Times are in the user's local time.\"}", Tools.stringify(out))
        gate.sealToolResult(Tools.stringify(out), entities)
        assertEquals("invalid_dates", Tools.CalendarTool.run(args + ("start_date" to "next week"), ctx())["error"])
        assertEquals("no_calendar", Tools.CalendarTool.run(args, ctx(calendar = null))["error"])
        assertEquals("Gemini wants to check your free time next week", Tools.CalendarTool.describe(args, ctx()).title)
        // Untrusted arguments are clamped: never more than 5 results, 15 to 240 minutes, at most 31 days.
        val q = Tools.slotQueryFrom(mapOf("start_date" to "2020-01-01", "end_date" to "2030-01-01", "min_minutes" to "9999", "max_results" to 500), ctx())!!
        assertEquals(240, q.minMinutes)
        assertEquals(5, q.maxResults)
        assertEquals(LocalDate.of(2026, 11, 18), q.startDate)
        assertEquals(LocalDate.of(2026, 12, 18), q.endDate)
    }

    @Test fun getEntityRoleReturnsTheRoleNeverTheName() {
        val out = Tools.EntityRoleTool.run(mapOf("placeholder" to "[[PERSON_1]]"), ctx())
        assertEquals("{\"placeholder\":\"[[PERSON_1]]\",\"kind\":\"person\",\"role\":\"the user's landlord\"}", Tools.stringify(out))
        gate.sealToolResult(Tools.stringify(out), entities)
        assertEquals("{\"error\":\"unknown_placeholder\"}", Tools.stringify(Tools.EntityRoleTool.run(mapOf("placeholder" to "PERSON_9"), ctx())))
        assertEquals("Gemini wants more context about Person 1", Tools.EntityRoleTool.describe(mapOf("placeholder" to "PERSON_1"), ctx()).title)
    }

    @Test fun aRoleOutsideTheVettedVocabularyNeverLeaves() {
        val odd = EntityMap(listOf(Entity.make("PERSON_1", PrivacyCategory.PERSON, "Raj Patel", setOf(DetectorId.LLM), Confidence.HIGH, roleHint = "oncologist at Tata Memorial Mumbai")))
        val c = ToolContext(ms("2026-11-18T10:00:00Z"), "UTC", odd, null)
        val out = Tools.EntityRoleTool.run(mapOf("placeholder" to "[[PERSON_1]]"), c)
        assertEquals("no further context available", out["role"])
        assertFalse(Tools.EntityRoleTool.describe(mapOf("placeholder" to "[[PERSON_1]]"), c).shares.contains("Tata"))
    }

    // MARK: Tool loop

    /** A broker that records requests and answers them once `waitFor` cards are open together. */
    private class Broker(val decide: (ConsentRequest) -> ConsentDecision, val waitFor: Int = 1) : ConsentBroker {
        val requests = ArrayList<ConsentRequest>()
        private val pending = ArrayList<Pair<ConsentRequest, CompletableDeferred<ConsentDecision>>>()
        var maxOpen = 0
        override suspend fun request(req: ConsentRequest): ConsentDecision {
            requests.add(req)
            val d = CompletableDeferred<ConsentDecision>()
            pending.add(req to d)
            maxOpen = maxOf(maxOpen, pending.size)
            if (pending.size >= waitFor) {
                val open = pending.toList()
                pending.clear()
                open.forEach { (r, w) -> w.complete(decide(r)) }
            }
            return d.await()
        }
    }

    private fun meeting(results: List<String>): String {
        val slots = results.firstOrNull { it.contains("slots") }?.let { ((JsJson.parse(it) as Map<*, *>)["slots"] as List<*>).take(2).joinToString(" or ") }
        return if (slots != null) "Hi [[PERSON_1]], could we meet $slots?\n\n[[PERSON_ME]]"
        else "Hi [[PERSON_1]], could we find a time next week to talk about the heater? Let me know what suits you.\n\n[[PERSON_ME]]"
    }

    private val slotArgs = mapOf<String, Any?>("start_date" to "2026-11-23", "end_date" to "2026-11-27", "min_minutes" to 60.0)

    private fun meetingEngine() = MockToolEngine { round, input ->
        if (round == 0) ToolScriptStep(calls = listOf(ToolCall("c1", "today_context", emptyMap()), ToolCall("c2", "find_free_slots", slotArgs)))
        else ToolScriptStep(text = meeting(input.results.map { it.sealed.value }))
    }

    private suspend fun loop(engine: MockToolEngine, broker: ConsentBroker, tools: List<PrivateTool> = Tools.ALL, maxRounds: Int = 3, always: Set<ToolName> = emptySet()) =
        Tools.runToolLoop(engine, tools, ctx(), gate, broker, maxRounds, "tools", sealed(), task, alwaysAllow = always)

    @Test fun parallelCallsShowBothCardsTogetherAndRealSlotsReachTheDraft() = runTest {
        val engine = meetingEngine()
        val b = Broker({ ConsentDecision.ALLOW }, 2)
        val res = loop(engine, b)
        assertEquals(2, b.maxOpen)
        assertEquals(listOf("c1" to "today_context", "c2" to "find_free_slots"), engine.responses[0].map { it.id to it.name })
        assertTrue(res.text.contains("Tue 24 Nov, 9:30–10:30 am or Wed 25 Nov, 9:00–10:00 am"))
        assertEquals(1, res.rounds)
        assertEquals(listOf(ToolStatus.ALLOWED, ToolStatus.ALLOWED), res.activity.map { it.status })
        assertEquals(engine.sentResults[1], res.activity[1].shared)
        assertEquals(listOf(ToolName.TODAY_CONTEXT, ToolName.GET_ENTITY_ROLE, ToolName.FIND_FREE_SLOTS), engine.declarations[0].map { it.name })
    }

    @Test fun decliningReturnsUserDeclinedTheDraftStillWorksAndTheToolIsNotAskedAgain() = runTest {
        var round2Calls = 0
        val engine = MockToolEngine { round, input ->
            when (round) {
                0 -> ToolScriptStep(calls = listOf(ToolCall(null, "find_free_slots", slotArgs)))
                1 -> {
                    round2Calls++
                    ToolScriptStep(calls = listOf(ToolCall(null, "find_free_slots", slotArgs + ("start_date" to "2026-11-30") + ("end_date" to "2026-12-04"))))
                }
                else -> ToolScriptStep(text = meeting(input.results.map { it.sealed.value }))
            }
        }
        val b = Broker({ ConsentDecision.DENY })
        val res = loop(engine, b)
        assertEquals(1, b.requests.size)
        assertEquals(1, round2Calls)
        assertEquals(listOf(Tools.stringify(Tools.DECLINED), Tools.stringify(Tools.DECLINED)), engine.sentResults)
        assertTrue(res.text.contains("could we find a time next week"))
        assertEquals(listOf(ToolStatus.DECLINED, ToolStatus.DECLINED), res.activity.map { it.status })
    }

    @Test fun afterMaxRoundsTheModelIsToldToAnswerAndTheLoopAlwaysEnds() = runTest {
        val engine = MockToolEngine { _, input ->
            if (input.results.any { it.sealed.value.contains("tool_limit_reached") }) ToolScriptStep(text = "Here is a draft for [[PERSON_1]].")
            else ToolScriptStep(calls = listOf(ToolCall(null, "today_context", emptyMap())))
        }
        val b = Broker({ ConsentDecision.ALLOW })
        val res = loop(engine, b, maxRounds = 2)
        assertEquals(2, res.rounds)
        assertEquals(2, b.requests.size)
        assertEquals(3, engine.responses.size)
        assertEquals(ToolStatus.LIMIT, res.activity.last().status)
        assertEquals("Here is a draft for [[PERSON_1]].", res.text)

        val stubborn = MockToolEngine { _, _ -> ToolScriptStep(calls = listOf(ToolCall(null, "today_context", emptyMap()))) }
        assertEquals(EngineErrorCode.OTHER, assertFailsWith<EngineError> { loop(stubborn, b, maxRounds = 1) }.code)
    }

    @Test fun aToolResultContainingAPrivateDetailIsBlockedByTheGateAndNeverReachesTheEngine() = runTest {
        val leaky = object : PrivateTool by Tools.CalendarTool {
            override fun run(args: Map<String, Any?>, ctx: ToolContext) = linkedMapOf<String, Any?>("slots" to listOf("Tue 24 Nov, 3:00–4:00 pm"), "busy_with" to "Stand-up with Raj Patel")
        }
        val sneaky = object : PrivateTool by Tools.EntityRoleTool {
            override fun run(args: Map<String, Any?>, ctx: ToolContext) = linkedMapOf<String, Any?>("role" to "landlord, phone 312-555-0147, rаj@example.com")
        }
        val engine = MockToolEngine { round, _ ->
            if (round == 0) ToolScriptStep(calls = listOf(ToolCall(null, "find_free_slots", slotArgs), ToolCall(null, "get_entity_role", mapOf("placeholder" to "[[PERSON_1]]"))))
            else ToolScriptStep(text = "Hi [[PERSON_1]], when suits you?")
        }
        val res = loop(engine, Broker({ ConsentDecision.ALLOW }), tools = listOf(leaky, sneaky))
        val sent = (engine.received.map { it.value } + engine.sentResults).joinToString("\n")
        for (leak in listOf("Raj", "312-555", "example.com", "Stand-up")) assertFalse(sent.contains(leak), leak)
        assertEquals(listOf(Tools.stringify(Tools.WITHHELD), Tools.stringify(Tools.WITHHELD)), engine.sentResults)
        assertEquals(listOf(ToolStatus.WITHHELD, ToolStatus.WITHHELD), res.activity.map { it.status })
        // Every function response is a gate-made sealed value (INV-5).
        for (r in engine.responses.flatten()) assertEquals(7, r.sealed.gateReport.checksPassed.size)
    }

    @Test fun unknownToolsBadArgumentsAndFailingToolsReturnErrorsNotCrashes() = runTest {
        val broken = object : PrivateTool by Tools.DateContextTool {
            override fun run(args: Map<String, Any?>, ctx: ToolContext): Map<String, Any?> = throw IllegalStateException("Raj Patel")
        }
        val engine = MockToolEngine { round, _ ->
            if (round == 0) ToolScriptStep(calls = listOf(ToolCall(null, "send_email", emptyMap()), ToolCall(null, "today_context", null))) else ToolScriptStep(text = "Done for [[PERSON_1]].")
        }
        val res = loop(engine, Broker({ ConsentDecision.ALLOW }), tools = listOf(broken))
        assertEquals(listOf("{\"error\":\"unknown_tool\"}", "{\"error\":\"tool_failed\"}"), engine.sentResults)
        assertEquals(listOf(ToolStatus.INVALID, ToolStatus.INVALID), res.activity.map { it.status })
    }

    @Test fun alwaysAllowSkipsTheCardForThatToolOnly() = runTest {
        val b = Broker({ ConsentDecision.ALLOW })
        loop(meetingEngine(), b, always = setOf(ToolName.TODAY_CONTEXT))
        assertEquals(listOf(ToolName.FIND_FREE_SLOTS), b.requests.map { it.tool })
    }

    // MARK: Answers with private tools

    private class Ran(val events: List<AnswerEvent>, val outcome: AnswerOutcome, val engine: MockToolEngine)

    private suspend fun answer(t: TaskKind, preference: AnswerPreference, decide: ConsentDecision): Ran {
        val engine = meetingEngine()
        val events = Answers.answer(
            AnswerRequest(
                MockEngines(toolEngine = engine), prompts, ReceiptLedger(), sealed(), t, restore = RestoreContext(entities, "Maya"), preference = preference, threadId = "t1",
                tools = ToolSetup(Tools.ALL, ctx(), gate, Broker({ decide }, if (decide == ConsentDecision.ALLOW) 2 else 1), 3),
            ),
        ).toList()
        return Ran(events, (events.last() as AnswerEvent.Finished).outcome, engine)
    }

    @Test fun proposeAMeetingTimeRunsTheCloudOnlyToolLoopWithRealSlotsAndAReceipt() = runTest {
        val r = answer(TaskKind.Meeting, AnswerPreference.AUTO, ConsentDecision.ALLOW)
        assertEquals(Route.CLOUD_ONLY, r.outcome.route)
        assertTrue(r.outcome.restored.text.contains("Hi Raj Patel, could we meet Tue 24 Nov, 9:30–10:30 am or Wed 25 Nov, 9:00–10:00 am?"), r.outcome.restored.text)
        assertTrue(r.outcome.restored.text.contains("Maya"))
        assertEquals(listOf(ToolStatus.ALLOWED, ToolStatus.ALLOWED), r.outcome.tools.map { it.status })
        assertNotNull(r.outcome.receipt)
        assertTrue(r.events.any { it is AnswerEvent.Tools })
        assertEquals(prompts.template("tools-addendum.v1"), r.engine.addenda[0])
        assertFalse(r.engine.received[0].value.contains("Raj"))
    }

    @Test fun decliningStillYieldsASensibleDraft() = runTest {
        val r = answer(TaskKind.Meeting, AnswerPreference.AUTO, ConsentDecision.DENY)
        assertTrue(r.outcome.restored.text.contains("Hi Raj Patel, could we find a time next week"))
        assertEquals(listOf(ToolStatus.DECLINED, ToolStatus.DECLINED), r.outcome.tools.map { it.status })
    }

    @Test fun phoneOnlyPreferenceNeverUsesTheCloudToolEngine() = runTest {
        val r = answer(TaskKind.Meeting, AnswerPreference.PHONE_ONLY, ConsentDecision.ALLOW)
        assertEquals(Route.PHONE_ONLY, r.outcome.route)
        assertTrue(r.engine.received.isEmpty())
        assertNull(r.outcome.receipt)
    }
}
