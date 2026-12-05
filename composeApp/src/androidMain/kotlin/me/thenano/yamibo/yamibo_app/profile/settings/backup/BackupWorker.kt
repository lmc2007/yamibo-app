package me.thenano.yamibo.yamibo_app.profile.settings.backup

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import me.thenano.yamibo.yamibo_app.Logger
import me.thenano.yamibo.yamibo_app.i18n.i18n
import me.thenano.yamibo.yamibo_app.repository.AndroidBackupStorageProvider
import me.thenano.yamibo.yamibo_app.repository.BackupRepository
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudSessionState
import me.thenano.yamibo.yamibo_app.repository.settings.AppSettingsRepository
import me.thenano.yamibo.yamibo_app.store.settings.AndroidSettingsStore
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis

class BackupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val notifications = AndroidBackupNotificationRepository(applicationContext)
        setForeground(createForegroundInfo(notifications, i18n("正在建立備份")))
        return try {
            val settings = AppSettingsRepository(AndroidSettingsStore(applicationContext))
            val maxAutoFiles = settings.backupMaxAutoFiles.getValue()
            val cloudEnabled = settings.backupToCloudEnabled.getValue()

            val cloudComponents = if (cloudEnabled) {
                AndroidPanCloudBackupSupport.createComponents(applicationContext)
            } else {
                null
            }
            val account = cloudComponents?.accountRepository
            val restoreFailure = account?.restoreSession()?.exceptionOrNull()
            val cloudState = account?.status?.state

            val file = when (resolveAutomaticBackupTarget(cloudEnabled, cloudState, restoreFailure)) {
                AutomaticBackupTarget.LOCAL -> {
                    // 未選擇資料夾時回退到預設公共下載目錄 Download/Yamibo（API 29+）；兩者皆不可用才失敗
                    if (!AndroidBackupStorageProvider.isDefaultFolderSupported() &&
                        settings.backupFolderUri.getValue().isBlank()
                    ) {
                        notifications.showFailed(i18n("尚未選擇備份資料夾"))
                        return Result.failure()
                    }
                    createAutomaticBackupAndCleanup(
                        repository = AndroidBackupSupport.createRepository(applicationContext),
                        maxAutoFiles = maxAutoFiles,
                    )
                }
                AutomaticBackupTarget.CLOUD -> createAutomaticBackupAndCleanup(
                    repository = checkNotNull(cloudComponents).backupRepository,
                    maxAutoFiles = maxAutoFiles,
                )
                AutomaticBackupTarget.CLOUD_UNAVAILABLE -> {
                    notifications.showFailed(
                        if (cloudState == PanCloudSessionState.Expired) {
                            i18n("登入已失效，請重新登入")
                        } else {
                            i18n("網盤未登入，無法建立定期備份")
                        },
                    )
                    return Result.failure()
                }
                AutomaticBackupTarget.CLOUD_RETRY -> {
                    Logger.w("BackupWorker", "Could not restore cloud drive session for automatic backup", restoreFailure)
                    notifications.showFailed(i18n("無法恢復網盤登入，將自動重試"))
                    return Result.retry()
                }
            }

            settings.backupLastAutoBackupAt.setValue(currentTimeMillis().toString())
            notifications.showCompleted(automaticBackupSummary(file))
            Result.success()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Logger.e("BackupWorker", "Automatic backup failed", throwable)
            notifications.showFailed(throwable.message ?: i18n("建立備份時發生錯誤"))
            Result.retry()
        }
    }

    private fun createForegroundInfo(
        notifications: AndroidBackupNotificationRepository,
        text: String,
    ): ForegroundInfo {
        val notification = notifications.buildProgressNotification(text)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                AndroidBackupNotificationRepository.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(AndroidBackupNotificationRepository.NOTIFICATION_ID, notification)
        }
    }
}

internal enum class AutomaticBackupTarget {
    LOCAL,
    CLOUD,
    CLOUD_UNAVAILABLE,
    CLOUD_RETRY,
}

internal fun resolveAutomaticBackupTarget(
    backupToCloudEnabled: Boolean,
    state: PanCloudSessionState?,
    failure: Throwable? = null,
): AutomaticBackupTarget {
    if (!backupToCloudEnabled) return AutomaticBackupTarget.LOCAL
    if (failure is CancellationException) throw failure
    // A rejected refresh alone does not rule out a transient failure during password relogin.
    return when {
        state == PanCloudSessionState.LoggedOut || state == PanCloudSessionState.Expired ->
            AutomaticBackupTarget.CLOUD_UNAVAILABLE
        state == PanCloudSessionState.Active && failure == null -> AutomaticBackupTarget.CLOUD
        else -> AutomaticBackupTarget.CLOUD_RETRY
    }
}

internal fun automaticBackupSummary(file: BackupRepository.BackupFileInfo): String =
    "${file.name}，${file.bytes} bytes"

internal suspend fun createAutomaticBackupAndCleanup(
    repository: BackupRepository,
    maxAutoFiles: Int,
): BackupRepository.BackupFileInfo {
    val file = repository.createBackup(automatic = true).getOrThrow()
    repository.cleanupAutoBackups(maxAutoFiles).getOrThrow()
    return file
}
