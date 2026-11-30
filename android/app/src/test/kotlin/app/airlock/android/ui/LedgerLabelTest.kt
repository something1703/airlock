package app.airlock.android.ui

import app.airlock.android.ui.screens.repeatedSeqs
import app.airlock.core.ArmorStatus
import app.airlock.core.Receipt
import app.airlock.core.Route
import kotlin.test.Test
import kotlin.test.assertEquals

/** Web Ledger.tsx `repeat`: a receipt whose sealed text equals an earlier receipt's is "asked again", whatever the list order. */
class LedgerLabelTest {
    private fun receipt(seq: Int, sha: String) = Receipt(
        "rcpt_$seq", seq, "2026-11-21T10:14:03Z", "t", Route.CLOUD_FIRST, "model", sha, 10, emptyMap(), true, emptyList(), ArmorStatus.PASS, emptyMap(), "", "",
    )

    @Test fun onlyLaterReceiptsWithTheSameSealedTextAreRepeats() {
        val receipts = listOf(receipt(1, "a"), receipt(2, "b"), receipt(3, "a"), receipt(4, "a"), receipt(5, "c"))
        assertEquals(setOf(3, 4), repeatedSeqs(receipts))
        assertEquals(setOf(3, 4), repeatedSeqs(receipts.reversed()))
        assertEquals(emptySet(), repeatedSeqs(emptyList()))
    }
}
