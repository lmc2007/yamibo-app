package me.thenano.yamibo.yamibo_app.repository.contentcover

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.PENDING_SETTINGS_MIGRATION_WINNER
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.Cover
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.Key
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.TargetType
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore

internal const val CONTENT_COVER_PREFERENCE_PREFIX = "contentcover.preference."

internal data class ContentCoverPreference(val dynamicEnabled: Boolean, val manualUrl: String? = null)

internal fun contentCoverPreferenceKey(key: Key, rssQuery: String? = null, rssForumId: Long? = null): String? {
    val identity = if (key.targetType == TargetType.RssSearch) {
        rssSearchSubscriptionSyncId(rssQuery ?: return null, rssForumId)
    } else {
        key.targetId.takeIf { it > 0 }?.toString() ?: return null
    }
    return "$CONTENT_COVER_PREFERENCE_PREFIX${key.targetType.name.lowercase()}.$identity"
}

internal fun portableManualCoverUrl(raw: String?): String? {
    val url = raw?.trim()?.let(::normalizeCoverUrl) ?: return null
    if (url.encodeToByteArray().size > 8 * 1024 || url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
        return null
    }
    if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) return null
    val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
    return url.takeIf { authority.isNotEmpty() && '@' !in authority }
}

internal fun encodeContentCoverPreference(preference: ContentCoverPreference): String = buildString {
    append(if (preference.dynamicEnabled) "dynamic" else "static")
    preference.manualUrl?.let { append('\n').append(it) }
}

internal fun decodeContentCoverPreference(encoded: String): ContentCoverPreference? {
    val dynamic = when (encoded.substringBefore('\n')) {
        "dynamic" -> true
        "static" -> false
        else -> return null
    }
    if ('\n' !in encoded) return ContentCoverPreference(dynamic)
    val url = encoded.substringAfter('\n')
    // Incoming values must already be absolute and portable.
    if (portableManualCoverUrl(url) != url) return null
    return ContentCoverPreference(dynamic, url)
}

internal fun projectedContentCoverPreference(encoded: String?, known: Boolean): ContentCoverPreference? =
    encoded?.let(::decodeContentCoverPreference) ?: if (known) ContentCoverPreference(dynamicEnabled = true) else null

internal fun legacyCoverPreference(manualUrl: String?, dynamicEnabled: Boolean): ContentCoverPreference? {
    val portable = portableManualCoverUrl(manualUrl)
    // Selecting a local manual cover also wrote dynamic=false in old versions.
    if (manualUrl != null && portable == null) return null
    if (portable == null && dynamicEnabled) return null
    return ContentCoverPreference(dynamicEnabled, portable)
}

internal fun buildContentCover(
    key: Key,
    automaticUrl: String?,
    manualUrl: String?,
    dynamicEnabled: Boolean,
    updatedAt: Long,
    preference: ContentCoverPreference?,
): Cover {
    val normalizedManual = manualUrl?.let(::normalizeCoverUrl)
    // A locally selected device URI wins the manual slot even if a remote preference arrives.
    val localManual = normalizedManual?.takeUnless { portableManualCoverUrl(it) != null }
    val effectiveManual = if (preference == null) normalizedManual else localManual ?: preference.manualUrl
    return Cover(
        key, automaticUrl?.let(::normalizeCoverUrl), effectiveManual,
        preference?.dynamicEnabled ?: dynamicEnabled, updatedAt,
    )
}

private val stableCoverKey = Regex(
    """contentcover\.preference\.(?:(?:threadnormal|threadnovel|tagmanga)\.[1-9][0-9]*|rsssearch\.rss:[0-9a-f]{16})""",
)

/** AppSync bootstrap settings, including explicit choices from before the settings projection existed. */
internal fun contentCoverPreferenceSyncSnapshot(db: Database, settingsStore: SettingsStore): Map<String, String> {
    val subscriptions = db.rssSearchSubscriptionQueries.getAll().executeAsList().associateBy { it.id }
    val projected = db.contentCoverQueries.getCoverPreferenceSettings().executeAsList().associateBy { it.settingKey }
    return buildMap {
        // If two old local RSS rows share a fingerprint, prefer the latest explicit legacy choice.
        db.contentCoverQueries.getExplicitLegacyCoverPreferences().executeAsList().forEach { row ->
            val type = TargetType.entries.firstOrNull { it.name == row.targetType } ?: return@forEach
            val rss = subscriptions[row.targetId].takeIf { type == TargetType.RssSearch }
            val key = contentCoverPreferenceKey(Key(type, row.targetId), rss?.query, rss?.forumId) ?: return@forEach
            val preference = legacyCoverPreference(row.manualCoverUrl, row.dynamicEnabled != 0L) ?: return@forEach
            put(key, encodeContentCoverPreference(preference))
        }
        (settingsStore.keysWithPrefix(CONTENT_COVER_PREFERENCE_PREFIX) + projected.keys).forEach { key ->
            if (!stableCoverKey.matches(key)) return@forEach
            val projection = projected[key]
            val encoded = if (projection == null) settingsStore.getString(key, "") else projection.settingValue
            if (encoded != null && decodeContentCoverPreference(encoded) != null) {
                put(key, encoded)
            } else if (projection != null) {
                remove(key)
            }
        }
    }
}

/** Capture older choices before an authoritative pull can clear the settings projection. */
internal fun migrateLegacyContentCoverSettings(db: Database, settingsStore: SettingsStore) {
    db.transaction {
        val settings = db.appSyncOperationQueries
        contentCoverPreferenceSyncSnapshot(db, settingsStore).forEach { (key, value) ->
            if (settings.getKnownSyncSettingValue(key).executeAsOneOrNull() == null) {
                settings.upsertSyncSettingValue(key, "string", value, PENDING_SETTINGS_MIGRATION_WINNER, 0)
                settings.recordKnownSyncSettingKey(key)
            }
        }
    }
}
