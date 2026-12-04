package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.chapterstate.CHAPTER_SETTING_PREFIX
import me.thenano.yamibo.yamibo_app.repository.contentcover.CONTENT_COVER_PREFERENCE_PREFIX
import me.thenano.yamibo.yamibo_app.repository.forum.SmartComicSyncKey
import me.thenano.yamibo.yamibo_app.repository.settings.FORUM_READING_MODE_SETTING_PREFIX
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft

/**
 * Builds only live, idempotent repairs. A missing local row is deliberately not
 * interpreted as a deletion because absence has no reliable ownership signal.
 */
internal class LocalProjectionRepairPlanner {
    fun planFirstJoin(
        localDrafts: List<LocalSyncOperationDraft>,
        cloudState: Map<SyncEntityKey, ResolvedSyncEntity>,
    ): List<LocalSyncOperationDraft> = plan(localDrafts, cloudState, firstJoin = true)

    fun planSameAccountRejoin(
        localDrafts: List<LocalSyncOperationDraft>,
        previousState: Map<SyncEntityKey, ResolvedSyncEntity>,
        cloudState: Map<SyncEntityKey, ResolvedSyncEntity>,
    ): List<LocalSyncOperationDraft> {
        val previousIdentities = previousState.keys.mapTo(hashSetOf()) { it.domainId to it.entityId }
        val candidates = localDrafts.filter {
            isMigratedFamily(it) && (it.domainId to it.entityId) !in previousIdentities
        }
        return planFirstJoin(candidates, cloudState)
    }

    fun plan(
        localDrafts: List<LocalSyncOperationDraft>,
        resolvedState: Map<SyncEntityKey, ResolvedSyncEntity>,
    ): List<LocalSyncOperationDraft> = plan(localDrafts, resolvedState, firstJoin = false)

    private fun plan(
        localDrafts: List<LocalSyncOperationDraft>,
        resolvedState: Map<SyncEntityKey, ResolvedSyncEntity>,
        firstJoin: Boolean,
    ): List<LocalSyncOperationDraft> {
        val latest = resolvedState.values
            .groupBy { it.key.domainId to it.key.entityId }
            .mapValues { (_, entities) -> entities.maxBy { it.key.generation } }
        return localDrafts.mapNotNull { local ->
            val current = latest[local.domainId to local.entityId]
            if (shouldKeepCurrent(local, current, firstJoin) || matches(local, current)) {
                return@mapNotNull null
            }
            when (local.kind) {
                SyncOperationKind.RelationAdd -> local.copy(
                    entityGeneration = current?.key?.generation ?: local.entityGeneration,
                )
                SyncOperationKind.Put -> local.copy(
                    entityGeneration = when {
                        current == null -> local.entityGeneration
                        current.tombstone != null -> current.key.generation + 1L
                        else -> current.key.generation
                    },
                )
                else -> error("Local snapshot repair may only contain live entities and relations")
            }
        }
    }

    fun isRepresented(
        localDrafts: List<LocalSyncOperationDraft>,
        resolvedState: Map<SyncEntityKey, ResolvedSyncEntity>,
    ): Boolean {
        val latest = resolvedState.values
            .groupBy { it.key.domainId to it.key.entityId }
            .mapValues { (_, entities) -> entities.maxBy { it.key.generation } }
        return localDrafts.all { local ->
            val current = latest[local.domainId to local.entityId]
            shouldKeepCurrent(local, current, firstJoin = false) || matches(local, current)
        }
    }

    private fun shouldKeepCurrent(
        local: LocalSyncOperationDraft,
        current: ResolvedSyncEntity?,
        firstJoin: Boolean,
    ): Boolean {
        if (current == null) return false
        if (local.hasCanonicalRssReference()) {
            return firstJoin || current.tombstone != null || current.relationPresent == false
        }
        if (local.domainId.value != "settings") return false
        // A first join can fill missing preferences without treating an older local value
        // as a new edit made after the device observed the cloud.
        if (firstJoin) return true
        if (!isMigratedFamily(local)) return false
        // Chapter clears use a string register so the clear and its clock travel together.
        val chapterReset = local.entityId.value.startsWith(CHAPTER_SETTING_PREFIX) &&
            current.fields["value"]?.value == "null"
        return current.tombstone != null || chapterReset
    }

    private fun isMigratedFamily(local: LocalSyncOperationDraft): Boolean {
        if (local.hasCanonicalRssReference()) return true
        if (local.domainId.value != "settings") return false
        val key = local.entityId.value
        return key.startsWith(CHAPTER_SETTING_PREFIX) ||
            key.startsWith(FORUM_READING_MODE_SETTING_PREFIX) ||
            key.startsWith("imagereadermodeoverride.") ||
            key.startsWith(CONTENT_COVER_PREFERENCE_PREFIX) ||
            SmartComicSyncKey.decode(key) != null
    }

    private fun LocalSyncOperationDraft.hasCanonicalRssReference(): Boolean = when (fields["targetType"]) {
        "RssSearch" -> fields["targetId"]?.toLongOrNull()?.let { it < 0 } == true
        "RssSearchThread" -> fields["parentId"]?.toLongOrNull()?.let { it < 0 } == true
        else -> false
    }

    private fun matches(
        local: LocalSyncOperationDraft,
        current: ResolvedSyncEntity?,
    ): Boolean {
        if (current == null || current.tombstone != null) return false
        if (local.kind == SyncOperationKind.RelationAdd && current.relationPresent != true) return false
        return local.fields.all { (field, value) ->
            val resolved = current.fields[field]?.value
            resolved == value || (
                local.domainId.value == "settings" && field == "type" &&
                    (value == "enum" && resolved == "string" || value == "string" && resolved == "enum")
            )
        }
    }
}
