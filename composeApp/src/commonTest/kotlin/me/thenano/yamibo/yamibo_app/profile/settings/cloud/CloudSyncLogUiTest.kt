package me.thenano.yamibo.yamibo_app.profile.settings.cloud

import kotlin.test.Test
import kotlin.test.assertEquals
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncRuntimeLogEntry
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncRuntimeLogKind
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncServicePhase

class CloudSyncLogUiTest {

    @Test
    fun eachRuntimeLogKindHasADistinctLocalizedSummary() {
        val summaries = AppSyncRuntimeLogKind.entries.map(::appSyncRuntimeLogTitle)

        assertEquals(AppSyncRuntimeLogKind.entries.size, summaries.toSet().size)
    }

    @Test
    fun runtimeLogSummaryShowsSafeCountsWithoutProviderDiagnostics() {
        val entry = AppSyncRuntimeLogEntry(
            atEpochMillis = 1,
            kind = AppSyncRuntimeLogKind.Completed,
            phase = AppSyncServicePhase.Active,
            pendingOperationCount = 2,
            receivedCount = 4,
            acknowledgedCount = 3,
        )

        val counts = appSyncRuntimeLogCounts(entry)

        assertEquals(4, counts.received)
        assertEquals(3, counts.acknowledged)
        assertEquals(2, counts.pending)
    }
}
