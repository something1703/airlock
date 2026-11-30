package app.airlock.android.session

import app.airlock.android.AppConfig
import app.airlock.android.engines.DemoEngines
import app.airlock.android.store.AirlockStores
import app.airlock.android.store.EncryptedStore
import app.airlock.android.store.SoftwareKeyProvider
import app.airlock.core.AnswerPreference
import app.airlock.core.DialPreset
import app.airlock.core.EngineProvider
import app.airlock.core.PatternDetector
import app.airlock.core.PhoneAvailability
import app.airlock.core.PrivacyCategory
import app.airlock.core.PromptLibrary
import app.airlock.core.VaultEntry
import kotlinx.coroutines.CoroutineScope
import java.nio.file.Files

/** Shared set-up for the session tests of the FX-10 features: demo engines, a temp encrypted store, the sample Vault. */
object Harness {
    const val SAMPLE = "Hi Raj, the heater at 14 Elm St, Apt 3B has been broken since Oct 28. I work nights at Mercy General Hospital. " +
        "You can reach me on 312-555-0147. Thanks, Maya Chen"
    val RAW = listOf("Raj", "Maya", "Elm", "312-555", "Mercy")

    fun stores(): AirlockStores = AirlockStores(EncryptedStore(Files.createTempDirectory("airlock").toFile(), SoftwareKeyProvider()))

    fun services(
        engines: EngineProvider = DemoEngines.provider(pace = false),
        stores: AirlockStores = stores(),
        prefs: Prefs = Prefs(DialPreset.BALANCED, AnswerPreference.BEST, onboarded = true),
        config: AppConfig = AppConfig(),
        availability: PhoneAvailability = PhoneAvailability.AVAILABLE,
        sync: app.airlock.core.SealedSync? = null,
    ): Services = Services(
        config, PromptLibrary(), PatternDetector(), engines, stores, MemoryPrefsStore(prefs), AppMode.DEMO, DemoReason.REQUESTED, availability = { availability }, sync = sync,
    )

    val VAULT = listOf(
        VaultEntry("me", "Maya Chen", listOf("Maya"), PrivacyCategory.PERSON, "me", true),
        VaultEntry("raj", "Raj Patel", listOf("Raj"), PrivacyCategory.PERSON, "my landlord", false),
    )

    suspend fun session(svc: Services, scope: CoroutineScope): AirlockSession {
        val s = AirlockSession(svc, scope)
        s.load()
        if (s.current.vault.isEmpty()) s.saveVault(VAULT)
        return s
    }
}
