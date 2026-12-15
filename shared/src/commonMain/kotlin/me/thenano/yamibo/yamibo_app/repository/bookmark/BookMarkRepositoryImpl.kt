package me.thenano.yamibo.yamibo_app.repository.bookmark

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.LocalBookMark
import me.thenano.yamibo.yamibo_app.repository.BookMarkRepository
import me.thenano.yamibo.yamibo_app.repository.BookMarkRepository.Entry
import me.thenano.yamibo.yamibo_app.repository.BookMarkRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncMutationRecorder
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.rss.rssSyncReferenceId
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis

class BookMarkRepositoryImpl internal constructor(
    private val db: Database,
    private val mutationRecorder: AppSyncMutationRecorder? = null,
) : BookMarkRepository {
    private val queries = db.localBookMarkQueries

    override suspend fun getEntry(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
    ): Entry? {
        return queries.getByTarget(targetType.name, parentId, targetId).executeAsOneOrNull()?.toEntry()
    }

    override suspend fun getEntriesByParent(
        targetType: TargetType,
        parentId: Long,
    ): List<Entry> {
        return queries.getByParent(targetType.name, parentId).executeAsList().map { it.toEntry() }
    }

    override suspend fun getAllEntries(): List<Entry> {
        return queries.getAll().executeAsList().map { it.toEntry() }
    }

    override suspend fun setBookmarked(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
        title: String,
        bookmarked: Boolean,
    ) {
        upsertState(targetType, parentId, targetId, title, bookmarked = bookmarked, read = null)
    }

    override suspend fun setRead(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
        title: String,
        read: Boolean,
    ) {
        upsertState(targetType, parentId, targetId, title, bookmarked = null, read = read)
    }

    override suspend fun clearTarget(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
    ) {
        val existing = queries.getByTarget(targetType.name, parentId, targetId)
            .executeAsOneOrNull()
            ?: return
        deleteExisting(existing)
    }

    override suspend fun clearParent(targetType: TargetType, parentId: Long) {
        queries.getByParent(targetType.name, parentId).executeAsList().forEach(::deleteExisting)
    }

    private fun upsertState(
        targetType: TargetType,
        parentId: Long,
        targetId: Long,
        title: String,
        bookmarked: Boolean?,
        read: Boolean?,
    ) {
        val existing = queries.getByTarget(targetType.name, parentId, targetId).executeAsOneOrNull()
        val now = currentTimeMillis()
        val nextBookmarked = bookmarked ?: ((existing?.bookmarked ?: 0L) != 0L)
        val nextRead = read ?: ((existing?.read ?: 0L) != 0L)
        val nextTitle = title.ifBlank { existing?.title.orEmpty() }
        val createdAt = existing?.createdAt ?: now
        val delete = !nextBookmarked && !nextRead
        if (delete && existing == null) return
        mutate(
            targetType = targetType.name,
            parentId = parentId,
            targetId = targetId,
            kind = when {
                delete -> SyncOperationKind.Delete
                existing == null -> SyncOperationKind.Put
                else -> SyncOperationKind.Patch
            },
            fields = fields(nextTitle, nextBookmarked, nextRead, createdAt, now),
        ) {
            if (delete) {
                queries.deleteByTarget(targetType.name, parentId, targetId)
            } else {
                queries.upsert(
                    targetType = targetType.name,
                    parentId = parentId,
                    targetId = targetId,
                    title = nextTitle,
                    bookmarked = if (nextBookmarked) 1L else 0L,
                    read = if (nextRead) 1L else 0L,
                    createdAt = createdAt,
                    updatedAt = now,
                )
            }
        }
    }

    private fun deleteExisting(existing: LocalBookMark) {
        mutate(
            targetType = existing.targetType,
            parentId = existing.parentId,
            targetId = existing.targetId,
            kind = SyncOperationKind.Delete,
            fields = fields(
                title = existing.title,
                bookmarked = existing.bookmarked != 0L,
                read = existing.read != 0L,
                createdAt = existing.createdAt,
                updatedAt = currentTimeMillis(),
            ),
        ) {
            queries.deleteByTarget(existing.targetType, existing.parentId, existing.targetId)
        }
    }

    private fun mutate(
        targetType: String,
        parentId: Long,
        targetId: Long,
        kind: SyncOperationKind,
        fields: Map<String, String>,
        mutation: () -> Unit,
    ) {
        val wireParentId = if (targetType == TargetType.RssSearchThread.name) {
            db.rssSyncReferenceId(parentId)
        } else {
            parentId
        }
        val recorder = mutationRecorder
        if (wireParentId == null || recorder == null) {
            mutation()
            return
        }
        val entityId = "$targetType|$wireParentId|$targetId"
        recorder.record(
            domain = DOMAIN,
            entityId = entityId,
            kind = kind,
            fields = fields + mapOf(
                "targetType" to targetType,
                "parentId" to wireParentId.toString(),
                "targetId" to targetId.toString(),
            ),
            entityGeneration = recorder.currentGeneration(DOMAIN, entityId, recreate = kind == SyncOperationKind.Put),
        ) { mutation() }
    }

    private fun fields(
        title: String,
        bookmarked: Boolean,
        read: Boolean,
        createdAt: Long,
        updatedAt: Long,
    ) = mapOf(
        "title" to title,
        "bookmarked" to bookmarked.toString(),
        "read" to read.toString(),
        "createdAt" to createdAt.toString(),
        "updatedAt" to updatedAt.toString(),
    )

    private fun LocalBookMark.toEntry(): Entry {
        return Entry(
            // Legacy "NovelPost" bookmarks also refer to a thread post.
            targetType = TargetType.entries.firstOrNull { it.name == targetType } ?: TargetType.ThreadPost,
            parentId = parentId,
            targetId = targetId,
            title = title,
            bookmarked = bookmarked != 0L,
            read = read != 0L,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private companion object {
        const val DOMAIN = "bookmark"
    }
}
