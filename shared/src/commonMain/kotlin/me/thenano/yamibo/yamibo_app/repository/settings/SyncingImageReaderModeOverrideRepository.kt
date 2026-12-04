package me.thenano.yamibo.yamibo_app.repository.settings

import app.cash.sqldelight.coroutines.asFlow
import io.github.littlesurvival.dto.value.TagId
import io.github.littlesurvival.dto.value.ThreadId
import io.github.littlesurvival.dto.value.UserId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncScalarSettingsProjection
import me.thenano.yamibo.yamibo_app.repository.appsync.PENDING_SETTINGS_MIGRATION_WINNER
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore

internal object ImageReaderModeSyncKeys {
    const val LEGACY = "imagereadermodeoverrides.v1"
    const val MIGRATED = "imagereadermodeoverrides.split_migrated"

    fun tag(tagId: Long) = "imagereadermodeoverride.tag.$tagId"
    fun thread(threadId: Long, authorId: Long?) = "imagereadermodeoverride.thread.$threadId.${authorId ?: "all"}"
    fun rss(subscriptionSyncId: String) = "imagereadermodeoverride.rss.$subscriptionSyncId"
}

internal fun legacyImageReaderModeSyncValues(
    raw: String,
    rssSyncId: (Long) -> String?,
): Map<String, String> {
    val legacy = decodeStoredImageReaderModes(raw)
    return buildMap {
        legacy.longStripTagKeys.forEach { key ->
            key.toLongOrNull()?.let { put(ImageReaderModeSyncKeys.tag(it), "true") }
        }
        legacy.longStripRssKeys.forEach { key ->
            key.toLongOrNull()?.let(rssSyncId)?.let { put(ImageReaderModeSyncKeys.rss(it), "true") }
        }
        legacy.threadModes.forEach { (key, mode) ->
            val parts = key.split(':', limit = 2)
            val threadId = parts[0].toLongOrNull() ?: return@forEach
            val author = parts.getOrNull(1) ?: return@forEach
            val authorId = if (author == "all") null else author.toLongOrNull() ?: return@forEach
            if (mode.toImageReadingModeOrNull() != null) {
                put(ImageReaderModeSyncKeys.thread(threadId, authorId), mode)
            }
        }
    }
}

internal fun pendingLegacyImageReaderModeValues(
    legacy: Map<String, String>,
    knownKeys: Set<String>,
): Map<String, String> = legacy.filterKeys { it !in knownKeys }

/** Resolve old RSS row IDs before AppSync can replace the local subscription projection. */
internal fun migrateLegacyImageReaderModeSettings(db: Database, store: SettingsStore) {
    if (store.getBoolean(ImageReaderModeSyncKeys.MIGRATED, false)) return
    val queries = db.appSyncOperationQueries
    db.transaction {
        val legacy = legacyImageReaderModeSyncValues(
            store.getString(ImageReaderModeSyncKeys.LEGACY, ""),
            db::imageReaderRssSyncId,
        )
        val known = queries.getImageReaderModeSettings().executeAsList().mapTo(hashSetOf()) { it.settingKey }
        pendingLegacyImageReaderModeValues(legacy, known).forEach { (key, mode) ->
            queries.upsertSyncSettingValue(key, "string", mode, PENDING_SETTINGS_MIGRATION_WINNER, 0)
            queries.recordKnownSyncSettingKey(key)
        }
    }
    store.putBoolean(ImageReaderModeSyncKeys.MIGRATED, true)
}

internal fun imageReaderModeSyncSnapshot(db: Database): Map<String, String> =
    db.appSyncOperationQueries.getImageReaderModeSettings().executeAsList()
        .mapNotNull { row -> row.settingValue?.let { row.settingKey to it } }.toMap()

internal class SyncingImageReaderModeOverrideRepository(
    private val db: Database,
    private val store: SettingsStore,
) : ImageReaderModeOverrideRepository {
    private val queries = db.appSyncOperationQueries

    override fun observeTagLongStrip(tagId: TagId): Flow<Boolean> =
        observe(ImageReaderModeSyncKeys.tag(tagId.value.toLong())).map { it == "true" }

    override fun isTagLongStripEnabled(tagId: TagId): Boolean =
        get(ImageReaderModeSyncKeys.tag(tagId.value.toLong())) == "true"

    override fun setTagLongStrip(tagId: TagId, enabled: Boolean) =
        set(ImageReaderModeSyncKeys.tag(tagId.value.toLong()), "true".takeIf { enabled })

    override fun observeRssLongStrip(subscriptionId: Long): Flow<Boolean> =
        db.rssSearchSubscriptionQueries.getById(subscriptionId).let { subscription ->
            combine(
                subscription.asFlow(),
                queries.getImageReaderModeSettings().asFlow(),
                AppSyncScalarSettingsProjection.revisions,
            ) { _, _, _ -> isRssLongStripEnabled(subscriptionId) }.distinctUntilChanged()
        }

    override fun isRssLongStripEnabled(subscriptionId: Long): Boolean =
        rssKey(subscriptionId)?.let { get(it) } == "true"

    override fun setRssLongStrip(subscriptionId: Long, enabled: Boolean) {
        val key = rssKey(subscriptionId) ?: return
        set(key, "true".takeIf { enabled })
    }

    override fun observeThreadMode(tid: ThreadId, authorId: UserId?): Flow<ReadingMode?> =
        observe(ImageReaderModeSyncKeys.thread(tid.value.toLong(), authorId?.value?.toLong()))
            .map { it?.toImageReadingModeOrNull() }

    override fun getThreadMode(tid: ThreadId, authorId: UserId?): ReadingMode? =
        get(ImageReaderModeSyncKeys.thread(tid.value.toLong(), authorId?.value?.toLong()))
            ?.toImageReadingModeOrNull()

    override fun setThreadMode(tid: ThreadId, authorId: UserId?, mode: ReadingMode?) =
        set(ImageReaderModeSyncKeys.thread(tid.value.toLong(), authorId?.value?.toLong()), mode?.name)

    private fun rssKey(subscriptionId: Long): String? =
        db.imageReaderRssSyncId(subscriptionId)?.let(ImageReaderModeSyncKeys::rss)

    private fun observe(key: String): Flow<String?> =
        combine(queries.getKnownSyncSettingValue(key).asFlow(), AppSyncScalarSettingsProjection.revisions) { _, _ ->
            get(key)
        }.distinctUntilChanged()

    private fun get(key: String): String? =
        queries.getKnownSyncSettingValue(key).executeAsOneOrNull()?.settingValue

    private fun set(key: String, value: String?) {
        if (get(key) == value) return
        if (value == null) store.remove(key) else store.putString(key, value)
    }
}

internal fun String.toImageReadingModeOrNull(): ReadingMode? =
    ReadingMode.entries.firstOrNull { it.name == this }

private fun Database.imageReaderRssSyncId(subscriptionId: Long): String? =
    rssSearchSubscriptionQueries.getById(subscriptionId).executeAsOneOrNull()?.let {
        rssSearchSubscriptionSyncId(it.query, it.forumId)
    }
