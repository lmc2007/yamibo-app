package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.littlesurvival.dto.value.FormHash
import io.github.littlesurvival.dto.value.ThreadId
import kotlinx.coroutines.runBlocking
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository
import me.thenano.yamibo.yamibo_app.repository.DetailNoteRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncMutationRecorder
import me.thenano.yamibo.yamibo_app.repository.appsync.OperationRecordingSettingsStore
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncInstallationState
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncReplicaKey
import me.thenano.yamibo.yamibo_app.repository.appsync.remote.AppSyncJournalPayload
import me.thenano.yamibo.yamibo_app.repository.contentcover.ContentCoverRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.contentcover.contentCoverPreferenceKey
import me.thenano.yamibo.yamibo_app.repository.contentcover.contentCoverPreferenceSyncSnapshot
import me.thenano.yamibo.yamibo_app.repository.contentcover.migrateLegacyContentCoverSettings
import me.thenano.yamibo.yamibo_app.repository.detailnote.DetailNoteRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.settings.ImageReaderModeSyncKeys
import me.thenano.yamibo.yamibo_app.repository.settings.ReadingMode
import me.thenano.yamibo.yamibo_app.repository.settings.SyncingImageReaderModeOverrideRepository
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncOperationStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadingSettingSyncIntegrationTest {
    @Test
    fun threadReadingOverrideAndResetSyncWithoutDeletingAnotherDevicesNote() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val thread = ThreadId(42)
        val modeKey = ImageReaderModeSyncKeys.thread(thread.value.toLong(), null)
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")

                first.reader.setThreadMode(thread, null, ReadingMode.SCROLL_CONTINUOUS)
                second.notes.saveNote(TargetType.NovelThread, thread.value.toLong(), content = "Keep this note")
                assertNull(second.reader.getThreadMode(thread, null))
                assertNull(first.notes.getNote(TargetType.NovelThread, thread.value.toLong()))

                first.sync()
                second.sync()
                first.sync()
                assertEquals(ReadingMode.SCROLL_CONTINUOUS, second.reader.getThreadMode(thread, null))
                assertEquals(ReadingMode.SCROLL_CONTINUOUS.name, second.rawSettings.getString(modeKey, "missing"))
                assertEquals("Keep this note", first.notes.getNote(TargetType.NovelThread, thread.value.toLong())?.content)

                second.reader.setThreadMode(thread, null, null)
                assertEquals(ReadingMode.SCROLL_CONTINUOUS, first.reader.getThreadMode(thread, null))
                second.sync()
                first.sync()

                val deletedMode = second.state.entityState(SyncDomainId("settings"), SyncEntityId(modeKey))
                    .values.single()
                for (device in listOf(first, second)) {
                    assertNull(device.reader.getThreadMode(thread, null), "Reset should be visible on ${device.name}")
                    assertEquals("missing", device.rawSettings.getString(modeKey, "missing"))
                    val reset = device.state.entityState(SyncDomainId("settings"), SyncEntityId(modeKey))
                        .values.single().tombstone
                    assertEquals(SyncOperationKind.Delete, reset?.kind)
                    assertEquals("Keep this note", device.notes.getNote(TargetType.NovelThread, thread.value.toLong())?.content)
                }

                first.reader.setThreadMode(thread, null, ReadingMode.SINGLE_RTL)
                first.sync()
                second.sync()
                assertEquals(ReadingMode.SINGLE_RTL, second.reader.getThreadMode(thread, null))
                val storedModes = second.db.appSyncOperationQueries
                    .getResolvedEntitiesByDomainAndEntity("settings", modeKey).executeAsList()
                assertEquals(2L, storedModes.single().entityGeneration)

                // Older checkpoints can contain both generations in reverse order.
                first.state.adoptCheckpoint(first.state.currentState().values + deletedMode)
                assertEquals(ReadingMode.SINGLE_RTL, first.reader.getThreadMode(thread, null))
                assertEquals("Keep this note", first.notes.getNote(TargetType.NovelThread, thread.value.toLong())?.content)
            }
        }
    }

    @Test
    fun remoteCoverDeletionSupersedesMigratedLegacyRowWithoutDeletingLocalAutomaticImage() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val key = ContentCoverRepository.Key(ContentCoverRepository.TargetType.ThreadNormal, 42)
        val settingKey = requireNotNull(contentCoverPreferenceKey(key))
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val automatic = "file:///covers/auto.jpg"
                val staleManual = "https://example.org/legacy.jpg"
                val sharedManual = "https://example.org/shared.jpg"
                first.db.contentCoverQueries.upsert(key.targetType.name, key.targetId, automatic, staleManual, 0, 10)
                migrateLegacyContentCoverSettings(first.db, first.rawSettings)
                assertEquals(staleManual, first.covers.getCover(key)?.resolvedUrl)
                assertTrue(settingKey in contentCoverPreferenceSyncSnapshot(first.db, first.rawSettings))

                second.covers.setManualCover(key, sharedManual)
                second.sync()
                first.sync()
                assertEquals(sharedManual, first.covers.getCover(key)?.resolvedUrl)

                second.settings.remove(settingKey)
                second.sync()
                first.sync()
                migrateLegacyContentCoverSettings(first.db, first.rawSettings)
                assertEquals(automatic, first.covers.getCover(key)?.resolvedUrl)
                assertNull(first.covers.getCover(key)?.manualCoverUrl)
                assertTrue(settingKey !in contentCoverPreferenceSyncSnapshot(first.db, first.rawSettings))
            }
        }
    }

    private class Device(
        driver: JdbcSqliteDriver,
        private val binding: SyncAccountBinding,
        remote: AppSyncJournalRemote,
        val name: String,
    ) {
        val db = Database(driver).also { Database.Schema.create(driver) }
        private val store = SqlDelightAppSyncOperationStore(db).apply {
            initialize("database-$name")
            bindAccount(binding, AppSyncInstallationState.Active)
        }
        val rawSettings = MemorySettings()
        val state = SqlDelightSyncDomainStateAdapter(db, DatabaseSyncDomainMaterializer(db, rawSettings), nowMillis = { 100L })
        private val recorder = AppSyncMutationRecorder(enabled = true, store, state, nowMillis = { 100L })
        val settings = OperationRecordingSettingsStore(db, rawSettings, recorder)
        val reader = SyncingImageReaderModeOverrideRepository(db, settings)
        val covers = ContentCoverRepositoryImpl(db, settings)
        val notes = DetailNoteRepositoryImpl(db, recorder)
        private val engine = OperationSyncEngine(store, remote, state, nowMillis = { 100L }, ownerId = { name })

        suspend fun sync() {
            val result = engine.synchronize(binding, FormHash("test-form-hash"))
            assertIs<OperationSyncResult.Converged>(result, "$name sync returned $result")
            assertEquals(emptyList(), store.pendingOperations())
        }
    }

    private class MemoryJournalRemote : AppSyncJournalRemote {
        private val journals = linkedMapOf<SyncReplicaKey, LoadedAppSyncJournal>()
        private var revision = 0

        override suspend fun loadJournals(accountBinding: SyncAccountBinding, forceDiscovery: Boolean) =
            AppSyncJournalLoadResult.Success(journals.values.filter { it.payload.accountBinding == accountBinding })

        override suspend fun publishOwnJournal(
            payload: AppSyncJournalPayload,
            expectedFingerprint: String?,
            formHash: FormHash,
        ): AppSyncJournalPublishResult {
            val replica = SyncReplicaKey(payload.deviceId, payload.deviceEpoch)
            val previous = journals[replica]
            assertEquals(previous?.fingerprint, expectedFingerprint)
            val journal = LoadedAppSyncJournal(previous?.remoteId ?: "${journals.size + 1}", "${++revision}", payload)
            journals[replica] = journal
            return AppSyncJournalPublishResult.Verified(journal)
        }
    }

    private class MemorySettings : SettingsStore {
        private val values = mutableMapOf<String, Any>()
        override fun getInt(key: String, defaultValue: Int) = values[key] as? Int ?: defaultValue
        override fun getFloat(key: String, defaultValue: Float) = values[key] as? Float ?: defaultValue
        override fun getString(key: String, defaultValue: String) = values[key] as? String ?: defaultValue
        override fun getBoolean(key: String, defaultValue: Boolean) = values[key] as? Boolean ?: defaultValue
        override fun putInt(key: String, value: Int) { values[key] = value }
        override fun putFloat(key: String, value: Float) { values[key] = value }
        override fun putString(key: String, value: String) { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun hasKey(key: String) = key in values
    }
}
