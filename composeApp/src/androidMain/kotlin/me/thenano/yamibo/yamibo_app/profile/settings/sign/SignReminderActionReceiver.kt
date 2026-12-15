package me.thenano.yamibo.yamibo_app.profile.settings.sign

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.Logger
import me.thenano.yamibo.yamibo_app.db.DatabaseFactory
import me.thenano.yamibo.yamibo_app.network.AndroidYamiboClientProvider
import me.thenano.yamibo.yamibo_app.notification.dismissActiveSignReminder
import me.thenano.yamibo.yamibo_app.repository.AndroidAuthRepository
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncService
import me.thenano.yamibo.yamibo_app.repository.appsync.operationRecordingSettingsStore
import me.thenano.yamibo.yamibo_app.repository.settings.AppSettingsRepository
import me.thenano.yamibo.yamibo_app.repository.settings.SignReminderFrequency
import me.thenano.yamibo.yamibo_app.store.AndroidCookieStore
import me.thenano.yamibo.yamibo_app.store.AndroidUserStore
import me.thenano.yamibo.yamibo_app.store.settings.AndroidSettingsStore

class SignReminderActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_MUTE_REMINDERS) return

        val appContext = context.applicationContext
        dismissActiveSignReminder(appContext)
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                persistMute(appContext)
                WorkManager.getInstance(appContext)
                    .cancelAllWorkByTag(AndroidSignReminderScheduler.WORK_TAG)
                    .await()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.e("SignReminderActionReceiver", "Failed to mute sign reminders", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun persistMute(context: Context) {
        val rawSettings = AndroidSettingsStore(context)
        if (!AppSyncService.MODULE_ENABLED) {
            AppSettingsRepository(rawSettings).signInReminderFrequency.setValue(SignReminderFrequency.OFF)
            return
        }

        // The notification can start the process without MainActivity. Open the same database
        // and write through the canonical settings store without starting a network sync here.
        DatabaseFactory(context).createDriver().use { driver ->
            val db = Database(driver)
            val cookieStore = AndroidCookieStore(context)
            val auth = AndroidAuthRepository(
                cookieStore,
                AndroidUserStore(context),
                AndroidYamiboClientProvider.get(cookieStore),
            )
            val appSync = AppSyncService.createIfAvailable(db, rawSettings, auth)
            val settings = AppSettingsRepository(appSync.operationRecordingSettingsStore(db, rawSettings))
            settings.signInReminderFrequency.setValue(SignReminderFrequency.OFF)
        }
    }

    companion object {
        const val ACTION_MUTE_REMINDERS = "me.thenano.yamibo.yamibo_app.ACTION_MUTE_SIGN_REMINDERS"
    }
}
