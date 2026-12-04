package me.thenano.yamibo.yamibo_app.repository.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.BackupRepository
import me.thenano.yamibo.yamibo_app.repository.BackupRepository.RestoreMode
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncMutationRecorder
import me.thenano.yamibo.yamibo_app.repository.appsync.OperationRecordingSettingsStore
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.DatabaseSyncDomainMaterializer
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.SqlDelightSyncDomainStateAdapter
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncInstallationState
import me.thenano.yamibo.yamibo_app.repository.forum.SmartComicSyncKey
import me.thenano.yamibo.yamibo_app.repository.forum.SmartComicSyncPosition
import me.thenano.yamibo.yamibo_app.repository.forum.saveSmartComicPosition
import me.thenano.yamibo.yamibo_app.repository.forum.smartComicAccountBinding
import me.thenano.yamibo.yamibo_app.repository.forum.smartComicProgressSyncSnapshot
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncOperationStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartComicSnapshotBackupTest {
    private val chapter = SmartComicSyncKey(10, 20)
    private val unrelatedChapter = SmartComicSyncKey(10, 21)

    @Test
    fun manualAndAutomaticFilesRoundTripOnlyTheCurrentForumAccountsProgress() = runBlocking {
        for (automatic in listOf(false, true)) {
            val file = MemoryBackup()
            val expected = position(1, 200, page = 5)
            Device().use { source ->
                source.db.saveSmartComicPosition(chapter, expected)
                source.db.saveSmartComicPosition(chapter, position(2, 300))
                source.repository(file, owner = 1).createBackup(automatic).getOrThrow()
            }
            Device().use { target ->
                target.repository(file, owner = 1).restoreBackup("fixture", RestoreMode.Merge).getOrThrow()
                assertEquals(mapOf(chapter.encode() to expected.encode()), target.progress(1))
                assertTrue(target.progress(2).isEmpty())
            }
        }
    }

    @Test
    fun overwriteIgnoresOtherAccountsAndMergesOnlyStrictlyNewerValidRows() = runBlocking {
        val file = MemoryBackup()
        val newerLocal = position(1, 300, page = 9)
        val unrelated = position(1, 100)
        val otherOwnersLocal = position(2, 100)
        val sameTimestamp = position(1, 300)
        val absent = SmartComicSyncKey(10, 22)
        val foreign = SmartComicSyncKey(10, 23)
        val omitted = SmartComicSyncKey(10, 24)
        val reset = SmartComicSyncPosition(1, 1, 0, 0, false, 400)
        file.writeSnapshot(YamiboBackupFile(appVersionCode = 1, createdAt = 500,
            smartComicProgress = BackupSmartComicProgress(1, mapOf(
                chapter.encode() to sameTimestamp.encode(),
                absent.encode() to reset.encode(),
                foreign.encode() to position(2, 400).encode(),
                unrelatedChapter.encode() to "invalid",
            )),
            settings = listOf(BackupSetting(foreign.encode(), BackupSettingType.String, position(2, 400).encode())),
        ))
        Device().use { target ->
            target.db.saveSmartComicPosition(chapter, newerLocal)
            target.db.saveSmartComicPosition(unrelatedChapter, unrelated)
            target.db.saveSmartComicPosition(chapter, otherOwnersLocal)
            target.db.saveSmartComicPosition(absent, unrelated)
            target.db.saveSmartComicPosition(omitted, unrelated)
            target.repository(file, owner = 2).restoreBackup("fixture", RestoreMode.Overwrite).getOrThrow()
            target.repository(file, owner = null).restoreBackup("fixture", RestoreMode.Overwrite).getOrThrow()
            assertEquals(4, target.progress(1).size)
            assertEquals(mapOf(chapter.encode() to otherOwnersLocal.encode()), target.progress(2))

            target.repository(file, owner = 1).restoreBackup("fixture", RestoreMode.Overwrite).getOrThrow()
            assertEquals(mapOf(chapter.encode() to newerLocal.encode(), unrelatedChapter.encode() to unrelated.encode(),
                absent.encode() to reset.encode(), omitted.encode() to unrelated.encode()), target.progress(1))
            assertEquals(mapOf(chapter.encode() to otherOwnersLocal.encode()), target.progress(2))
            assertFalse(target.settings.hasKey(foreign.encode()))
        }
    }

    @Test
    fun legacyAndSignedOutSnapshotsPreserveStoredProgressOnOverwrite() = runBlocking {
        val file = MemoryBackup()
        val existing = position(1, 100)
        Device().use { device ->
            device.db.saveSmartComicPosition(chapter, existing)
            val repository = device.repository(file, owner = 1)
            file.writeSnapshot(YamiboBackupFile(appVersionCode = 1, createdAt = 100))
            repository.restoreBackup("fixture", RestoreMode.Overwrite).getOrThrow()
            assertEquals(mapOf(chapter.encode() to existing.encode()), device.progress(1))

            device.repository(file, owner = null).createBackup().getOrThrow()
            assertNull(file.readSnapshot().smartComicProgress)
        }
    }

    @Test
    fun appSyncSnapshotStillUsesItsOwnExplicitAccountAndSettingsWireFormat() {
        Device().use { device ->
            val expected = position(1, 200)
            device.db.saveSmartComicPosition(chapter, expected)
            device.db.saveSmartComicPosition(chapter, position(2, 300))
            val snapshot = device.repository(MemoryBackup(), owner = 2).createAppSyncSnapshot(1)
            assertNull(snapshot.smartComicProgress)
            assertEquals(listOf(BackupSetting(chapter.encode(), BackupSettingType.String, expected.encode())), snapshot.settings)
        }
    }

    @Test
    fun restoredNewerProgressAndAppSyncOperationCommitOrRollBackTogether() = runBlocking {
        val file = MemoryBackup()
        val existing = position(1, 100)
        val expected = position(1, 200, page = 5)
        file.writeSnapshot(YamiboBackupFile(appVersionCode = 1, createdAt = 300,
            smartComicProgress = BackupSmartComicProgress(1, mapOf(chapter.encode() to expected.encode())),
        ))
        Device(bindingOwner = 1).use { target ->
            target.db.saveSmartComicPosition(chapter, existing)
            val failing = target.repository(file, owner = 1) { if (it == "before-commit") error("test rollback") }
            assertTrue(failing.restoreBackup("fixture", RestoreMode.Merge).isFailure)
            assertEquals(mapOf(chapter.encode() to existing.encode()), target.progress(1))
            assertTrue(target.operations.pendingOperations().isEmpty())

            target.repository(file, owner = 1).restoreBackup("fixture", RestoreMode.Merge).getOrThrow()
            assertEquals(mapOf(chapter.encode() to expected.encode()), target.progress(1))
            val operation = target.operations.pendingOperations().single()
            assertEquals(chapter.encode(), operation.entityId.value)
            assertEquals(expected.encode(), operation.fields["value"])
        }
        Device(bindingOwner = 2).use { target ->
            target.repository(file, owner = 1).restoreBackup("fixture", RestoreMode.Merge).getOrThrow()
            assertEquals(mapOf(chapter.encode() to expected.encode()), target.progress(1))
            assertTrue(target.operations.pendingOperations().isEmpty())
        }
    }

    private fun position(owner: Long, timestamp: Long, page: Long = 2) =
        SmartComicSyncPosition(owner, page, 1, 3, true, timestamp)

    private class Device(bindingOwner: Long? = null) : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val db = Database(driver).also { Database.Schema.create(driver) }
        val operations = SqlDelightAppSyncOperationStore(db).apply {
            initialize("smart-comic-backup")
            bindingOwner?.let { bindAccount(smartComicAccountBinding(it), AppSyncInstallationState.Active) }
        }
        private val rawSettings = MemorySettings()
        private val state = SqlDelightSyncDomainStateAdapter(db, DatabaseSyncDomainMaterializer(db, rawSettings), nowMillis = { 500L })
        val settings = OperationRecordingSettingsStore(db, rawSettings, AppSyncMutationRecorder(true, operations, state) { 500L })

        fun progress(owner: Long) = smartComicProgressSyncSnapshot(db, owner)
        fun repository(file: MemoryBackup, owner: Long?, failure: ((String) -> Unit)? = null) =
            BackupRepositoryImpl(db, settings, emptyList(), file, 1, failure, currentSmartComicOwner = { owner })
        override fun close() = driver.close()
    }

    private class MemoryBackup : BackupStorageProvider {
        private var bytes = byteArrayOf()
        fun writeSnapshot(snapshot: YamiboBackupFile) {
            bytes = Json.encodeToString(YamiboBackupFile.serializer(), snapshot).encodeToByteArray()
        }
        fun readSnapshot() = Json.decodeFromString(YamiboBackupFile.serializer(), bytes.decodeToString())
        override suspend fun getSelectedFolderLabel(): String? = null
        override suspend fun setSelectedFolder(uri: String) = Result.success(Unit)
        override suspend fun writeBackupFile(fileName: String, bytes: ByteArray): Result<BackupRepository.BackupFileInfo> {
            this.bytes = bytes
            return Result.success(BackupRepository.BackupFileInfo(fileName, bytes.size.toLong(), "fixture", false, null))
        }
        override suspend fun readBackupFile(sourceUri: String) = Result.success(bytes)
        override suspend fun listBackupFiles() = emptyList<BackupRepository.BackupFileInfo>()
        override suspend fun getBackupStorageBytes() = bytes.size.toLong()
        override suspend fun deleteBackupFile(fileInfo: BackupRepository.BackupFileInfo) = Result.success(Unit)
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
        override fun keysWithPrefix(prefix: String) = values.keys.filterTo(linkedSetOf()) { it.startsWith(prefix) }
    }
}
