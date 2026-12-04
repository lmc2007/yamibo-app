package me.thenano.yamibo.yamibo_app.repository.contentcover

import app.cash.sqldelight.coroutines.asFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.Cover
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.Key
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.ReadHistoryRepository
import me.thenano.yamibo.yamibo_app.repository.download.MissingThreadImage
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStoreChangeSource
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis

class ContentCoverRepositoryImpl(
    private val db: Database,
    private val settingsStore: SettingsStore,
) : ContentCoverRepository {
    private val queries = db.contentCoverQueries
    private val localWrites = MutableStateFlow(0L)

    override fun observeCover(key: Key): Flow<Cover?> {
        val revisions = (settingsStore as? SettingsStoreChangeSource)
            ?.settingRevisions(CONTENT_COVER_PREFERENCE_PREFIX) ?: flowOf(0L)
        val rssChanges = if (key.targetType == TargetType.RssSearch) {
            db.rssSearchSubscriptionQueries.getById(key.targetId).asFlow()
        } else {
            flowOf(Unit)
        }
        return combine(query(key).asFlow(), rssChanges, revisions, localWrites) { _, _, _, _ -> readCover(key) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }

    override suspend fun getCover(key: Key): Cover? = readCover(key)

    override suspend fun setAutomaticCover(key: Key, url: String): Boolean {
        val normalized = normalizeCoverUrl(url) ?: return false
        db.transaction {
            val existing = query(key).executeAsOneOrNull()
            if (existing?.automaticCoverUrl != normalized) {
                writeRow(key, normalized, existing?.manualCoverUrl, existing?.dynamicEnabled != 0L)
            }
        }
        return true
    }

    override suspend fun setManualCover(key: Key, url: String): Boolean {
        val normalized = normalizeCoverUrl(url) ?: return false
        db.transaction {
            val existing = query(key).executeAsOneOrNull()
            val settingKey = preferenceKey(key)
            val portable = portableManualCoverUrl(normalized)
            if (settingKey != null && portable != null) {
                writePreference(settingKey, ContentCoverPreference(dynamicEnabled = false, portable))
                // An explicit replacement on this device supersedes its previous manual cover.
                if (existing?.manualCoverUrl != null) {
                    writeRow(key, existing.automaticCoverUrl, null, existing.dynamicEnabled != 0L)
                }
            } else {
                // Keep a local image in the existing row. If a shared preference is already
                // present, preserve its remote reference and select static mode for this choice.
                if (settingKey != null) {
                    readPreference(settingKey)?.let { writePreference(settingKey, it.copy(dynamicEnabled = false)) }
                }
                writeRow(key, existing?.automaticCoverUrl, normalized, dynamicEnabled = false)
            }
        }
        notifyLocalWrite()
        return true
    }

    override suspend fun setDynamicEnabled(key: Key, enabled: Boolean) {
        db.transaction {
            val settingKey = preferenceKey(key)
            val existing = query(key).executeAsOneOrNull()
            if (settingKey == null) {
                writeRow(key, existing?.automaticCoverUrl, existing?.manualCoverUrl, enabled)
            } else {
                val preference = readPreference(settingKey)
                val manual = if (preference == null) portableManualCoverUrl(existing?.manualCoverUrl) else preference.manualUrl
                writePreference(settingKey, ContentCoverPreference(enabled, manual))
            }
        }
        notifyLocalWrite()
    }

    /** Clear the shared manual reference and restore dynamic mode for this cover. */
    suspend fun resetCoverPreference(key: Key) {
        db.transaction {
            val settingKey = preferenceKey(key)
            if (settingKey != null) {
                writePreference(settingKey, ContentCoverPreference(dynamicEnabled = true))
            } else {
                query(key).executeAsOneOrNull()?.let { existing ->
                    val localManual = existing.manualCoverUrl?.takeIf { portableManualCoverUrl(it) == null }
                    writeRow(key, existing.automaticCoverUrl, localManual, dynamicEnabled = true)
                }
            }
        }
        notifyLocalWrite()
    }

    private fun query(key: Key) = queries.getByTarget(key.targetType.name, key.targetId)

    private fun preferenceKey(key: Key): String? {
        val rss = if (key.targetType == TargetType.RssSearch) {
            db.rssSearchSubscriptionQueries.getById(key.targetId).executeAsOneOrNull()
        } else null
        return contentCoverPreferenceKey(key, rss?.query, rss?.forumId)
    }

    private fun readPreference(settingKey: String): ContentCoverPreference? {
        val projection = db.appSyncOperationQueries.getKnownSyncSettingValue(settingKey).executeAsOneOrNull()
        val encoded = if (projection == null) settingsStore.getString(settingKey, "") else projection.settingValue
        return projectedContentCoverPreference(encoded, known = projection != null)
    }

    private fun writePreference(settingKey: String, preference: ContentCoverPreference) {
        if (readPreference(settingKey) != preference) {
            settingsStore.putString(settingKey, encodeContentCoverPreference(preference))
        }
    }

    private fun readCover(key: Key): Cover? {
        val row = query(key).executeAsOneOrNull()
        val preference = preferenceKey(key)?.let(::readPreference)
        if (row == null && preference == null) return null
        return buildContentCover(
            key, row?.automaticCoverUrl, row?.manualCoverUrl, row?.dynamicEnabled != 0L,
            row?.updatedAt ?: 0L, preference,
        )
    }

    private fun writeRow(key: Key, automaticUrl: String?, manualUrl: String?, dynamicEnabled: Boolean) {
        queries.upsert(
            targetType = key.targetType.name,
            targetId = key.targetId,
            automaticCoverUrl = automaticUrl,
            manualCoverUrl = manualUrl,
            dynamicEnabled = if (dynamicEnabled) 1L else 0L,
            updatedAt = currentTimeMillis(),
        )
    }

    private fun notifyLocalWrite() = localWrites.update { it + 1 }
}

internal fun normalizeCoverUrl(rawUrl: String): String? {
    val url = repairDomainPrefixedLocalCoverUri(rawUrl.trim())
    if (url.isEmpty() || MissingThreadImage.isReaderUri(url)) return null
    val lower = url.lowercase()
    if (lower.startsWith("data:") || lower.startsWith("blob:")) return null
    if (lower.contains("none.gif") || lower.contains("static/image/") ||
        lower.contains("/smiley/") || lower.contains("/face/")) return null
    return when {
        lower.startsWith("https://") || lower.startsWith("http://") -> url
        lower.contains("://") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "https://bbs.yamibo.com$url"
        else -> "https://bbs.yamibo.com/$url"
    }
}

private fun repairDomainPrefixedLocalCoverUri(url: String): String =
    when {
        url.startsWith("https://bbs.yamibo.com/yamibo-image://") -> url.removePrefix("https://bbs.yamibo.com/")
        url.startsWith("https://bbs.yamibo.com/content://") -> url.removePrefix("https://bbs.yamibo.com/")
        url.startsWith("https://bbs.yamibo.com/file://") -> url.removePrefix("https://bbs.yamibo.com/")
        else -> url
    }

fun ReadHistoryRepository.ThreadEntryType.toCoverTargetType(): ContentCoverRepository.TargetType =
    when (this) {
        ReadHistoryRepository.ThreadEntryType.Normal -> ContentCoverRepository.TargetType.ThreadNormal
        ReadHistoryRepository.ThreadEntryType.Novel -> ContentCoverRepository.TargetType.ThreadNovel
    }
