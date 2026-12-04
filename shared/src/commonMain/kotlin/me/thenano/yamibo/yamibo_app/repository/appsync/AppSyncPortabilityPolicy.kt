package me.thenano.yamibo.yamibo_app.repository.appsync

/** Whether a value may leave the installation that produced it. */
internal enum class AppSyncPortability {
    Portable,
    DeviceLocal,
    Cache,
}

internal data class AppSyncSettingPortability(
    val canonicalSuffix: String,
    val portability: AppSyncPortability,
    val includeInLocalBackup: Boolean,
    val semanticLimitBytes: Int? = null,
)

internal data class AppSyncFieldPortability(
    val domain: String,
    val field: String,
    val portability: AppSyncPortability,
    val semanticLimitBytes: Int? = null,
    val sanitizer: (String?) -> String? = { it },
)

internal sealed interface AppSyncPortableEntityResult {
    data class Portable(val fields: Map<String, String?>) : AppSyncPortableEntityResult

    /** Identifiers are deliberately redacted; field values must never be copied here. */
    data class NeedsAttention(
        val domain: String,
        val redactedEntityId: String,
        val encodedBytes: Int,
        val limitBytes: Int,
    ) : AppSyncPortableEntityResult
}

/**
 * The single source of truth for AppSync and backup portability decisions.
 *
 * Historical exclusions recognize normalized suffixes. New exclusions identify the actual storage
 * keys or a specific key family. Unknown settings remain portable so adding a normal preference
 * does not require a release-time allow-list update.
 */
internal object AppSyncPortabilityPolicy {
    const val MAX_SANITIZED_ENTITY_BYTES: Int = 256 * 1024

    val settingDeclarations: List<AppSyncSettingPortability> = listOf(
        local("favoritelastcategoryid"),
        cache("signpagehtmlcache"),
        cache("signpagehtmlcacheupdatedat"),
        local("favoriteupdatehiddenrunid"),
        local("appupdatelastcheckat"),
        local("appupdateignoredversioncode"),
        local("backupfolderuri"),
        local("backuplastautobackupat"),
        local("appsynccapacityv2readsenabled"),
        local("appsynccapacityv2writesenabled"),
        local("appsynccapacityautomaticlegacyrecoveryenabled"),
        local("appsynccapacitycleanupdryrun"),
        local("appsynccapacitycleanupdeletionenabled"),
        // Cloud-drive credentials are device-local secrets; they must never leave the device,
        // neither through AppSync nor through a local backup file.
        local("pancloudrefreshtoken"),
        local("pancloudpassword"),
    )

    private val exactSettingDeclarations = listOf(
        // Changing the backend requires resetting the installation through AppSyncService.
        local("appsettings.appsyncbackend"),
        local("appsync.backend"),
        // These settings retain their existing backup eligibility.
        local("appsettings.pancloudfolderid", includeInLocalBackup = true),
        local("appsettings.pancloudusername", includeInLocalBackup = true),
        local("appsettings.backuptocloudenabled", includeInLocalBackup = true),
        local("appsettings.appupdatepreferredsourceindex", includeInLocalBackup = true),
        local("appsettings.signinlaunchreminderdismisseddate", includeInLocalBackup = true),
        local("appsettings.appfontid", includeInLocalBackup = true),
        local("novelreadersettings.readerfontid", includeInLocalBackup = true),
        local("novelreadersettings.forumreadingmode", includeInLocalBackup = true),
        local("appsync.cloudblog.name", includeInLocalBackup = true),
        local("appsync.cloudblog.id", includeInLocalBackup = true),
        local("appsync.cloudblog.classid", includeInLocalBackup = true),
        local("appsync.cloudblog.cloudupdatedat", includeInLocalBackup = true),
        local("appsync.cloudblog.validatedat", includeInLocalBackup = true),
        local("appsync.cloudblog.schemaversion", includeInLocalBackup = true),
        local("appsync.cloudblog.fingerprint", includeInLocalBackup = true),
        cache("server_notice.latest_524.v1", includeInLocalBackup = true),
        // Direct keys are not exported by the backup registries. Reject explicit imports of
        // the database identity, deletion switch, local font paths, and migration-only blob.
        local("appsync.database_generation"),
        local("appsync.journal_retirement_delete_enabled"),
        local("font_repository.loaded_fonts"),
        local("imagereadermodeoverrides.v1"),
        local("imagereadermodeoverrides.split_migrated"),
    ).associateBy { it.canonicalSuffix }

    private val notificationRuntimeKey =
        Regex("""message_notifications\.runtime\.-?[0-9]+\.(delivery_date|delivery_count|muted_date)""")

