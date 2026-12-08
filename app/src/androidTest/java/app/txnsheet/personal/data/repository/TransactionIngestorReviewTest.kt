package app.txnsheet.personal.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.txnsheet.personal.data.local.FinanceData
import app.txnsheet.personal.data.local.TxnSheetDatabase
import app.txnsheet.personal.diagnostics.PrivacySafeDiagnostics
import app.txnsheet.personal.domain.Direction
import app.txnsheet.personal.domain.FinanceCalculator
import app.txnsheet.personal.domain.TransactionMethod
import app.txnsheet.personal.parsing.ParseContext
import app.txnsheet.personal.security.ReviewPayloadCrypto
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransactionIngestorReviewTest {
    private lateinit var database: TxnSheetDatabase
    private lateinit var ingestor: TransactionIngestor
    private val notification = ParseContext(
        sourcePackage = "com.example.messaging",
        sourceLabel = "Example Messenger",
        sourceIsKnown = true,
        captureTime = Instant.parse("2026-08-19T08:00:00Z"),
        notificationIdentity = "example-notification|1000",
    )

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, TxnSheetDatabase::class.java).build()
        ingestor = TransactionIngestor(
            database, ReviewPayloadCrypto(), PrivacySafeDiagnostics(database.diagnosticDao()),
            CategoryRuleResolver(database.categoryRuleDao()),
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun conflictingDirectionWithReferenceSurvivesReplayAndApproval() = runBlocking {
        val alert = "INR 100 debited and credited via UPI from BANK. Ref CONFLICT123."
        val result = ingestor.ingest(alert, notification)
        assertTrue("Expected an item in Review, got $result", result is IngestionResult.Saved)
        val saved = result as IngestionResult.Saved
        assertEquals(Destination.REVIEW, saved.destination)
        val id = saved.transactionId
        val pending = requireNotNull(database.transactionDao().byId(id))
        assertEquals("REVIEW", pending.status)
        assertNull(pending.direction)
        assertEquals("CONFLICT123", pending.referenceId)
        assertEquals(alert, ingestor.reviewPayload(id))
        assertEquals(0L, recordedSpending())

        val replay = notification.copy(captureTime = notification.captureTime.plusSeconds(600))
        assertEquals(IngestionResult.Duplicate, ingestor.ingest(alert, replay))
        assertEquals(1, database.reviewDao().count())
        assertTrue(ingestor.acceptReview(id, 10_000L, Direction.DEBIT, TransactionMethod.UPI, "Shop", "Shopping", ""))

        val confirmed = database.transactionDao().observeAll().first().single()
        assertEquals(id, confirmed.transactionId)
        assertEquals("LOCAL", confirmed.status)
        assertEquals(0, database.reviewDao().count())
        assertEquals(10_000L, recordedSpending())
    }

    @Test
    fun missingAmountWithReferenceIsAvailableForReview() = runBlocking {
        val alert = "A/c XX1234 debited via UPI to SHOP. Ref 123456789012."
        val result = ingestor.ingest(alert, notification)
        assertTrue("Expected an item in Review, got $result", result is IngestionResult.Saved)
        val saved = result as IngestionResult.Saved
        assertEquals(Destination.REVIEW, saved.destination)
        val pending = requireNotNull(database.transactionDao().byId(saved.transactionId))
        assertNull(pending.amountMinor)
        assertEquals("123456789012", pending.referenceId)
        assertEquals(alert, ingestor.reviewPayload(saved.transactionId))
    }

    @Test
    fun completeAlertStillMatchesAnOlderSourceLabelFingerprint() = runBlocking {
        val alert = "INR 100 debited via UPI to SHOP. Ref COMPLETE123."
        val oldContext = notification.copy(institution = notification.sourceLabel)
        val original = ingestor.ingest(alert, oldContext)
        assertTrue("Expected a saved payment, got $original", original is IngestionResult.Saved)
        assertEquals(Destination.LOCAL, (original as IngestionResult.Saved).destination)

        val currentContext = notification.copy(institution = "Example Bank")
        assertEquals(IngestionResult.Duplicate, ingestor.ingest(alert, currentContext))
        assertEquals(1, database.transactionDao().observeAll().first().size)
    }

    private suspend fun recordedSpending(): Long = FinanceCalculator.summary(
        database.transactionDao().observeAll().first(), FinanceData(),
        YearMonth.of(2026, 8), ZoneOffset.UTC, "INR",
    ).expenseMinor
}
