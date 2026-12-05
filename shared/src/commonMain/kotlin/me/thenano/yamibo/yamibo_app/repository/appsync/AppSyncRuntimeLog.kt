package me.thenano.yamibo.yamibo_app.repository.appsync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AppSyncRuntimeLogKind {
    Started,
    Progress,
    Completed,
    RetryScheduled,
    AlreadyRunning,
    AuthenticationRequired,
    ProviderPaused,
    Quarantined,
    RecoveryNeedsAttention,
}

data class AppSyncRuntimeLogEntry(
    val atEpochMillis: Long,
    val kind: AppSyncRuntimeLogKind,
    val phase: AppSyncServicePhase,
    val pendingOperationCount: Int,
    val receivedCount: Int? = null,
    val acknowledgedCount: Int? = null,
)

internal class AppSyncRuntimeLog(
    private val nowMillis: () -> Long,
) {
    private val mutableEntries = MutableStateFlow<List<AppSyncRuntimeLogEntry>>(emptyList())
    val entries: StateFlow<List<AppSyncRuntimeLogEntry>> = mutableEntries.asStateFlow()

    fun recordTransition(previous: AppSyncServiceStatus, current: AppSyncServiceStatus) {
        if (previous == current) return
        val entry = current.toRuntimeLogEntry(nowMillis()) ?: return
        mutableEntries.value = (mutableEntries.value + entry).takeLast(MAX_ENTRIES)
    }

    private fun AppSyncServiceStatus.toRuntimeLogEntry(atEpochMillis: Long): AppSyncRuntimeLogEntry? {
        val kind = when {
            presentationMessage is AppSyncStatusMessage.SyncAlreadyRunning ->
                AppSyncRuntimeLogKind.AlreadyRunning
            phase == AppSyncServicePhase.RecoveryNeedsAttention -> AppSyncRuntimeLogKind.RecoveryNeedsAttention
            phase == AppSyncServicePhase.Quarantined -> AppSyncRuntimeLogKind.Quarantined
            phase == AppSyncServicePhase.PausedProvider -> AppSyncRuntimeLogKind.ProviderPaused
            phase == AppSyncServicePhase.PausedAuth -> AppSyncRuntimeLogKind.AuthenticationRequired
            phase == AppSyncServicePhase.RetryPending -> AppSyncRuntimeLogKind.RetryScheduled
            presentationMessage is AppSyncStatusMessage.SyncCompleted ||
                presentationMessage is AppSyncStatusMessage.SafeLoadCompleted ||
                presentationMessage is AppSyncStatusMessage.SafeLoadCompletedWithSkippedRssHistory ||
                presentationMessage is AppSyncStatusMessage.ForcePullCompleted -> AppSyncRuntimeLogKind.Completed
            phase.name.startsWith("Recovery") && phase != AppSyncServicePhase.RecoveryNeedsAttention ->
                AppSyncRuntimeLogKind.Progress
            presentationMessage == AppSyncStatusMessage.SyncRunning ||
                presentationMessage == AppSyncStatusMessage.SafeLoadRunning ||
                presentationMessage == AppSyncStatusMessage.ForcePushRunning ||
                presentationMessage == AppSyncStatusMessage.ForcePullRunning -> AppSyncRuntimeLogKind.Started
            else -> return null
        }
        val completion = presentationMessage as? AppSyncStatusMessage.SyncCompleted
        return AppSyncRuntimeLogEntry(
            atEpochMillis = atEpochMillis,
            kind = kind,
            phase = phase,
            pendingOperationCount = pendingOperationCount,
            receivedCount = completion?.receivedCount,
            acknowledgedCount = completion?.acknowledgedCount,
        )
    }

    private companion object {
        const val MAX_ENTRIES = 100
    }
}

internal class AppSyncStatusState(
    initial: AppSyncServiceStatus,
    private val onStatusChanged: (previous: AppSyncServiceStatus, current: AppSyncServiceStatus) -> Unit,
) {
    private val state = MutableStateFlow(initial)
    val flow: StateFlow<AppSyncServiceStatus> = state.asStateFlow()

    var value: AppSyncServiceStatus
        get() = state.value
        set(value) {
            val previous = state.value
            state.value = value
            if (previous != value) onStatusChanged(previous, value)
        }
}
