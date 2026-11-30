package app.airlock.android.session

import app.airlock.android.engines.DemoEngines
import app.airlock.android.sync.MemorySync
import app.airlock.core.AnswerPreference
import app.airlock.core.AnswerQuality
import app.airlock.core.DialPreset
import app.airlock.core.EngineProvider
import app.airlock.core.MockSealedEngine
import app.airlock.core.Route
import app.airlock.core.SealedEngine
import app.airlock.core.TaskKind
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** F-52: sealed-history backup. Port of `web/tests/sync.test.ts` (INV-7: the backup is exactly what already left). */
class BackupTest {
    /** Lets the best-effort backup coroutine (launched in the session scope, never awaited) run. */
    private suspend fun TestScope.settle() {
        advanceUntilIdle()
        yield()
    }

    private val names = listOf("Raj Patel", "Maya Chen", "Priya Natarajan", "Daniel Okafor")
    private val places = listOf("14 Elm St, Apt 3B", "22 Baker Street", "9 Rue Cler")
    private val phones = listOf("312-555-0147", "415-555-0199")

    private suspend fun TestScope.session(
        sync: MemorySync = MemorySync(), backup: Boolean = true, preference: AnswerPreference = AnswerPreference.BEST, engines: EngineProvider = DemoEngines.provider(pace = false),
    ): Pair<AirlockSession, MemorySync> {
        val svc = Harness.services(engines, prefs = Prefs(DialPreset.BALANCED, preference, onboarded = true, backup = backup), sync = sync)
        val s = AirlockSession(svc, backgroundScope)
        s.load()
        s.saveVault(names.mapIndexed { i, n -> app.airlock.core.VaultEntry("v$i", n, listOf(n.split(" ")[0]), app.airlock.core.PrivacyCategory.PERSON, null, i == 1) })
        return s to sync
    }

    @Test fun propertyTheBackupIsExactlyWhatAlreadyLeftNoVaultNameOrProtectedDetailEver() = runTest {
        val r = Random(20261117)
        repeat(15) {
            val (s, fake) = session()
            val name = names.random(r)
            val place = places.random(r) // may be missed by the scripted demo model; then it legitimately left
            val phone = phones.random(r)
            val text = "Hi ${name.split(" ")[0]}, about $place: call $phone. ${"Thanks ".repeat(r.nextInt(0, 4))}${names.random(r)}"
            val task = listOf(TaskKind.Help, TaskKind.Reply("polite"), TaskKind.Questions).random(r)
            s.startReview(text, task)
            assertTrue(s.send())
            settle()
            val blob = fake.batches.toString() + fake.batches.flatMap { b -> b.turns.map { it.dto.fields() } + b.receipts.map { it.fields() } + listOf(b.thread.fields()) }
            assertTrue(fake.batches.isNotEmpty())
            // 1. Vault names and pattern-protected details never appear.
            for (raw in names.flatMap { it.split(" ") } + phone) assertFalse(blob.contains(raw), raw)
            assertFalse(blob.contains("outboundText"))
            assertFalse(blob.contains("restored", ignoreCase = true))
            // 2. The backup is exactly what already left: user turn text + legend == the receipt's outbound text.
            val receipts = s.ledger.receipts.associate { it.id to it.outboundText }
            for (b in fake.batches) for (t in b.turns.filter { it.dto.role == "user" }) {
                val sent = assertNotNull(receipts[t.dto.receiptId])
                assertEquals(sent, if (t.dto.legend != null) "${t.dto.sealedText}\n\n${t.dto.legend}" else t.dto.sealedText)
            }
            // 3. Every protected entity's real value is absent (surface forms too).
            for (e in s.current.threads.first().entities.sorted()) if (e.action.mustNotEgress) for (form in listOf(e.canonical) + e.surfaceForms.filter { it.length >= 3 }) {
                assertFalse(blob.contains(form), form)
            }
        }
    }

    @Test fun onlyTurnsThatAlreadyWentToGeminiAreBackedUpOnDeviceAnswersStayOnTheDevice() = runTest {
        val (s, fake) = session(preference = AnswerPreference.PHONE_ONLY)
        s.startReview("Summarise: Raj fixed the heater at 14 Elm St.", TaskKind.Summary)
        s.send()
        settle()
        assertTrue(s.ledger.receipts.isEmpty())
        assertTrue(fake.batches.isEmpty())
    }

