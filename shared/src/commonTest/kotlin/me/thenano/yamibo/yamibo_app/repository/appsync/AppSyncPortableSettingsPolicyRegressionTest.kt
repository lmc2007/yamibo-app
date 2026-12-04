package me.thenano.yamibo.yamibo_app.repository.appsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppSyncPortableSettingsPolicyRegressionTest {
    @Test
    fun installationChoicesAndRuntimeStateStayLocalWhileExistingBackupsCanRestoreThem() {
        val keys = listOf(
            "appsettings.pancloudfolderid",
            "appsettings.pancloudusername",
            "appsettings.backuptocloudenabled",
            "appsettings.appupdatepreferredsourceindex",
            "appsettings.signinlaunchreminderdismisseddate",
            "appsettings.appfontid",
            "novelreadersettings.readerfontid",
            "novelreadersettings.forumreadingmode",
            "appsync.cloudBlog.name",
            "appsync.cloudBlog.id",
            "appsync.cloudBlog.classId",
            "appsync.cloudBlog.cloudUpdatedAt",
            "appsync.cloudBlog.validatedAt",
            "appsync.cloudBlog.schemaVersion",
            "appsync.cloudBlog.fingerprint",
            "message_notifications.runtime.42.delivery_date",
            "message_notifications.runtime.307.delivery_count",
            "message_notifications.runtime.9.muted_date",
        )
        for (key in keys) {
            assertEquals(AppSyncPortability.DeviceLocal, AppSyncPortabilityPolicy.settingPortability(key), key)
            assertTrue(AppSyncPortabilityPolicy.includeSettingInLocalBackup(key), key)
        }
    }

    @Test
    fun localIdentityDestructiveFlagAndFontPathsAreExcludedFromSyncAndBackup() {
        val keys = listOf(
            "appsettings.appsyncbackend",
            "appsync.backend",
            "appsync.database_generation",
            "appsync.journal_retirement_delete_enabled",
            "font_repository.loaded_fonts",
            "appsettings.pancloudrefreshtoken",
            "APP_SETTINGS.pan_cloud_password",
            "appsettings.backupfolderuri",
        )
        for (key in keys) {
            assertEquals(AppSyncPortability.DeviceLocal, AppSyncPortabilityPolicy.settingPortability(key), key)
            assertFalse(AppSyncPortabilityPolicy.includeSettingInLocalBackup(key), key)
        }
    }

    @Test
    fun cachedServerNoticeStaysLocalAndKeepsItsExistingBackupPolicy() {
        val key = "server_notice.latest_524.v1"
        assertEquals(AppSyncPortability.Cache, AppSyncPortabilityPolicy.settingPortability(key))
        assertTrue(AppSyncPortabilityPolicy.includeSettingInLocalBackup(key))
    }

    @Test
    fun legacyImageReaderBlobStaysLocalAndPerIdentityKeysArePortable() {
        val legacyKey = "imagereadermodeoverrides.v1"
        assertFalse(AppSyncPortabilityPolicy.isSettingPortable(legacyKey))
        assertFalse(AppSyncPortabilityPolicy.includeSettingInLocalBackup(legacyKey))
        for (scope in listOf("tag", "thread", "rss")) {
            assertTrue(AppSyncPortabilityPolicy.isSettingPortable("imagereadermodeoverride.$scope.42"))
        }
    }

    @Test
    fun nearbyUserPreferencesRemainPortable() {
        val keys = listOf(
            "appsettings.messageNotificationDailyLimit",
            "appsettings.signInLaunchReminderDismissToday",
            "appsettings.signInReminderFrequency",
            "appsettings.appUpdateLaunchCheckThreshold",
            "appsettings.appUpdateDownloadProxy",
            "appsettings.backupInterval",
            "appsettings.forumReadingMode.42",
            "novelreadersettings.threadreadermode",
            "mangareadersettings.readingmode",
            "message_notifications.runtime.42.delivery_preference",
            "message_notifications.runtime.default.muted_date",
        )
        for (key in keys) {
            assertTrue(AppSyncPortabilityPolicy.isSettingPortable(key), key)
            assertTrue(AppSyncPortabilityPolicy.includeSettingInLocalBackup(key), key)
        }
    }
}
