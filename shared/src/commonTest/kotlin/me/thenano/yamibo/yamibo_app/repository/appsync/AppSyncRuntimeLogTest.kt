package me.thenano.yamibo.yamibo_app.repository.appsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppSyncRuntimeLogTest {

    @Test
    fun runtimeLogStartsEmptyAndRecordsSyncStartAndCompletion() {
        var now = 100L
        val log = AppSyncRuntimeLog { now++ }
        val initial = status(AppSyncServicePhase.Active)

        assertTrue(log.entries.value.isEmpty())

        log.recordTransition(
            initial,
            status(AppSyncServicePhase.Running, AppSyncStatusMessage.SyncRunning, pending = 3),
        )
        log.recordTransition(
            status(AppSyncServicePhase.Running, AppSyncStatusMessage.SyncRunning, pending = 3),
            status(
                AppSyncServicePhase.Active,
                AppSyncStatusMessage.SyncCompleted(receivedCount = 4, acknowledgedCount = 3),
            ),
        )

        assertEquals(
            listOf(AppSyncRuntimeLogKind.Started, AppSyncRuntimeLogKind.Completed),
            log.entries.value.map { it.kind },
        )
        assertEquals(listOf(100L, 101L), log.entries.value.map { it.atEpochMillis })
        assertEquals(4, log.entries.value.last().receivedCount)
        assertEquals(3, log.entries.value.last().acknowledgedCount)
    }

    @Test
    fun statusStatePublishesStatusAndRuntimeLogUpdatesTogether() {
        val log = AppSyncRuntimeLog { 123L }
        val initial = status(AppSyncServicePhase.Active)
        val state = AppSyncStatusState(initial, log::recordTransition)

        state.value = status(AppSyncServicePhase.Running, AppSyncStatusMessage.SyncRunning)

        assertEquals(AppSyncServicePhase.Running, state.flow.value.phase)
        assertEquals(AppSyncRuntimeLogKind.Started, log.entries.value.single().kind)
    }

    @Test
    fun runtimeLogRecordsRecoveryProgressAndKeepsRawProviderTextOutOfEvents() {
        val log = AppSyncRuntimeLog { 123L }
        val running = status(AppSyncServicePhase.Running, AppSyncStatusMessage.SafeLoadRunning)
        val recovery = status(AppSyncServicePhase.RecoveryUploadingSegments, AppSyncStatusMessage.RecoveryInProgress)
        val retry = status(
            AppSyncServicePhase.RetryPending,
            AppSyncStatusMessage.External("token=private-provider-error"),
        )

        log.recordTransition(running, recovery)
        log.recordTransition(recovery, retry)

        assertEquals(
            listOf(AppSyncRuntimeLogKind.Progress, AppSyncRuntimeLogKind.RetryScheduled),
            log.entries.value.map { it.kind },
        )
        assertFalse(log.entries.value.toString().contains("private-provider-error"))
    }

    @Test
    fun alreadyRunningStatusIsNotReportedAsAProviderRetry() {
        val log = AppSyncRuntimeLog { 123L }
        val active = status(AppSyncServicePhase.Active)
        val alreadyRunning = status(
            AppSyncServicePhase.RetryPending,
            AppSyncStatusMessage.SyncAlreadyRunning,
            pending = 81,
        )

        log.recordTransition(active, alreadyRunning)

        assertEquals(AppSyncRuntimeLogKind.AlreadyRunning, log.entries.value.single().kind)
    }

    @Test
    fun unrelatedAndDuplicateStatusUpdatesDoNotCreateLogEntries() {
        val log = AppSyncRuntimeLog { 1L }
        val active = status(AppSyncServicePhase.Active)

        log.recordTransition(active, active.copy(automaticEnabled = true))
        log.recordTransition(active, active)

        assertTrue(log.entries.value.isEmpty())
    }

    @Test
    fun runtimeLogRetainsOnlyTheMostRecentHundredEventsInChronologicalOrder() {
        var now = 0L
        val log = AppSyncRuntimeLog { now++ }
        var previous = status(AppSyncServicePhase.Active)
        repeat(101) { index ->
            val next = status(
                AppSyncServicePhase.Running,
                AppSyncStatusMessage.SyncRunning,
                pending = index,
            )
            log.recordTransition(previous, next)
            previous = status(AppSyncServicePhase.Active)
        }

        assertEquals(100, log.entries.value.size)
        assertEquals((1L..100L).toList(), log.entries.value.map { it.atEpochMillis })
    }

    private fun status(
        phase: AppSyncServicePhase,
        message: AppSyncStatusMessage = AppSyncStatusMessage.NotStarted,
        pending: Int = 0,
    ) = AppSyncServiceStatus(
        phase = phase,
        automaticEnabled = false,
        pendingOperationCount = pending,
        lastVerifiedAtEpochMillis = null,
        message = "diagnostic text is not for the UI",
        presentationMessage = message,
    )
}
