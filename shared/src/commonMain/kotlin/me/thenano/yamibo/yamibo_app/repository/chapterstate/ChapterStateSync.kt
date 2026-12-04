package me.thenano.yamibo.yamibo_app.repository.chapterstate

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.ChapterStateRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft

internal const val CHAPTER_SETTING_PREFIX = "appsync.chapter.v1."

internal data class ChapterSyncKey(val type: TargetType, val parent: String, val target: Long) {
    val value: String get() = "$CHAPTER_SETTING_PREFIX${type.name}.$parent.$target"

    fun parentId(db: Database): Long? = if (type == TargetType.RssSearchThread) {
        db.rssSearchSubscriptionQueries.getAll().executeAsList().firstOrNull {
            rssSearchSubscriptionSyncId(it.query, it.forumId) == parent
        }?.id
    } else {
        parent.toLongOrNull()
    }

    companion object {
        fun parse(value: String): ChapterSyncKey? {
            if (!value.startsWith(CHAPTER_SETTING_PREFIX)) return null
            val parts = value.removePrefix(CHAPTER_SETTING_PREFIX).split('.')
            if (parts.size != 3) return null
            val type = TargetType.entries.firstOrNull { it.name == parts[0] } ?: return null
            val parent = parts[1]
            if (type == TargetType.RssSearchThread) {
                if (!parent.matches(Regex("rss:[0-9a-f]{16}"))) return null
            } else if (parent.toLongOrNull()?.toString() != parent) return null
            val target = parts[2].toLongOrNull()?.takeIf { it.toString() == parts[2] } ?: return null
            return ChapterSyncKey(type, parent, target)
        }
    }
}

@Serializable
internal data class ChapterSyncValue(
    val title: String,
    val read: Boolean,
    val progressPercent: Long,
    val lastPageIndex: Long?,
    val totalPages: Long?,
    val updatedAt: Long,
) {
    companion object {
        fun decode(value: String?): ChapterSyncValue? = value?.let {
            runCatching { Json.decodeFromString<ChapterSyncValue>(it) }.getOrNull()
        }
    }
}

internal fun ChapterSyncValue?.encodeChapterSetting(): String =
    this?.let { Json.encodeToString(ChapterSyncValue.serializer(), it) } ?: "null"

// The existing settings wire contract keeps old clients able to replay these operations.
// One string register keeps the position, read flag and reset together during conflict resolution.
internal fun ChapterSyncKey.draft(state: ChapterSyncValue?) = LocalSyncOperationDraft(
    domainId = SyncDomainId("settings"),
    entityId = SyncEntityId(value),
    kind = SyncOperationKind.Put,
    fields = mapOf("type" to "string", "value" to state.encodeChapterSetting()),
)

internal fun projectChapterSetting(db: Database, key: ChapterSyncKey, parentId: Long, value: String?, updatedAt: Long) {
    val queries = db.localChapterStateQueries
    if (value == null || value == "null") {
        clearChapterProjection(db, key.type, parentId, key.target, updatedAt)
        return
    }
    val state = ChapterSyncValue.decode(value) ?: return
    if (state.progressPercent !in 0L..100L) return
    queries.upsert(key.type.name, parentId, key.target, state.title, if (state.read) 1L else 0L,
        state.progressPercent, state.lastPageIndex, state.totalPages, state.updatedAt)
}

internal fun projectRssChapterSettings(db: Database, subscriptionId: Long, syncId: String) {
    val prefix = "$CHAPTER_SETTING_PREFIX${TargetType.RssSearchThread.name}.$syncId."
    db.localChapterStateQueries.getRssChapterSettings("$prefix%").executeAsList().forEach { row ->
        val key = ChapterSyncKey.parse(row.settingKey) ?: return@forEach
        projectChapterSetting(db, key, subscriptionId, row.settingValue, row.updatedAtEpochMillis)
    }
}

// Negative read is a clear marker. UI queries hide it, while bootstrap and repair retain it.
internal fun clearChapterProjection(db: Database, type: TargetType, parentId: Long, targetId: Long, updatedAt: Long) {
    db.localChapterStateQueries.upsert(type.name, parentId, targetId, "", -1, 0, null, null, updatedAt)
}
