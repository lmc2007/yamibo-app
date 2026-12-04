package me.thenano.yamibo.yamibo_app.repository.appsync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStoreChangeSource

internal class OperationRecordingSettingsStore(
    private val db: Database,
    private val delegate: SettingsStore,
    internal val recorder: AppSyncMutationRecorder,
) : SettingsStore, SettingsStoreChangeSource {
    override fun settingRevisions(key: String): StateFlow<Long>? =
        if (isAppSyncLocalOnlySetting(key) && key != "appsettings.appsyncbackend") null
        else AppSyncScalarSettingsProjection.revisions

    override fun getInt(key: String, defaultValue: Int): Int =
        readSetting(key, { delegate.getInt(key, defaultValue) }) { it?.toIntOrNull() ?: defaultValue }

    override fun putInt(key: String, value: Int) = put(key, "int", value.toString()) {
        delegate.putInt(key, value)
    }

    override fun getFloat(key: String, defaultValue: Float): Float =
        readSetting(key, { delegate.getFloat(key, defaultValue) }) { it?.toFloatOrNull() ?: defaultValue }

    override fun putFloat(key: String, value: Float) = put(key, "float", value.toString()) {
        delegate.putFloat(key, value)
    }

    override fun getString(key: String, defaultValue: String): String =
        readSetting(key, { delegate.getString(key, defaultValue) }) { it ?: defaultValue }

    override fun putString(key: String, value: String) = put(key, "string", value) {
        delegate.putString(key, value)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        readSetting(key, { delegate.getBoolean(key, defaultValue) }) { it?.toBooleanStrictOrNull() ?: defaultValue }

    override fun putBoolean(key: String, value: Boolean) = put(key, "bool", value.toString()) {
        delegate.putBoolean(key, value)
    }

    override fun remove(key: String) = removeSettings(listOf(key), confirmedScope = null)

    internal fun removeSettings(keys: List<String>, confirmedScope: String?) {
        val (localKeys, syncKeys) = keys.distinct().partition(::isAppSyncLocalOnlySetting)
        localKeys.forEach(delegate::remove)
        if (syncKeys.isEmpty()) return
        db.transaction {
            val queries = db.appSyncOperationQueries
            val drafts = syncKeys.mapNotNull { key ->
                val existing = queries.getSyncSettingValue(key).executeAsOneOrNull()
                if (existing == null && !hasKey(key)) return@mapNotNull null
                LocalSyncOperationDraft(
                    domainId = SyncDomainId("settings"),
                    entityId = SyncEntityId(key),
                    entityGeneration = recorder.currentGeneration("settings", key),
                    kind = SyncOperationKind.Delete,
                    fields = mapOf("type" to (existing?.type ?: "string"), "value" to null),
                )
            }
            if (drafts.isEmpty()) return@transaction
            val clearProjection = {
                drafts.forEach { draft ->
                    queries.recordKnownSyncSettingKey(draft.entityId.value)
                    queries.deleteSyncSettingValue(draft.entityId.value)
                }
            }
            if (confirmedScope == null) {
                recorder.recordBatch(drafts) { clearProjection() }
            } else {
                recorder.recordAuthorizedDeleteBatch(drafts, confirmedScope) { clearProjection() }
            }
            afterCommit {
                drafts.forEach { delegate.remove(it.entityId.value) }
                AppSyncScalarSettingsProjection.notifyChanged()
            }
        }
    }

    override fun hasKey(key: String): Boolean =
        readSetting(key, { delegate.hasKey(key) }) { it != null }

    private inline fun <T> readSetting(key: String, readLegacy: () -> T, readProjection: (String?) -> T): T {
        if (isAppSyncLocalOnlySetting(key)) return readLegacy()
        // A known key with no value has been cleared. The platform copy can lag a DB commit.
        val known = db.appSyncOperationQueries.getKnownSyncSettingValue(key).executeAsOneOrNull()
        return if (known == null) readLegacy() else readProjection(known.settingValue)
    }

    override fun keysWithPrefix(prefix: String): Set<String> = buildSet {
        addAll(delegate.keysWithPrefix(prefix))
        db.appSyncOperationQueries.getKnownSyncSettingsWithPrefix(prefix).executeAsList().forEach { setting ->
            if (!isAppSyncLocalOnlySetting(setting.settingKey)) {
                if (setting.settingValue == null) remove(setting.settingKey) else add(setting.settingKey)
            }
        }
    }

    private fun canonical(key: String): String? =
        db.appSyncOperationQueries.getSyncSettingValue(key).executeAsOneOrNull()?.settingValue

    internal fun putDatabaseString(key: String, value: String) = put(key, "string", value, project = null)

    private fun put(
        key: String,
        type: String,
        value: String,
        project: (() -> Unit)?,
    ) {
        if (isAppSyncLocalOnlySetting(key)) {
            project?.invoke()
            return
        }
        db.transaction {
            db.appSyncOperationQueries.recordKnownSyncSettingKey(key)
            recorder.record(
                domain = "settings",
                entityId = key,
                kind = if (canonical(key) == null) SyncOperationKind.Put else SyncOperationKind.Patch,
                fields = mapOf("type" to type, "value" to value),
                entityGeneration = recorder.currentGeneration("settings", key),
            ) { operation ->
                db.appSyncOperationQueries.upsertSyncSettingValue(
                    settingKey = key,
                    type = type,
                    value_ = value,
                    winnerOperationId = operation?.operationId?.value ?: PENDING_SETTINGS_MIGRATION_WINNER,
                    updatedAtEpochMillis = operation?.createdAtEpochMillis ?: 0L,
                )
            }
            if (project != null) {
                afterCommit {
                    project()
                    AppSyncScalarSettingsProjection.notifyChanged()
                }
            }
        }
    }

}

/** Shared with background sync, which can project settings through a different database driver. */
internal object AppSyncScalarSettingsProjection {
    private val changes = MutableStateFlow(0L)
    val revisions = changes.asStateFlow()

    /** Call after the canonical transaction and all raw scalar writes/removals complete. */
    fun notifyChanged() = changes.update { it + 1 }
}

internal const val PENDING_SETTINGS_MIGRATION_WINNER = "local-pending-bootstrap-migration"

/**
 * Settings in this list contain installation-local identifiers or transient UI state. They may
 * still belong in a portable backup, but publishing them through AppSync would make one device
 * interpret another device's local database identifiers.
 */
internal fun isAppSyncLocalOnlySetting(key: String): Boolean =
    !AppSyncPortabilityPolicy.isSettingPortable(key)
