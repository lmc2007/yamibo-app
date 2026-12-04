package me.thenano.yamibo.yamibo_app.repository.detailnote

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.DetailNoteRepository
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncMutationRecorder
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.rss.rssSyncReferenceId
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis

class DetailNoteRepositoryImpl internal constructor(
    private val db: Database,
    private val mutationRecorder: AppSyncMutationRecorder? = null,
) : DetailNoteRepository {
    private val queries = db.detailNoteQueries

    override suspend fun getNote(
        targetType: DetailNoteRepository.TargetType,
        targetId: Long,
        authorId: Long,
    ): DetailNoteRepository.DetailNote? {
        return queries.getByTarget(targetType.name, targetId, authorId)
            .executeAsOneOrNull()
            ?.let {
                DetailNoteRepository.DetailNote(
                    targetType = DetailNoteRepository.TargetType.valueOf(it.targetType),
                    targetId = it.targetId,
                    authorId = it.authorId,
                    content = it.content,
                    createdAt = it.createdAt,
                    updatedAt = it.updatedAt,
                )
            }
    }

    override suspend fun saveNote(
        targetType: DetailNoteRepository.TargetType,
        targetId: Long,
        authorId: Long,
        content: String,
    ) {
        val normalizedContent = content.trim()
        if (normalizedContent.isBlank()) {
            deleteNote(targetType, targetId, authorId)
            return
        }
        val now = currentTimeMillis()
        val existing = getNote(targetType, targetId, authorId)
        val createdAt = existing?.createdAt ?: now
        mutate(
            targetType = targetType,
            targetId = targetId,
            authorId = authorId,
            kind = if (existing == null) SyncOperationKind.Put else SyncOperationKind.Patch,
            content = normalizedContent,
            createdAt = createdAt,
            updatedAt = now,
        ) {
            queries.upsert(
                targetType = targetType.name,
                targetId = targetId,
                authorId = authorId,
                content = normalizedContent,
                createdAt = createdAt,
                updatedAt = now,
            )
        }
    }

    override suspend fun deleteNote(
        targetType: DetailNoteRepository.TargetType,
        targetId: Long,
        authorId: Long,
    ) {
        val existing = getNote(targetType, targetId, authorId) ?: return
        mutate(
            targetType = targetType,
            targetId = targetId,
            authorId = authorId,
            kind = SyncOperationKind.Delete,
            content = existing.content,
            createdAt = existing.createdAt,
            updatedAt = currentTimeMillis(),
        ) {
            queries.deleteByTarget(targetType.name, targetId, authorId)
        }
    }

    private fun mutate(
        targetType: DetailNoteRepository.TargetType,
        targetId: Long,
        authorId: Long,
        kind: SyncOperationKind,
        content: String,
        createdAt: Long,
        updatedAt: Long,
        mutation: () -> Unit,
    ) {
        val wireTargetId = if (targetType == DetailNoteRepository.TargetType.RssSearch) {
            db.rssSyncReferenceId(targetId)
        } else {
            targetId
        }
        val recorder = mutationRecorder
        if (wireTargetId == null || recorder == null) {
            mutation()
            return
        }
        val entityId = "${targetType.name}|$wireTargetId|$authorId"
        recorder.record(
            domain = DOMAIN,
            entityId = entityId,
            kind = kind,
            fields = mapOf(
                "targetType" to targetType.name,
                "targetId" to wireTargetId.toString(),
                "authorId" to authorId.toString(),
                "content" to content,
                "createdAt" to createdAt.toString(),
                "updatedAt" to updatedAt.toString(),
            ),
            entityGeneration = recorder.currentGeneration(DOMAIN, entityId, recreate = kind == SyncOperationKind.Put),
        ) { mutation() }
    }

    private companion object {
        const val DOMAIN = "detail-note"
    }
}
