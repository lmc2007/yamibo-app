package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.littlesurvival.YamiboClient
import io.github.littlesurvival.dto.value.FormHash
import io.github.littlesurvival.dto.value.ThreadId
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.thenano.yamibo.yamibo_app.repository.AuthRepository
import me.thenano.yamibo.yamibo_app.repository.BackupRepository
import me.thenano.yamibo.yamibo_app.repository.RssSearchSubscriptionRepository
import me.thenano.yamibo.yamibo_app.repository.TagRepository
import me.thenano.yamibo.yamibo_app.repository.ThreadRepository
import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository.TargetType.ThreadPost
import me.thenano.yamibo.yamibo_app.repository.backup.BackupBookMark
import me.thenano.yamibo.yamibo_app.repository.backup.BackupChapterState
import me.thenano.yamibo.yamibo_app.repository.backup.BackupDetailNote
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteCategory
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteCollection
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteItem
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteItemCategory
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteItemCollection
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavorites
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteUpdates
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteUpdateEvent
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteUpdateFidFilter
import me.thenano.yamibo.yamibo_app.repository.backup.BackupFavoriteUpdateCategoryFilter
import me.thenano.yamibo.yamibo_app.repository.backup.favoriteUpdateEventIdentity
import me.thenano.yamibo.yamibo_app.repository.backup.BackupImageReadingHistory
import me.thenano.yamibo.yamibo_app.repository.backup.BackupReadingTimeStat
import me.thenano.yamibo.yamibo_app.repository.backup.BackupRssSearchReadingHistory
import me.thenano.yamibo.yamibo_app.repository.backup.BackupRssSearchSubscription
import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository.TargetType.RssSearchThread
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import me.thenano.yamibo.yamibo_app.repository.backup.BackupReadingState
import me.thenano.yamibo.yamibo_app.repository.chapterstate.ChapterStateRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.backup.BackupRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.backup.BackupSetting
import me.thenano.yamibo.yamibo_app.repository.backup.BackupSettingType
import me.thenano.yamibo.yamibo_app.repository.backup.BackupStorageProvider
import me.thenano.yamibo.yamibo_app.repository.backup.YamiboBackupFile
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository
import me.thenano.yamibo.yamibo_app.repository.DetailNoteRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncService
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
import me.thenano.yamibo.yamibo_app.repository.favorite.FavoriteStoreRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.favorite.FavoriteUpdateRepositoryImpl
import me.thenano.yamibo.yamibo_app.repository.settings.AppLanguage
import me.thenano.yamibo.yamibo_app.repository.settings.AppSettingsRepository
import me.thenano.yamibo.yamibo_app.repository.settings.core.SettingsRegistry
import me.thenano.yamibo.yamibo_app.repository.settings.AppThemeMode
import me.thenano.yamibo.yamibo_app.repository.settings.AppSyncBackend
import me.thenano.yamibo.yamibo_app.repository.settings.ImageReaderModeSyncKeys
import me.thenano.yamibo.yamibo_app.repository.settings.ReadingMode
import me.thenano.yamibo.yamibo_app.repository.settings.SyncingImageReaderModeOverrideRepository
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncOperationStore
import me.thenano.yamibo.yamibo_app.store.auth.CookieStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadingSettingSyncIntegrationTest {
    @Test
    fun restoreSyncsFavoriteGroupsAndTheirMembershipAfterAnOverwrite() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val file = YamiboBackupFile(appVersionCode = 1, createdAt = 1, favorites = BackupFavorites(
                    categories = listOf(BackupFavoriteCategory(10, "category-fixture", "Review", 0, 1, 1)),
                    collections = listOf(BackupFavoriteCollection(20, "collection-fixture", 10, "Next", "default", 0, 1, 1)),
                    items = listOf(BackupFavoriteItem(30, "ThreadNovel", 42, "Story", null, null, null, null, 0, 1, 1)),
                    itemCategories = listOf(BackupFavoriteItemCategory(30, 10, 1)),
                    itemCollections = listOf(BackupFavoriteItemCollection(30, 20, 1)),
                ))
                first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()

                val category = second.db.localFavoriteCategoryQueries.getAll().executeAsList().single()
                val collection = second.db.localFavoriteCollectionQueries.getAll().executeAsList().single()
                val item = second.db.localFavoriteItemQueries.getAll().executeAsList().single()
                assertEquals("category-fixture", category.syncId)
                assertEquals("collection-fixture", collection.syncId)
                assertEquals(category.id, collection.categoryId)
                assertEquals(item.id, second.db.localFavoriteItemCategoryCrossRefQueries.getAll().executeAsList().single().itemId)
                assertEquals(collection.id, second.db.localFavoriteItemCollectionCrossRefQueries.getAll().executeAsList().single().collectionId)

                val withoutMembership = file.copy(favorites = file.favorites.copy(itemCategories = emptyList(), itemCollections = emptyList()))
                first.backup(withoutMembership).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.db.localFavoriteItemCategoryCrossRefQueries.getAll().executeAsList().isEmpty())
                assertTrue(second.db.localFavoriteItemCollectionCrossRefQueries.getAll().executeAsList().isEmpty())
                assertEquals("Story", second.db.localFavoriteItemQueries.getAll().executeAsList().single().title)

                first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                assertEquals(1, second.db.localFavoriteItemCategoryCrossRefQueries.getAll().executeAsList().size)
                assertEquals(1, second.db.localFavoriteItemCollectionCrossRefQueries.getAll().executeAsList().size)

                val empty = file.copy(favorites = BackupFavorites())
                first.backup(empty).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.favorites.getCategories().isEmpty())

                first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                val restoredCategory = first.favorites.getCategories().single()
                first.favorites.updateCategory(restoredCategory.id, "Renamed after restore")
                first.sync()
                second.sync()
                assertEquals("Renamed after restore", second.favorites.getCategories().single().name)
            }
        }
    }

    @Test
    fun overwriteRestoresAnnotationsAndReadingTimeOnAnotherDevice() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                first.notes.saveNote(TargetType.NovelThread, 41, content = "Absent from backup")
                first.sync()
                second.sync()
                assertEquals("Absent from backup", second.notes.getNote(TargetType.NovelThread, 41)?.content)

                first.backup(readingRecordsBackup()).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertNull(second.notes.getNote(TargetType.NovelThread, 41))
                assertEquals("Restored", second.notes.getNote(TargetType.NovelThread, 42)?.content)
                assertEquals("Chapter", second.db.localBookMarkQueries.getAll().executeAsList().single().title)
                assertEquals(3000L, second.db.readingTimeStatQueries.getAll().executeAsList().single().durationMillis)
            }
        }
    }

    @Test
    fun failedReadingRecordRestoreLeavesExistingDataAndOutboxUnchanged() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, SyncAccountBinding("test-account"), MemoryJournalRemote(), "first")
            device.notes.saveNote(TargetType.NovelThread, 41, content = "Keep after rollback")
            device.sync()

            val result = device.backup(readingRecordsBackup()) { stage -> check(stage != "before-commit") }
                .restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite)

            assertTrue(result.isFailure)
            assertEquals("Keep after rollback", device.notes.getNote(TargetType.NovelThread, 41)?.content)
            assertNull(device.notes.getNote(TargetType.NovelThread, 42))
            assertTrue(device.db.localBookMarkQueries.getAll().executeAsList().isEmpty())
            assertTrue(device.db.readingTimeStatQueries.getAll().executeAsList().isEmpty())
            assertTrue(device.pendingOperations().isEmpty())
        }
    }

    private fun readingRecordsBackup() = YamiboBackupFile(
        appVersionCode = 1,
        createdAt = 1,
        notes = listOf(BackupDetailNote(TargetType.NovelThread.name, 42, 0, "Restored", 1, 1)),
        bookmarks = listOf(BackupBookMark(ThreadPost.name, 42, 1, "Chapter", true, false, 1, 1)),
        readingState = BackupReadingState(readingTimeStats = listOf(BackupReadingTimeStat("2026-12-03", 3000, 1))),
    )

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

    @Test
    fun overwriteBackupRemovesAbsentReaderOverridesAndPublishesOnlyTheFinalRestoredValues() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        val retainedThread = ThreadId(42)
        val removedThread = ThreadId(43)
        val retainedKey = ImageReaderModeSyncKeys.thread(42, null)
        val removedKey = ImageReaderModeSyncKeys.thread(43, null)
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                first.reader.setThreadMode(retainedThread, null, ReadingMode.SCROLL_CONTINUOUS)
                first.reader.setThreadMode(removedThread, null, ReadingMode.SCROLL_CONTINUOUS)
                first.sync()
                second.sync()

                val backup = first.backup(retainedKey)
                backup.restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                val pending = first.pendingSettingsOperations()
                assertEquals(setOf(retainedKey, removedKey), pending.map { it.entityId.value }.toSet())
                assertEquals(2, pending.size)
                assertEquals(SyncOperationKind.Patch, pending.single { it.entityId.value == retainedKey }.kind)
                assertEquals(SyncOperationKind.Delete, pending.single { it.entityId.value == removedKey }.kind)
                first.sync()
                second.sync()
                assertEquals(ReadingMode.SINGLE_RTL, second.reader.getThreadMode(retainedThread, null))
                assertNull(second.reader.getThreadMode(removedThread, null))
            }
        }
    }

    @Test
    fun overwriteBackupCanClearManyReaderOverridesOnAnotherDevice() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val threads = (100..124).map(::ThreadId)
                threads.forEach { first.reader.setThreadMode(it, null, ReadingMode.SCROLL_CONTINUOUS) }
                first.sync()
                second.sync()
                first.backup(ImageReaderModeSyncKeys.thread(42, null))
                    .restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                threads.forEach { assertNull(second.reader.getThreadMode(it, null)) }
            }
        }
    }

    @Test
    fun failedBackupRestoreDoesNotQueueACompensatingSettingsChange() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        val thread = ThreadId(42)
        val key = ImageReaderModeSyncKeys.thread(42, null)
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, binding, remote, "first")
            device.reader.setThreadMode(thread, null, ReadingMode.SCROLL_CONTINUOUS)
            device.sync()
            val backup = device.backup(key) { stage -> check(stage != "after-settings") }
            assertTrue(backup.restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).isFailure)
            assertEquals(ReadingMode.SCROLL_CONTINUOUS, device.reader.getThreadMode(thread, null))
            assertTrue(device.pendingSettingsOperations().isEmpty())
        }
    }

    @Test
    fun confirmedChapterRestoreReplacesPriorClearAndClearsOmittedChaptersOnAnotherDevice() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                first.chapters.setRead(ThreadPost, 42, 1, "Original", true)
                first.chapters.setRead(ThreadPost, 42, 2, "Absent from backup", true)
                first.sync()
                second.sync()
                second.chapters.clearTarget(ThreadPost, 42, 1)
                second.sync()
                first.sync()
                assertNull(first.chapters.getEntry(ThreadPost, 42, 1))

                val file = YamiboBackupFile(appVersionCode = 1, createdAt = 1, readingState = BackupReadingState(
                    chapterState = listOf(BackupChapterState(ThreadPost.name, 42, 1, "Restored", false, 55, 4, 8, 5)),
                ))
                first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                assertEquals(55, first.chapters.getEntry(ThreadPost, 42, 1)?.progressPercent)
                assertNull(first.chapters.getEntry(ThreadPost, 42, 2))
                first.sync()
                second.sync()
                assertEquals(55, second.chapters.getEntry(ThreadPost, 42, 1)?.progressPercent)
                assertNull(second.chapters.getEntry(ThreadPost, 42, 2))
            }
        }
    }

    @Test
    fun restoredRssSubscriptionAndChapterSyncToAnotherDevicesLocalSubscriptionId() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                first.db.rssSearchSubscriptionQueries.insertSubscription(
                    "Local only", "unrelated", null, null, 1, 1, 1, null, null, null, null, null, 0,
                )
                val subscription = BackupRssSearchSubscription(
                    50, rssSearchSubscriptionSyncId("restored", null), "Restored", "restored", null, null, true, 1, 2,
                )
                val unrelatedId = first.db.rssSearchSubscriptionQueries.lastInsertedId().executeAsOne()
                val validHistory = BackupRssSearchReadingHistory(
                    50, "Restored", "restored", 1, 123, "Story", 4, 8, 4, 0, 5, null,
                )
                val file = YamiboBackupFile(appVersionCode = 1, createdAt = 1,
                    favorites = BackupFavorites(rssSubscriptions = listOf(subscription)),
                    readingState = BackupReadingState(
                        rssSearchHistory = listOf(validHistory, validHistory.copy(subscriptionId = unrelatedId)),
                        chapterState = listOf(
                            BackupChapterState(RssSearchThread.name, 50, 123, "Chapter", false, 55, 4, 8, 5),
                        ),
                    ),
                )
                val restored = first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                assertEquals(1, restored.skippedRecords)
                assertNull(first.db.rssSearchReadingHistoryQueries.getBySubscriptionId(unrelatedId).executeAsOneOrNull())
                first.sync()
                second.sync()
                val firstSubscription = first.db.rssSearchSubscriptionQueries.getAll().executeAsList()
                    .single { it.query == "restored" }
                val secondSubscription = second.db.rssSearchSubscriptionQueries.getAll().executeAsList().single()
                assertEquals("Restored", secondSubscription.title)
                assertTrue(firstSubscription.id != secondSubscription.id)
                assertEquals(55, second.chapters.getEntry(RssSearchThread, secondSubscription.id, 123)?.progressPercent)
                assertEquals(4L, second.db.rssSearchReadingHistoryQueries
                    .getBySubscriptionId(secondSubscription.id).executeAsOne().threadImagePageIndex)

                first.backup(file.copy(favorites = BackupFavorites(), readingState = BackupReadingState()))
                    .restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.db.rssSearchSubscriptionQueries.getAll().executeAsList().isEmpty())
            }
        }
    }

    @Test
    fun rssFavoriteRestoreAndSyncUseEachDevicesSubscriptionId() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                second.db.rssSearchSubscriptionQueries.insertSubscription(
                    "Unrelated", "unrelated", null, null, 1, 1, 1, null, null, null, null, null, 0,
                )
                val fixture = rssRelatedRecordsBackup()
                first.backup(fixture).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()

                val firstId = first.assertRssRelatedRecords()
                val secondId = second.assertRssRelatedRecords()
                assertTrue(firstId != secondId)
                // An older client could have materialized the wire value directly into SQLite.
                val secondEvent = second.db.favoriteUpdateEventQueries.getAll().executeAsList().single()
                val wireId = me.thenano.yamibo.yamibo_app.repository.rss.rssSyncReferenceId(
                    rssSearchSubscriptionSyncId("portable", null),
                )
                secondDriver.execute(null, "UPDATE FavoriteUpdateEvent SET targetId = $wireId WHERE id = ${secondEvent.id}", 0)
                second.createFavoriteUpdatesRepository()
                assertEquals(secondId, second.db.favoriteUpdateEventQueries.getById(secondEvent.id).executeAsOne().targetId)
                // Existing duplicate local rows should not make the stable subscription unresolvable.
                first.db.rssSearchSubscriptionQueries.insertSubscription(
                    "Duplicate", " PORTABLE ", null, null, 1, 1, 99, null, null, null, null, null, 0,
                )
                second.notes.saveNote(TargetType.RssSearch, secondId, 0, "Edited on the second device")
                second.bookmarks.setBookmarked(me.thenano.yamibo.yamibo_app.repository.BookMarkRepository.TargetType.RssSearchThread,
                    secondId, 456, "New chapter", true)
                second.sync()
                first.sync()
                assertEquals("Edited on the second device", first.notes.getNote(TargetType.RssSearch, firstId, 0)?.content)
                assertTrue(first.db.localBookMarkQueries.getAll().executeAsList().any { it.parentId == firstId && it.targetId == 456L })
                val event = first.db.favoriteUpdateEventQueries.getAll().executeAsList().single()
                first.createFavoriteUpdatesRepository().dismissEvent(event.id)
                first.sync()
                second.sync()
                assertEquals(first.db.favoriteUpdateEventQueries.getById(event.id).executeAsOne().dismissedAt,
                    second.db.favoriteUpdateEventQueries.getAll().executeAsList().single().dismissedAt)
            }
        }
    }

    @Test
    fun deletingRssFavoriteAlsoDeletesItsSubscriptionOnAnotherDevice() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val fixture = rssRelatedRecordsBackup()
                first.backup(fixture.copy(favorites = fixture.favorites.copy(items = emptyList(),
                    itemCategories = emptyList(), itemCollections = emptyList())))
                    .restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                val id = first.db.rssSearchSubscriptionQueries.getAll().executeAsList().single().id
                first.favorites.addRssSearchFavorite(id, "Saved search", null, null, emptyList(), emptyList())
                first.sync()
                second.sync()
                assertEquals("portable", second.db.rssSearchSubscriptionQueries.getAll().executeAsList().single().query)

                first.favorites.deleteFavoriteItems(setOf(first.db.localFavoriteItemQueries.getAll().executeAsList().single().id))
                first.sync()
                second.sync()
                assertTrue(first.db.rssSearchSubscriptionQueries.getAll().executeAsList().isEmpty())
                assertTrue(second.db.rssSearchSubscriptionQueries.getAll().executeAsList().isEmpty())
                assertTrue(second.db.localFavoriteItemQueries.getAll().executeAsList().isEmpty())
            }
        }
    }

    @Test
    fun legacyNumericRssNotesDoNotAttachToAnUnrelatedSubscription() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "legacy")
                val second = Device(secondDriver, binding, remote, "recipient")
                second.db.rssSearchSubscriptionQueries.insertSubscription(
                    "Unrelated", "unrelated", null, null, 1, 1, 1, null, null, null, null, null, 0,
                )
                val id = second.db.rssSearchSubscriptionQueries.lastInsertedId().executeAsOne()
                first.recordLegacyRssNote(id)
                first.sync()
                second.sync()
                assertNull(second.notes.getNote(TargetType.RssSearch, id, 0))
            }
        }
    }

    private fun rssRelatedRecordsBackup(): YamiboBackupFile {
        val sourceId = 50L
        val identity = favoriteUpdateEventIdentity("RssSearch", sourceId, null, "RssSearch", listOf(123L),
            false, 10, "New chapter", "Saved search")
        return YamiboBackupFile(appVersionCode = 1, createdAt = 1,
            favorites = BackupFavorites(
                rssSubscriptions = listOf(BackupRssSearchSubscription(sourceId,
                    rssSearchSubscriptionSyncId("portable", null), "Saved search", "portable", null, null, true, 1, 2)),
                categories = listOf(BackupFavoriteCategory(10, "rss-category", "RSS", 0, 1, 1)),
                collections = listOf(BackupFavoriteCollection(20, "rss-collection", 10, "Next", "default", 0, 1, 1)),
                items = listOf(BackupFavoriteItem(30, "RssSearch", sourceId, "Saved search", null, null, null, null, 0, 1, 1)),
                itemCategories = listOf(BackupFavoriteItemCategory(30, 10, 1)),
                itemCollections = listOf(BackupFavoriteItemCollection(30, 20, 1)),
            ),
            notes = listOf(BackupDetailNote("RssSearch", sourceId, 0, "Subscription note", 1, 2)),
            bookmarks = listOf(BackupBookMark("RssSearchThread", sourceId, 123, "Chapter", true, true, 1, 2)),
            favoriteUpdates = BackupFavoriteUpdates(events = listOf(BackupFavoriteUpdateEvent(
                identity.syncId, identity.sourceFingerprint, identity.sourceDiscriminator, "RssSearch", sourceId,
                null, null, null, "Saved search", "Chapter", "RssSearch", "New chapter", listOf(123L),
                null, 10, null, null, false,
            ))),
        )
    }

    private fun Device.assertRssRelatedRecords(): Long {
        val id = db.rssSearchSubscriptionQueries.getAll().executeAsList().single { it.query == "portable" }.id
        val favorite = db.localFavoriteItemQueries.getAll().executeAsList().single()
        assertEquals(id, favorite.targetId)
        assertEquals(favorite.id, db.localFavoriteItemCategoryCrossRefQueries.getAll().executeAsList().single().itemId)
        assertEquals(favorite.id, db.localFavoriteItemCollectionCrossRefQueries.getAll().executeAsList().single().itemId)
        assertEquals("Subscription note", db.detailNoteQueries.getByTarget("RssSearch", id, 0).executeAsOne().content)
        assertEquals(id, db.localBookMarkQueries.getAll().executeAsList().single().parentId)
        assertEquals(id, db.favoriteUpdateEventQueries.getAll().executeAsList().single().targetId)
        return id
    }

    @Test
    fun confirmedOverwriteRemovesMoreThanTwentyRssSubscriptionsOnTheOtherDevice() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val subscriptions = (1L..21L).map { id ->
                    val query = "topic $id"
                    BackupRssSearchSubscription(id, rssSearchSubscriptionSyncId(query, null), query, query,
                        null, null, true, 1, 2)
                }
                val file = YamiboBackupFile(appVersionCode = 1, createdAt = 1,
                    favorites = BackupFavorites(rssSubscriptions = subscriptions))
                first.backup(file).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                assertEquals(21, second.db.rssSearchSubscriptionQueries.getAll().executeAsList().size)

                first.backup(file.copy(favorites = BackupFavorites()))
                    .restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.db.rssSearchSubscriptionQueries.getAll().executeAsList().isEmpty())
            }
        }
    }

    @Test
    fun retryFindsAnUnverifiedJournalBeforeWritingAgain() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, binding, remote, "first")
            device.reader.setThreadMode(ThreadId(42), null, ReadingMode.SCROLL_CONTINUOUS)
            remote.loseNextAcknowledgement = true

            assertIs<OperationSyncResult.RetryScheduled>(device.syncOnce())
            assertEquals(1, device.pendingSettingsOperations().size)

            device.sync()
            assertEquals(listOf(false, true), remote.discoveryRequests)
        }
    }

    @Test
    fun backgroundSyncRefreshesAnOpenChapterListOnAnotherConnection() = runBlocking {
        val file = Files.createTempFile("yamibo-appsync", ".db")
        val url = "jdbc:sqlite:$file"
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { writerDriver ->
                JdbcSqliteDriver(url).use { workerDriver ->
                    val writer = Device(writerDriver, binding, remote, "writer")
                    val worker = Device(workerDriver, binding, remote, "worker")
                    JdbcSqliteDriver(url).use { foregroundDriver ->
                        val foreground = ChapterStateRepositoryImpl(Database(foregroundDriver))
                        val updates = Channel<Boolean?>(Channel.UNLIMITED)
                        val observer = launch {
                            foreground.observeEntriesByParent(ThreadPost, 42L).collect { entries ->
                                updates.send(entries[7L]?.read)
                            }
                        }
                        try {
                            assertNull(withTimeout(3_000) { updates.receive() })

                            writer.chapters.setRead(ThreadPost, 42L, 7L, "Chapter", true)
                            writer.sync()
                            worker.sync()
                            assertEquals(true, foreground.getEntry(ThreadPost, 42L, 7L)?.read)
                            assertEquals(true, withTimeout(3_000) { updates.receive() })

                            writer.chapters.clearTarget(ThreadPost, 42L, 7L)
                            writer.sync()
                            worker.sync()
                            assertNull(withTimeout(3_000) { updates.receive() })
                        } finally {
                            observer.cancelAndJoin()
                        }
                    }
                }
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun backgroundSyncInvalidatesOpenFavoritesWhenItRestoresOrClearsAGroup() = runBlocking {
        val file = Files.createTempFile("yamibo-appsync-favorites", ".db")
        val url = "jdbc:sqlite:$file"
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        val empty = YamiboBackupFile(appVersionCode = 1, createdAt = 1)
        val backup = empty.copy(favorites = BackupFavorites(
            categories = listOf(BackupFavoriteCategory(10, "background-category", "Saved", 0, 1, 1)),
        ))
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { writerDriver ->
                JdbcSqliteDriver(url).use { workerDriver ->
                    val writer = Device(writerDriver, binding, remote, "writer")
                    val worker = Device(workerDriver, binding, remote, "worker")
                    JdbcSqliteDriver(url).use { foregroundDriver ->
                        val foreground = FavoriteStoreRepositoryImpl(Database(foregroundDriver))
                        val updates = Channel<List<String>>(Channel.UNLIMITED)
                        val observer = launch {
                            foreground.favoriteItemRevision
                                .map { foreground.getCategories().map { it.name } }
                                .distinctUntilChanged()
                                .collect { updates.send(it) }
                        }
                        try {
                            assertEquals(emptyList(), withTimeout(3_000) { updates.receive() })
                            writer.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                            writer.sync()
                            worker.sync()
                            assertEquals(listOf("Saved"), foreground.getCategories().map { it.name })
                            assertEquals(listOf("Saved"), withTimeout(3_000) { updates.receive() })

                            writer.backup(empty).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                            writer.sync()
                            worker.sync()
                            assertEquals(emptyList(), withTimeout(3_000) { updates.receive() })
                        } finally {
                            observer.cancelAndJoin()
                        }
                    }
                }
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun restoredImageHistoryAndItsAnchorsSyncAndCanBeRemovedByOverwrite() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val empty = YamiboBackupFile(appVersionCode = 1, createdAt = 1)
                val backup = empty.copy(readingState = BackupReadingState(imageHistory = listOf(
                    BackupImageReadingHistory(41, 42, 3, 8, 3, 0, 10, floorPid = 43,
                        sourceId = "image-3", imageOccurrence = 1, forumPage = 2, scopeAuthor = 23),
                )))

                first.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                val restored = second.db.imageReadingHistoryQueries.getAllWithAnchors().executeAsList().single()
                assertEquals(3L, restored.pageIndex)
                assertEquals(43L, restored.floorPid)
                assertEquals("image-3", restored.sourceId)
                assertEquals(23L, restored.scopeAuthor)

                first.backup(empty).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.db.imageReadingHistoryQueries.getAllWithAnchors().executeAsList().isEmpty())
            }
        }
    }

    @Test
    fun restoreSynchronizesFavoriteUpdateEventsAndResetsOmittedFilters() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "first")
                val second = Device(secondDriver, binding, remote, "second")
                val category = BackupFavoriteCategory(10, "category-updates", "Updates", 0, 1, 1)
                val identity = favoriteUpdateEventIdentity("ThreadNovel", 42, null, "NovelThread", listOf(43),
                    false, 10, "New chapter", "Story")
                val event = BackupFavoriteUpdateEvent(
                    identity.syncId, identity.sourceFingerprint, identity.sourceDiscriminator,
                    "ThreadNovel", 42, null, 44, "Forum", "Story", "Chapter", "NovelThread", "New chapter",
                    listOf(43), null, 10, 11, null, false,
                )
                val backup = YamiboBackupFile(appVersionCode = 1, createdAt = 1,
                    favorites = BackupFavorites(categories = listOf(category)),
                    favoriteUpdates = BackupFavoriteUpdates(listOf(event), listOf(BackupFavoriteUpdateFidFilter(44, false)),
                        listOf(BackupFavoriteUpdateCategoryFilter("category-updates", false))),
                )
                first.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                assertEquals(11L, second.db.favoriteUpdateEventQueries.getAll().executeAsList().single().readAt)
                assertEquals(0L, second.db.favoriteUpdateFidChoiceQueries.getAll().executeAsList().single().enabled)
                assertEquals(0L, second.db.favoriteUpdateCategoryChoiceQueries.getAll().executeAsList().single().enabled)

                first.backup(backup.copy(favoriteUpdates = BackupFavoriteUpdates()))
                    .restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
                first.sync()
                second.sync()
                assertTrue(second.db.favoriteUpdateEventQueries.getAll().executeAsList().isEmpty())
                assertEquals(1L, second.db.favoriteUpdateFidChoiceQueries.getAll().executeAsList().single().enabled)
                assertEquals(1L, second.db.favoriteUpdateCategoryChoiceQueries.getAll().executeAsList().single().enabled)

                first.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).getOrThrow()
                first.sync()
                second.sync()
                val localEvent = first.db.favoriteUpdateEventQueries.getAll().executeAsList().single()
                first.createFavoriteUpdatesRepository().dismissEvent(localEvent.id)
                first.sync()
                second.sync()
                assertEquals(first.db.favoriteUpdateEventQueries.getById(localEvent.id).executeAsOne().dismissedAt,
                    second.db.favoriteUpdateEventQueries.getAll().executeAsList().single().dismissedAt)
            }
        }
    }

    @Test
    fun invalidFavoriteUpdateModeIsRejectedOnRestoreAndIgnoredWhenAlreadyStored() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, SyncAccountBinding("test-account"), MemoryJournalRemote(), "first")
            val identity = favoriteUpdateEventIdentity("ThreadNovel", 42, null, "UnknownMode", listOf(43),
                false, 10, "New chapter", "Story")
            val event = BackupFavoriteUpdateEvent(
                identity.syncId, identity.sourceFingerprint, identity.sourceDiscriminator,
                "ThreadNovel", 42, null, 44, "Forum", "Story", "Chapter", "UnknownMode", "New chapter",
                listOf(43), null, 10, null, null, false,
            )
            val backup = YamiboBackupFile(appVersionCode = 1, createdAt = 1,
                favoriteUpdates = BackupFavoriteUpdates(events = listOf(event)))
            assertTrue(device.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Merge).isFailure)
            assertTrue(device.db.favoriteUpdateEventQueries.getAll().executeAsList().isEmpty())

            device.db.favoriteUpdateEventQueries.upsertBySyncId(
                "ThreadNovel", 42, null, 44, "Forum", "Story", "Chapter", "UnknownMode", "New chapter",
                "43", null, 10, null, null, 0, identity.syncId, identity.sourceFingerprint, identity.sourceDiscriminator,
            )
            assertTrue(device.createFavoriteUpdatesRepository().getActiveEvents().isEmpty())
        }
    }

    @Test
    fun backendSwitchSeedsEmptyDestinationWithTheLocalReaderPreference() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val destination = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, binding, destination, "switch-test")
            val service = device.createAppSyncService()
            val thread = ThreadId(42)
            device.reader.setThreadMode(thread, null, ReadingMode.SCROLL_CONTINUOUS)
            val store = SqlDelightAppSyncOperationStore(device.db)
            val oldOperation = store.pendingOperations().single()

            service.switchBackend(AppSyncBackend.PAN_CLOUD)

            val installation = requireNotNull(store.installation())
            assertNull(installation.accountBinding)
            assertEquals(AppSyncInstallationState.Unbound, installation.state)
            assertTrue(store.pendingOperations().isEmpty())
            assertEquals(ReadingMode.SCROLL_CONTINUOUS, device.reader.getThreadMode(thread, null))
            val source = device.backup(YamiboBackupFile(appVersionCode = 1, createdAt = 1))
            val coordinator = BootstrapCoordinator(store, destination, device.state, nowMillis = { 100L }) {
                CapturedBootstrapSnapshot(BackupSnapshotMigrationPlanner().plan(source.createAppSyncSnapshot(null)), "fixture")
            }
            val result = assertIs<AppSyncBootstrapResult.Ready>(coordinator.bootstrap(binding))
            assertEquals(AppSyncBootstrapMode.Seed, result.mode)
            val migrated = store.pendingOperations().single()
            assertEquals(oldOperation.entityId, migrated.entityId)
            assertTrue(migrated.replicaKey != oldOperation.replicaKey)
            assertEquals(1L, migrated.sequence.value)
            device.sync()
            val uploaded = assertIs<AppSyncJournalLoadResult.Success>(destination.loadJournals(binding, true))
            assertEquals(listOf(migrated), uploaded.journals.single().payload.operations)
        }
    }

    @Test
    fun olderBackupCannotChangeTheSelectedBackendWithoutRebinding() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val binding = SyncAccountBinding("test-account")
            val device = Device(driver, binding, MemoryJournalRemote(), "backup-backend")
            val backend = AppSettingsRepository(device.settings).appSyncBackend
            backend.setValue(AppSyncBackend.PAN_CLOUD)
            val backup = YamiboBackupFile(appVersionCode = 1, createdAt = 1, settings = listOf(
                BackupSetting(backend.storageKey, BackupSettingType.Enum, AppSyncBackend.FORUM.name),
            ))
            device.backup(backup).restoreBackup("fixture", BackupRepository.RestoreMode.Overwrite).getOrThrow()
            assertEquals(AppSyncBackend.PAN_CLOUD, backend.getValue())
            assertEquals(binding, SqlDelightAppSyncOperationStore(device.db).installation()?.accountBinding)
        }
    }

    @Test
    fun joiningExistingCloudKeepsCloudSettingsAndImportsMissingLocalPreferences() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { firstDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { secondDriver ->
                val first = Device(firstDriver, binding, remote, "cloud-owner")
                val source = AppSettingsRepository(first.settings)
                source.themeMode.setValue(AppThemeMode.DARK)
                source.language.setValue(AppLanguage.ENGLISH)
                first.sync()
                first.settings.remove(source.language.storageKey)
                first.sync()

                val second = Device(secondDriver, binding, remote, "joining-device")
                val secondStore = SqlDelightAppSyncOperationStore(second.db)
                secondStore.resetBackendBinding()
                val local = AppSettingsRepository(second.settings)
                local.themeMode.setValue(AppThemeMode.LIGHT)
                local.language.setValue(AppLanguage.SIMPLIFIED_CHINESE)
                val thread = ThreadId(42)
                second.reader.setThreadMode(thread, null, ReadingMode.SCROLL_CONTINUOUS)
                val repository = second.backup(YamiboBackupFile(appVersionCode = 1, createdAt = 1))
                val coordinator = BootstrapCoordinator(secondStore, remote, second.state, nowMillis = { 100L }) {
                    val snapshot = repository.createAppSyncSnapshot(null)
                    val settings = listOf(
                        BackupSetting(local.themeMode.storageKey, BackupSettingType.Enum, local.themeMode.getValue().name),
                        BackupSetting(local.language.storageKey, BackupSettingType.Enum, local.language.getValue().name),
                    )
                    CapturedBootstrapSnapshot(BackupSnapshotMigrationPlanner().plan(
                        snapshot.copy(settings = snapshot.settings + settings),
                    ), "fixture")
                }

                assertEquals(AppSyncBootstrapMode.Join, assertIs<AppSyncBootstrapResult.Ready>(coordinator.bootstrap(binding)).mode)
                assertEquals(AppThemeMode.DARK, local.themeMode.getValue())
                assertEquals(local.language.default, local.language.getValue())
                assertEquals(ReadingMode.SCROLL_CONTINUOUS, second.reader.getThreadMode(thread, null))
                assertEquals(ImageReaderModeSyncKeys.thread(42, null), secondStore.pendingOperations().single().entityId.value)
                second.sync()
                first.sync()
                assertEquals(AppThemeMode.DARK, source.themeMode.getValue())
                assertEquals(source.language.default, source.language.getValue())
                assertEquals(ReadingMode.SCROLL_CONTINUOUS, first.reader.getThreadMode(thread, null))
            }
        }
    }

    @Test
    fun olderDeviceSnapshotKeepsFutureThemeValueAndDoesNotQueueADefault() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        val remote = MemoryJournalRemote()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { newDriver ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { oldDriver ->
                val newer = Device(newDriver, binding, remote, "newer")
                val older = Device(oldDriver, binding, remote, "older")
                val registry = AppSettingsRepository(older.settings)
                val themeKey = registry.themeMode.storageKey
                newer.settings.putString(themeKey, "FUTURE_MODE")
                newer.sync()
                older.sync()
                assertEquals(registry.themeMode.default, registry.themeMode.getValue())

                val repository = older.backup(YamiboBackupFile(appVersionCode = 1, createdAt = 1),
                    settingsRegistries = listOf(registry))
                val snapshot = repository.createAppSyncSnapshot(null)
                assertEquals("FUTURE_MODE", snapshot.settings.single { it.key == themeKey }.value)
                val drafts = BackupSnapshotMigrationPlanner().plan(snapshot)
                assertEquals(emptyList(), LocalProjectionRepairPlanner().plan(drafts, older.state.currentState()))
            }
        }
    }

    @Test
    fun deletedPreferenceIgnoresStalePlatformValueAfterBackendReset() = runBlocking {
        val remote = MemoryJournalRemote()
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, binding, remote, "deleted-preference")
            val registry = AppSettingsRepository(device.settings)
            val key = registry.themeMode.storageKey
            val service = device.createAppSyncService()
            registry.themeMode.setValue(AppThemeMode.DARK)
            device.settings.remove(key)

            // A raw value can remain if the app is interrupted after the SQL commit.
            device.rawSettings.putString(key, AppThemeMode.DARK.name)
            SqlDelightAppSyncOperationStore(device.db).resetBackendBinding()
            assertEquals(registry.themeMode.default, registry.themeMode.getValue())
            assertTrue(!device.settings.hasKey(key))
            service.registerSyncableSettings(listOf(registry))
            assertEquals(registry.themeMode.default, registry.themeMode.getValue())
            val backup = device.backup(YamiboBackupFile(appVersionCode = 1, createdAt = 1),
                settingsRegistries = listOf(registry))
            assertTrue(backup.createAppSyncSnapshot(null).settings.none { it.key == key })

            registry.themeMode.setValue(AppThemeMode.DARK)
            assertEquals(AppThemeMode.DARK, registry.themeMode.getValue())
            assertTrue(device.settings.hasKey(key))
        }
    }

    @Test
    fun backupEnumeratesCommittedBoardModesAndKeepsUnknownModeNames() = runBlocking {
        val binding = SyncAccountBinding("test-account")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val device = Device(driver, binding, MemoryJournalRemote(), "board-modes")
            val prefix = "appsettings.forumReadingMode."
            val committed = "${prefix}42"
            val legacy = "${prefix}43"
            val deleted = "${prefix}44"
            val future = "${prefix}45"

            device.settings.putString(committed, "SmartComic")
            device.rawSettings.remove(committed)
            device.rawSettings.putString(legacy, "Novel")
            device.settings.putString(deleted, "Novel")
            device.settings.remove(deleted)
            device.rawSettings.putString(deleted, "Novel")
            device.settings.putString(future, "FutureReader")
            device.rawSettings.remove(future)
            device.settings.putString("appsettings.ForumReadingMode.46", "Novel")

            assertEquals(setOf(committed, legacy, future), device.settings.keysWithPrefix(prefix))

            val repository = device.backup(YamiboBackupFile(appVersionCode = 1, createdAt = 1))
            val settings = repository.createAppSyncSnapshot(null).settings.associate { it.key to it.value }
            assertEquals(mapOf(committed to "SmartComic", legacy to "Novel", future to "FutureReader"), settings)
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
        val chapters = ChapterStateRepositoryImpl(db, recorder)
        val notes = DetailNoteRepositoryImpl(db, recorder)
        val bookmarks = me.thenano.yamibo.yamibo_app.repository.bookmark.BookMarkRepositoryImpl(db, recorder)

        fun recordLegacyRssNote(localId: Long) {
            recorder.record("detail-note", "RssSearch|$localId|0", SyncOperationKind.Put,
                mapOf("targetType" to "RssSearch", "targetId" to localId.toString(), "authorId" to "0",
                    "content" to "Legacy note", "createdAt" to "1", "updatedAt" to "2")) {}
        }

        val favorites = FavoriteStoreRepositoryImpl(db, recorder)
        private val engine = OperationSyncEngine(store, remote, state, nowMillis = { 100L }, ownerId = { name })

        fun createAppSyncService(): AppSyncService {
            rawSettings.putString("appsync.database_generation", "database-$name")
            val auth = Proxy.newProxyInstance(AuthRepository::class.java.classLoader, arrayOf(AuthRepository::class.java)) { _, method, _ ->
                when (method.name) {
                    "getCookieStore" -> object : CookieStore {
                        override fun save(value: String) = Unit
                        override fun load(): String? = null
                        override fun clear() = Unit
                    }
                    "getYamiboClient" -> YamiboClient(timeoutMillis = 60_000L)
                    else -> error("Unexpected auth call: ${method.name}")
                }
            } as AuthRepository
            return AppSyncService(db, rawSettings, auth, nowMillis = { 100L })
        }

        fun createFavoriteUpdatesRepository() = FavoriteUpdateRepositoryImpl(
            db, favorites, unusedRepository<ThreadRepository>(), unusedRepository<TagRepository>(),
            unusedRepository<RssSearchSubscriptionRepository>(), recorder,
        )

        private inline fun <reified T> unusedRepository(): T = Proxy.newProxyInstance(
            T::class.java.classLoader, arrayOf(T::class.java),
        ) { _, method, _ -> error("Unexpected repository call: ${method.name}") } as T

        fun pendingOperations() = store.pendingOperations()

        fun pendingSettingsOperations() = pendingOperations().filter { it.domainId.value == "settings" }

        fun backup(key: String, injectFailure: ((String) -> Unit)? = null) = backup(
            YamiboBackupFile(appVersionCode = 1, createdAt = 1L, settings = listOf(
                BackupSetting(key, BackupSettingType.String, ReadingMode.SINGLE_RTL.name),
            )), injectFailure = injectFailure,
        )

        fun backup(
            file: YamiboBackupFile,
            settingsRegistries: List<SettingsRegistry> = emptyList(),
            injectFailure: ((String) -> Unit)? = null,
        ): BackupRepositoryImpl {
            val fixture = object : BackupStorageProvider {
                override suspend fun readBackupFile(sourceUri: String) =
                    Result.success(Json.encodeToString(YamiboBackupFile.serializer(), file).encodeToByteArray())
                override suspend fun getSelectedFolderLabel(): String? = null
                override suspend fun setSelectedFolder(uri: String): Result<Unit> = error("Read-only fixture")
                override suspend fun writeBackupFile(fileName: String, bytes: ByteArray): Result<BackupRepository.BackupFileInfo> =
                    error("Read-only fixture")
                override suspend fun listBackupFiles() = emptyList<BackupRepository.BackupFileInfo>()
                override suspend fun getBackupStorageBytes() = 0L
                override suspend fun deleteBackupFile(fileInfo: BackupRepository.BackupFileInfo): Result<Unit> =
                    error("Read-only fixture")
            }
            return BackupRepositoryImpl(db, settings, settingsRegistries, fixture, 1, injectFailure)
        }

        suspend fun syncOnce() = engine.synchronize(binding, FormHash("test-form-hash"))

        suspend fun sync() {
            val result = syncOnce()
            assertIs<OperationSyncResult.Converged>(result, "$name sync returned $result")
            assertEquals(emptyList(), store.pendingOperations())
        }
    }

    private class MemoryJournalRemote : AppSyncJournalRemote {
        private val journals = linkedMapOf<SyncReplicaKey, LoadedAppSyncJournal>()
        private var revision = 0
        var loseNextAcknowledgement = false
        val discoveryRequests = mutableListOf<Boolean>()
        private var hiddenReplica: SyncReplicaKey? = null

        override suspend fun loadJournals(accountBinding: SyncAccountBinding, forceDiscovery: Boolean): AppSyncJournalLoadResult {
            discoveryRequests += forceDiscovery
            if (forceDiscovery) hiddenReplica = null
            return AppSyncJournalLoadResult.Success(journals.filter { (replica, journal) ->
                replica != hiddenReplica && journal.payload.accountBinding == accountBinding
            }.values.toList())
        }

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
            if (loseNextAcknowledgement) {
                loseNextAcknowledgement = false
                hiddenReplica = replica
                return AppSyncJournalPublishResult.Unknown("Published journal is missing from the cached index")
            }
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
        override fun keysWithPrefix(prefix: String) = values.keys.filterTo(linkedSetOf()) { it.startsWith(prefix) }
    }
}
