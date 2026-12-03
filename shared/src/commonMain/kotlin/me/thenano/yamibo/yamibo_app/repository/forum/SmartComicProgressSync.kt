package me.thenano.yamibo.yamibo_app.repository.forum

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.SmartComicProgress
import me.thenano.yamibo.yamibo_app.repository.appsync.domain.stableAppSyncFingerprint
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft

internal data class SmartComicSyncKey(val board: Long, val thread: Long) {
    fun encode() = "$PREFIX$board.$thread"

    companion object {
        private const val PREFIX = "smartcomic.progress."

        fun decode(key: String): SmartComicSyncKey? {
            if (!key.startsWith(PREFIX)) return null
            val parts = key.removePrefix(PREFIX).split('.')
            if (parts.size != 2) return null
            val board = parts[0].toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
            val thread = parts[1].toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
            return SmartComicSyncKey(board, thread).takeIf { it.encode() == key }
        }
    }
}

internal fun smartComicAccountBinding(owner: Long) =
    SyncAccountBinding(stableAppSyncFingerprint("yamibo-account:$owner"))

internal data class SmartComicSyncPosition(
    val owner: Long,
    val page: Long,
    val imageIndex: Long,
    val imageCount: Long,
    val finished: Boolean,
    val observedAt: Long,
) {
    fun encode() = "1,$owner,$page,$imageIndex,$imageCount,${if (finished) 1 else 0},$observedAt"

    fun draft(key: SmartComicSyncKey, generation: Long) = LocalSyncOperationDraft(
        domainId = SyncDomainId("settings"),
        entityId = SyncEntityId(key.encode()),
        entityGeneration = generation,
        kind = SyncOperationKind.Put,
        fields = mapOf("type" to "string", "value" to encode()),
    )

    companion object {
        fun decode(value: String?, account: SyncAccountBinding): SmartComicSyncPosition? {
            if (value == null || value.length > 100) return null
            val parts = value.split(',').map { it.toLongOrNull() ?: return null }
            if (parts.size != 7 || parts[0] != 1L) return null
            val (owner, page, index, count, finished) = parts.drop(1)
            val at = parts[6]
            if (owner !in 1..Int.MAX_VALUE || smartComicAccountBinding(owner) != account ||
                page !in 1..Int.MAX_VALUE || count !in 0..Int.MAX_VALUE || finished !in 0..1L || at < 0 ||
                (count == 0L && (page != 1L || index != 0L)) || (count > 0L && index !in 0 until count)
            ) return null
            return SmartComicSyncPosition(owner, page, index, count, finished == 1L, at)
        }
    }
}

private fun SmartComicProgress.syncPosition() = SmartComicSyncPosition(owner, page, imageIndex, imageCount, finished == 1L, observedAt)

internal fun smartComicProgressSyncSnapshot(db: Database, owner: Long): Map<String, String> =
    db.smartComicWorkQueries.progressForOwner(owner).executeAsList().mapNotNull { row ->
        val key = SmartComicSyncKey(row.fid, row.tid).encode()
        val value = row.syncPosition().encode()
        if (SmartComicSyncKey.decode(key) == null ||
            SmartComicSyncPosition.decode(value, smartComicAccountBinding(owner)) == null
        ) null else key to value
    }.toMap()

/** Project only the settings register winner. Local work membership supplies the optional resume pointer. */
internal fun projectSmartComicSyncPosition(
    db: Database,
    key: String,
    value: String?,
    binding: SyncAccountBinding,
) {
    val chapter = SmartComicSyncKey.decode(key) ?: return
    val position = SmartComicSyncPosition.decode(value, binding) ?: return
    db.saveSmartComicPosition(chapter, position)
}

internal fun Database.saveSmartComicPosition(chapter: SmartComicSyncKey, position: SmartComicSyncPosition) {
    val works = smartComicWorkQueries
    works.saveProgress(position.owner, chapter.board, chapter.thread, position.page, position.imageIndex,
        position.imageCount, if (position.finished) 1L else 0L, position.observedAt)
    refreshSmartComicWorkVisit(chapter, position.owner, updateLatest = position.imageCount > 0)
}

/** Force push can publish a settings tombstone. Scope the deletion to the operation's forum account. */
internal fun deleteSmartComicSyncPosition(db: Database, key: String, binding: SyncAccountBinding) {
    val chapter = SmartComicSyncKey.decode(key) ?: return
    val works = db.smartComicWorkQueries
    val owner = works.progressOwnersForChapter(chapter.board, chapter.thread).executeAsList()
        .firstOrNull { smartComicAccountBinding(it) == binding } ?: return
    works.deleteProgress(owner, chapter.board, chapter.thread)
    db.refreshSmartComicWorkVisit(chapter, owner, updateLatest = false)
}

internal fun clearSmartComicSyncPositions(db: Database, owner: Long) {
    val works = db.smartComicWorkQueries
    val chapters = works.progressForOwner(owner).executeAsList()
    works.deleteProgressForOwner(owner)
    chapters.forEach { db.refreshSmartComicWorkVisit(SmartComicSyncKey(it.fid, it.tid), owner, updateLatest = false) }
}

private fun Database.refreshSmartComicWorkVisit(chapter: SmartComicSyncKey, owner: Long, updateLatest: Boolean) {
    val works = smartComicWorkQueries
    val id = works.memberWork(owner, chapter.board, chapter.thread).executeAsOneOrNull() ?: return
    // Recompute a touched current pointer even if the winning register contains an earlier timestamp.
    val latest = works.latestVisitedMember(id).executeAsOneOrNull()
    if (updateLatest && latest != null) works.visit(latest.tid, latest.observedAt, id, owner)
    works.replaceCurrentVisit(latest?.tid, latest?.observedAt, owner, chapter.board, chapter.thread, id)
}
