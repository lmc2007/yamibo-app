package me.thenano.yamibo.yamibo_app.repository.chapterstate

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis
import me.thenano.yamibo.yamibo_app.LocalChapterState
import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncMutationRecorder
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncScalarSettingsProjection
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncService
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft

class ChapterStateRepositoryImpl internal constructor(
    private val db: Database,
    private val recorder: AppSyncMutationRecorder?,
) : ChapterStateRepository {
    constructor(db: Database) : this(db, null)

    companion object {
        fun withAppSync(db: Database, appSync: AppSyncService?): ChapterStateRepository =
            ChapterStateRepositoryImpl(db, appSync?.mutationRecorder)
    }

    private val queries = db.localChapterStateQueries

    override suspend fun getEntry(
        targetType: ChapterStateRepository.TargetType,
        parentId: Long,
        targetId: Long,
    ): ChapterStateRepository.Entry? = withContext(Dispatchers.IO) {
        queries.getByTarget(targetType.name, parentId, targetId).executeAsOneOrNull()?.toEntry()
    }

    override suspend fun getEntriesByParent(
        targetType: ChapterStateRepository.TargetType,
        parentId: Long,
    ): List<ChapterStateRepository.Entry> = withContext(Dispatchers.IO) {
        queries.getByParent(targetType.name, parentId).executeAsList().map { it.toEntry() }
    }

    override suspend fun getAllEntries(): List<ChapterStateRepository.Entry> = withContext(Dispatchers.IO) {
        queries.getAll().executeAsList().map { it.toEntry() }
    }

    override fun observeEntriesByParent(
        targetType: ChapterStateRepository.TargetType,
        parentId: Long,
    ): Flow<Map<Long, ChapterStateRepository.Entry>> =
        queries.getByParent(targetType.name, parentId)
            .asFlow()
            // The background sync worker commits through a separate SQLite driver.
            .combine(AppSyncScalarSettingsProjection.revisions) { query, _ -> query }
            .mapToList(Dispatchers.IO)
            .map { entries -> entries.associate { it.targetId to it.toEntry() } }
            .distinctUntilChanged()

    override suspend fun upsertProgress(
        targetType: ChapterStateRepository.TargetType,
        parentId: Long,
        targetId: Long,
        title: String,
        progressPercent: Int,
        read: Boolean,
        lastPageIndex: Int?,
        totalPages: Int?,
    ): Unit = withContext(Dispatchers.IO) {
        applyUpdates(listOf(ChapterStateRepository.ProgressUpdate(
            targetType, parentId, targetId, title, progressPercent, read, lastPageIndex, totalPages,
        )))
    }

    override suspend fun setRead(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
        title: String,
        read: Boolean,
    ): Unit = withContext(Dispatchers.IO) {
        db.transaction {
            val existing = queries.getByTarget(targetType.name, parentId, targetId).executeAsOneOrNull()
            val next = ChapterSyncValue(
                title.ifBlank { existing?.title.orEmpty() }, read, if (read) 100 else 0,
                existing?.lastPageIndex.takeIf { read }, existing?.totalPages.takeIf { read }, currentTimeMillis(),
            )
            record(listOfNotNull(syncKey(targetType, parentId, targetId)?.draft(next))) {
                write(targetType, parentId, targetId, next)
            }
        }
    }

    override suspend fun applyProgressUpdates(updates: List<ChapterStateRepository.ProgressUpdate>) =
        withContext(Dispatchers.IO) { applyUpdates(updates) }

    private fun applyUpdates(updates: List<ChapterStateRepository.ProgressUpdate>) {
        db.transaction {
            val drafts = mutableListOf<LocalSyncOperationDraft>()
            updates.forEach { update ->
                val old = queries.getByTarget(update.targetType.name, update.parentId, update.targetId)
                    .executeAsOneOrNull()
                val progress = update.progressPercent.coerceIn(0, 100)
                val read = old?.read == 1L || update.read || progress == 100
                val next = ChapterSyncValue(
                    update.title.ifBlank { old?.title.orEmpty() }, read, if (read) 100L else progress.toLong(),
                    update.lastPageIndex?.toLong(), update.totalPages?.toLong(), currentTimeMillis(),
                )
                if (old != null && next == ChapterSyncValue(old.title, old.read != 0L,
                        old.progressPercent, old.lastPageIndex, old.totalPages, next.updatedAt)) return@forEach
                write(update.targetType, update.parentId, update.targetId, next)
                syncKey(update.targetType, update.parentId, update.targetId)?.let { drafts += it.draft(next) }
            }
            record(drafts) {}
        }
    }

    override suspend fun clearTarget(targetType: TargetType, parentId: Long, targetId: Long): Unit =
        withContext(Dispatchers.IO) {
            db.transaction {
                record(listOfNotNull(syncKey(targetType, parentId, targetId)?.draft(null))) {
                    clearChapterProjection(db, targetType, parentId, targetId, currentTimeMillis())
                }
            }
        }

    override suspend fun clearParent(targetType: TargetType, parentId: Long): Unit = withContext(Dispatchers.IO) {
        db.transaction {
            val chapters = queries.getByParent(targetType.name, parentId).executeAsList()
            val drafts = chapters.mapNotNull { syncKey(targetType, parentId, it.targetId)?.draft(null) }
            record(drafts) {
                val now = currentTimeMillis()
                chapters.forEach { clearChapterProjection(db, targetType, parentId, it.targetId, now) }
            }
        }
    }

    private fun syncKey(type: TargetType, parentId: Long, targetId: Long): ChapterSyncKey? {
        val parent = if (type == TargetType.RssSearchThread) {
            val subscription = db.rssSearchSubscriptionQueries.getById(parentId).executeAsOneOrNull() ?: return null
            rssSearchSubscriptionSyncId(subscription.query, subscription.forumId)
        } else parentId.toString()
        return ChapterSyncKey(type, parent, targetId)
    }

    private fun write(type: TargetType, parentId: Long, targetId: Long, state: ChapterSyncValue) {
        queries.upsert(type.name, parentId, targetId, state.title, if (state.read) 1L else 0L,
            state.progressPercent, state.lastPageIndex, state.totalPages, state.updatedAt)
    }

    private fun record(drafts: List<LocalSyncOperationDraft>, mutation: () -> Unit) {
        val activeRecorder = recorder
        if (activeRecorder == null) mutation()
        else activeRecorder.recordBatch(drafts) { mutation() }
    }

    private fun LocalChapterState.toEntry(): ChapterStateRepository.Entry {
        return ChapterStateRepository.Entry(
            targetType = ChapterStateRepository.TargetType.fromStorage(targetType),
            parentId = parentId,
            targetId = targetId,
            title = title,
            read = read != 0L,
            progressPercent = progressPercent.toInt(),
            lastPageIndex = lastPageIndex?.toInt(),
            totalPages = totalPages?.toInt(),
            updatedAt = updatedAt,
        )
    }
}