    @Test fun theSwitchIsRespectedAndDeletesFollowTheUsersIntent() = runTest {
        val (off, offSync) = session(backup = false)
        off.startReview("Hi Raj, the heater at 14 Elm St is broken.", TaskKind.Help)
        off.send()
        settle()
        assertTrue(offSync.batches.isEmpty())

        val (on, sync) = session()
        on.startReview("Hi Raj, the heater at 14 Elm St is broken.", TaskKind.Help)
        on.send()
        settle()
        val b = sync.batches.last()
        assertEquals(listOf("000-user", "001-assistant"), b.turns.map { it.id })
        assertEquals(on.ledger.receipts.last().id, b.receipts.single().id)
        assertTrue(b.appVersion.startsWith("android-") && b.appVersion.length <= 40)

        // A follow-up writes only new turns after the first (the first is immutable in the rules), with deterministic ids.
        val id = on.current.currentThreadId!!
        on.startReview("And what about the rent for Daniel Okafor?", TaskKind.Help, id)
        on.send()
        settle()
        assertEquals(listOf("000-user", "001-assistant", "002-user", "003-assistant"), sync.batches.last().turns.map { it.id })

        on.deleteThread(id)
        settle()
        assertEquals(listOf(id), sync.deletedThreads)
        on.deleteEverything()
        settle()
        assertEquals(1, sync.wipes)
    }

    @Test fun aFailingBackupNeverBreaksTheAnswerAndDoesNotBlockIt() = runTest {
        val failing = object : app.airlock.core.SealedSync {
            override suspend fun push(batch: app.airlock.core.SyncBatch) = throw java.io.IOException("offline")
            override suspend fun deleteThread(threadId: String) = throw java.io.IOException("offline")
            override suspend fun deleteAll() = throw java.io.IOException("offline")
        }
        val svc = Harness.services(sync = failing)
        val s = Harness.session(svc, backgroundScope)
        s.startReview(Harness.SAMPLE, TaskKind.Help)
        assertTrue(s.send())
        settle()
        val answer = s.current.threads.first().turns.last() as Turn.Assistant
        assertEquals(Turn.Status.DONE, answer.status)
        s.deleteEverything()
        settle()
        assertTrue(s.current.threads.isEmpty())
    }

    @Test fun aReplyWhereGeminiWroteAGuessedRealDetailIsNotBackedUp() = runTest {
        val demo = DemoEngines.provider(pace = false)
        val engines = object : EngineProvider {
            override val phone = demo.phone
            override fun sealed(route: Route, quality: AnswerQuality): SealedEngine =
                MockSealedEngine(route, "gemini-demo") { _, _ -> "Dear Raj Patel, I will call you about the heater." }
        }
        val (s, fake) = session(engines = engines)
        s.startReview(Harness.SAMPLE, TaskKind.Reply("firm"))
        assertTrue(s.send())
        settle()
        val answer = s.current.threads.first().turns.last() as Turn.Assistant
        assertTrue(answer.outcome!!.fidelity.guessedEntities.isNotEmpty(), "the demo reply names a protected person")
        assertTrue(s.ledger.receipts.isNotEmpty(), "it did go to Gemini, so there is a receipt")
        assertTrue(fake.batches.isEmpty(), "but its answer is not backed up")
    }

    @Test fun backupCoversOnlyDtosBuiltFromSealedTextNeverTheRawTurn() {
        // Compile-time guard in spirit: the batch builder has no access path to Turn.User.raw. Read the source to be sure.
        val src = java.io.File(app.airlock.android.repoRoot, "android/app/src/main/kotlin/app/airlock/android/session/Backup.kt").readText()
        assertFalse(Regex("\\.raw\\b|\\.display\\b|outboundText|\\.restored|\\.text\\b|entities").containsMatchIn(src.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")))
    }

    /** The DTO field names are exactly what `firebase/firestore.rules` allows (the rules are not changed by this port). */
    @Test fun dtoFieldsMatchTheFirestoreRulesAllowLists() = runTest {
        val rules = java.io.File(app.airlock.android.repoRoot, "firebase/firestore.rules").readText()
        fun allowed(vararg path: String): Set<String> {
            val at = path.fold(0) { from, p -> rules.indexOf("match /$p", from).also { assertTrue(it >= 0, p) } }
            return Regex("hasOnly\\(\\[([^\\]]*)\\]\\)").find(rules, at)!!.groupValues[1].split(",").map { it.trim().trim('\'') }.toSet()
        }
        val (s, fake) = session()
        s.startReview("Hi Raj, the heater at 14 Elm St is broken.", TaskKind.Help)
        s.send()
        settle()
        val b = fake.batches.last()
        assertEquals(allowed("threads"), b.thread.fields().keys)
        assertEquals(allowed("threads", "turns"), b.turns.first { it.dto.legend != null }.dto.fields().keys)
        assertTrue(b.turns.first { it.dto.role == "assistant" }.dto.fields().keys.all { it in allowed("threads", "turns") })
        assertEquals(allowed("receipts"), b.receipts.single().fields().keys)
    }
}