    val fieldDeclarations: List<AppSyncFieldPortability> = listOf(
        AppSyncFieldPortability(
            domain = "reading.thread",
            field = "threadCover",
            portability = AppSyncPortability.Portable,
            semanticLimitBytes = 8 * 1024,
            sanitizer = ::portableRemoteUrlOrNull,
        ),
    )

    fun setting(key: String): AppSyncSettingPortability? {
        val lowerKey = key.lowercase()
        exactSettingDeclarations[lowerKey]?.let { return it }
        if (notificationRuntimeKey.matches(lowerKey)) {
            return local(lowerKey, includeInLocalBackup = true)
        }
        val normalized = normalizeSettingKey(key)
        return settingDeclarations.firstOrNull { normalized.endsWith(it.canonicalSuffix) }
    }

    fun settingPortability(key: String): AppSyncPortability =
        setting(key)?.portability ?: AppSyncPortability.Portable

    fun field(domain: String, field: String): AppSyncFieldPortability =
        fieldDeclarations.firstOrNull { it.domain == domain && it.field == field }
            ?: AppSyncFieldPortability(
                domain = domain,
                field = field,
                portability = AppSyncPortability.Portable,
                semanticLimitBytes = semanticLimitForDomain(domain),
            )

    fun isSettingPortable(key: String): Boolean =
        settingPortability(key) == AppSyncPortability.Portable

    fun includeSettingInLocalBackup(key: String): Boolean =
        setting(key)?.includeInLocalBackup ?: true

    fun sanitizeFields(
        domain: String,
        entityId: String,
        fields: Map<String, String?>,
    ): AppSyncPortableEntityResult {
        if (domain == "settings" && !isSettingPortable(entityId)) {
            return AppSyncPortableEntityResult.Portable(emptyMap())
        }
        val sanitized = fields.mapValues { (field, value) ->
            val declaration = field(domain, field)
            when (declaration.portability) {
                AppSyncPortability.DeviceLocal, AppSyncPortability.Cache -> null
                AppSyncPortability.Portable -> declaration.sanitizer(value)
            }
        }
        val fieldViolation = sanitized.entries.firstNotNullOfOrNull { (field, value) ->
            val limit = field(domain, field).semanticLimitBytes ?: return@firstNotNullOfOrNull null
            value?.encodeToByteArray()?.size?.takeIf { it > limit }?.let { it to limit }
        }
        val encodedBytes = encodedFieldBytes(sanitized)
        val violation = fieldViolation ?: encodedBytes.takeIf { it > MAX_SANITIZED_ENTITY_BYTES }
            ?.let { it to MAX_SANITIZED_ENTITY_BYTES }
        return if (violation == null) {
            AppSyncPortableEntityResult.Portable(sanitized)
        } else {
            AppSyncPortableEntityResult.NeedsAttention(
                domain = domain,
                redactedEntityId = redactEntityId(entityId),
                encodedBytes = violation.first,
                limitBytes = violation.second,
            )
        }
    }

    private fun encodedFieldBytes(fields: Map<String, String?>): Int = fields.entries.sumOf { (key, value) ->
        key.encodeToByteArray().size + (value?.encodeToByteArray()?.size ?: 0) + 2
    }

    private fun redactEntityId(entityId: String): String =
        "id(len=${entityId.length},hash=${entityId.hashCode().toUInt().toString(16)})"

    private fun normalizeSettingKey(key: String): String =
        key.filter(Char::isLetterOrDigit).lowercase()

    private fun semanticLimitForDomain(domain: String): Int = when {
        domain == "detail-note" -> 128 * 1024
        domain == "settings" -> 64 * 1024
        domain == "favorite.update-event" -> 64 * 1024
        domain.startsWith("reading.") -> 32 * 1024
        domain.startsWith("favorite.") -> 32 * 1024
        domain == "bookmark" -> 32 * 1024
        domain.startsWith("rss.") -> 32 * 1024
        else -> 64 * 1024
    }

    private fun local(suffix: String, includeInLocalBackup: Boolean = false) = AppSyncSettingPortability(
        canonicalSuffix = suffix,
        portability = AppSyncPortability.DeviceLocal,
        includeInLocalBackup = includeInLocalBackup,
    )

    private fun cache(suffix: String, includeInLocalBackup: Boolean = false) = AppSyncSettingPortability(
        canonicalSuffix = suffix,
        portability = AppSyncPortability.Cache,
        includeInLocalBackup = includeInLocalBackup,
    )
}

internal fun portableRemoteUrlOrNull(value: String?): String? {
    val candidate = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val schemeLength = when {
        candidate.startsWith("https://", ignoreCase = true) -> "https://".length
        candidate.startsWith("http://", ignoreCase = true) -> "http://".length
        else -> return null
    }
    val address = candidate.substring(schemeLength)
    if (address.isBlank() || address.startsWith("data:", ignoreCase = true)) return null
    if (candidate.any(Char::isWhitespace)) return null
    return candidate
}
