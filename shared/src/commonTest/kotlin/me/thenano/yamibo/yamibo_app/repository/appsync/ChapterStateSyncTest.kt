package me.thenano.yamibo.yamibo_app.repository.appsync

import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.BackupSnapshotMigrationPlanner
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationReducer
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.*
import me.thenano.yamibo.yamibo_app.repository.backup.*
import me.thenano.yamibo.yamibo_app.repository.chapterstate.ChapterSyncKey
import me.thenano.yamibo.yamibo_app.repository.chapterstate.ChapterSyncValue
import me.thenano.yamibo.yamibo_app.repository.chapterstate.draft
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChapterStateSyncTest {
    @Test
    fun bootstrapUsesSubscriptionIdentityAndKeepsUnreadAndClearForRepair() {
        val subscriptionKey = rssSearchSubscriptionSyncId("  slow  burn  ", 26)
        val subscription = BackupRssSearchSubscription(10, subscriptionKey, "RSS", "slow burn", 26, null, true, 1, 1)
        val unread = BackupChapterState("RssSearchThread", 10, 40, "First", false, 0, null, null, 5)
        val clear = unread.copy(targetId = 41, cleared = true)
        val orphan = unread.copy(parentId = 99)
        fun plan(localId: Long) = BackupSnapshotMigrationPlanner().plan(YamiboBackupFile(
            appVersionCode = 1,
            createdAt = 10,
            favorites = BackupFavorites(rssSubscriptions = listOf(subscription.copy(localId = localId))),
            readingState = BackupReadingState(chapterState = listOf(unread.copy(parentId = localId),
                clear.copy(parentId = localId), orphan)),
        )).filter { it.domainId.value == "settings" }.associateBy { it.entityId.value }
        val drafts = plan(10)
        assertEquals(drafts, plan(190))
        assertEquals(2, drafts.size)
        val unreadDraft = drafts.getValue(ChapterSyncKey(TargetType.RssSearchThread, subscriptionKey, 40).value)
        assertEquals(ChapterSyncValue("First", false, 0, null, null, 5),
            ChapterSyncValue.decode(unreadDraft.fields["value"]))
        assertEquals("null", drafts.getValue(ChapterSyncKey(TargetType.RssSearchThread, subscriptionKey, 41).value).fields["value"])
    }

    @Test
    fun settingsReducerReplaysReadUnreadAndClearAsWholeValues() {
        val key = ChapterSyncKey(TargetType.TagMangaThread, "26", 40)
        val read = ChapterSyncValue("Chapter", true, 100, 8, 9, 1)
        val unread = read.copy(read = false, progressPercent = 0, lastPageIndex = null, totalPages = null, updatedAt = 2)
        val reducer = OperationReducer()
        var current = reducer.reduce(emptyMap(), emptyList()).entities
        listOf(read, unread, null).forEachIndexed { index, state ->
            val draft = key.draft(state)
            val deviceId = SyncDeviceId("device")
            val epoch = SyncDeviceEpoch("epoch")
            val sequence = SyncSequence(index + 1L)
            val result = reducer.reduce(current, listOf(SyncOperation(
                operationId = SyncOperation.idFor(deviceId, epoch, sequence),
                deviceId = deviceId,
                deviceEpoch = epoch,
                sequence = sequence,
                accountBinding = SyncAccountBinding("account"),
                domainId = draft.domainId,
                entityId = draft.entityId,
                kind = draft.kind,
                fields = draft.fields,
                createdAtEpochMillis = index + 1L,
                origin = SyncOperationOrigin.UserAction,
            )))
            assertTrue(result.quarantined.isEmpty())
            assertEquals(draft.fields["value"], result.entities.values.single().fields.getValue("value").value)
            current = result.entities
        }
    }
}
