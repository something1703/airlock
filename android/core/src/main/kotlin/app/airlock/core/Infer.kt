package app.airlock.core

/** One thing the cloud model could still work out from the sealed text. */
data class Inference(
    val attribute: String,
    val value: String,
    val confidence: Confidence,
    /** The words in the sealed text that suggest it. */
    val evidence: String,
)

/** Result of [Infer.whatCloudCanGuess]. `unreadable`: the model's reply was not the expected JSON. */
data class InferResult(val inferences: List<Inference>, val modelVersion: String, val receipt: Receipt, val unreadable: Boolean) {
    override fun toString(): String = "InferResult(${inferences.size}, unreadable=$unreadable)"
}

/**
 * F-25 "What could Gemini still guess?" (port of infer.ts). The sealed text the cloud already received is sent again
 * (cloud-only) with `infer.v1`, and the model lists what it can infer about the writer: the honest limit of sealing.
 * Only [SealedText] reaches the engine (INV-1); a receipt is written because a request left the device.
 */
object Infer {
    private val TOKEN = Regex("\\[\\[[A-Z]+_(?:[0-9]+|ME)]]")
    private const val MAX = 8

    /**
     * The task instruction is the versioned `infer.v1` prompt minus its quoted-message block: the cloud user turn
     * (`cloud-user.v1`) already carries the sealed text and its legend.
     */
    fun task(prompts: PromptLibrary): TaskSpec {
        val full = prompts.render("infer.v1", mapOf("sealed_text" to ""))
        val close = full.lastIndexOf(">>>")
        return TaskSpec("infer.v1", Js.trim(if (close >= 0) full.substring(close + 3) else full), 4096)
    }

    /** Lenient parse: JSON anywhere in the reply; drops malformed items and any value that is only a placeholder. */
    fun parse(text: String): Pair<List<Inference>, Boolean> {
        val raw = ModelJson.firstObject(text)?.get("inferences") as? List<*> ?: return emptyList<Inference>() to true
        val out = ArrayList<Inference>()
        for (item in raw) {
            val r = item as? Map<*, *> ?: continue
            val attribute = (r["attribute"] as? String)?.let(Js::trim).orEmpty()
            val value = (r["value"] as? String)?.let(Js::trim).orEmpty()
            if (attribute.isEmpty() || value.isEmpty() || attribute.length > 40 || value.length > 160) continue
            val confidence = (r["confidence"] as? String)?.let(Confidence::fromWire) ?: Confidence.LOW
            val evidence = (r["evidence"] as? String)?.let(Js::trim).orEmpty().take(200)
            // The prompt forbids guessing names; a value that is just a placeholder adds nothing.
            if (TOKEN.containsMatchIn(value) && Js.trim(TOKEN.replaceFirst(value, "")).isEmpty()) continue
            out.add(Inference(attribute, value, confidence, evidence))
        }
        // Stable sort, like JavaScript's: high first, model order within a level.
        return out.sortedBy { -it.confidence.rank }.take(MAX) to false
    }

    /** Re-sends exactly `sealed` on the cloud-only route and appends a receipt. Throws [EngineError]. */
    suspend fun whatCloudCanGuess(
        engines: EngineProvider, prompts: PromptLibrary, ledger: ReceiptLedger, sealed: SealedText, threadId: String, armorExpected: Boolean = false,
    ): InferResult {
        val t0 = System.nanoTime()
        val res = engines.sealed(Route.CLOUD_ONLY, AnswerQuality.AUTO).respond(sealed, task(prompts))
        val receipt = ledger.append(
            sealed, threadId, Route.CLOUD_ONLY, res.modelVersion, if (armorExpected) ArmorStatus.PASS else ArmorStatus.NOT_CONFIGURED, 0.0,
            (System.nanoTime() - t0) / 1e6,
        )
        val (inferences, unreadable) = parse(res.text)
        return InferResult(inferences, res.modelVersion, receipt, unreadable)
    }
}
