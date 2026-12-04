package me.thenano.yamibo.yamibo_app.repository.rss

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.domain.stableAppSyncFingerprint
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.backup.BackupRssSearchSubscription
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft

internal fun normalizeRssSearchKeyword(value: String): String =
    value.trim().replace(Regex("\\s+"), " ").lowercase()

internal fun rssSearchSubscriptionSyncId(
    query: String,
    forumId: Long?,
): String = "rss:${stableAppSyncFingerprint("${normalizeRssSearchKeyword(query)}|${forumId ?: ""}")}"

// Keep the V1 numeric wire fields while separating cross-device references from SQLite IDs.
internal fun rssSyncReferenceId(syncId: String): Long =
    (syncId.removePrefix("rss:").toULong(16) or (1UL shl 63)).toLong()

internal fun Database.rssSyncReferenceId(localId: Long): Long? =
    rssSearchSubscriptionQueries.getById(localId).executeAsOneOrNull()?.let {
        rssSyncReferenceId(rssSearchSubscriptionSyncId(it.query, it.forumId))
    }

internal fun Database.localRssSubscriptionId(referenceId: Long): Long? {
    // A legacy positive ID cannot identify a subscription on a different device.
    if (referenceId >= 0) return null
    val matches = rssSearchSubscriptionQueries.getAll().executeAsList().filter {
        rssSyncReferenceId(rssSearchSubscriptionSyncId(it.query, it.forumId)) == referenceId
    }
    // Pick the oldest row consistently for duplicates of one search. Refuse ambiguous hashes.
    val identities = matches.map { normalizeRssSearchKeyword(it.query) to it.forumId }.distinct()
    return if (identities.size == 1) matches.minOf { it.id } else null
}

internal const val RSS_SUBSCRIPTION_DOMAIN = "rss.search-subscription"

internal fun BackupRssSearchSubscription.toSyncDraft() = LocalSyncOperationDraft(
    domainId = SyncDomainId(RSS_SUBSCRIPTION_DOMAIN),
    entityId = SyncEntityId(syncId),
    kind = SyncOperationKind.Put,
    fields = mapOf(
        "title" to title,
        "query" to query,
        "forumId" to forumId?.toString(),
        "forumName" to forumName,
        "enabled" to enabled.toString(),
        "createdAt" to createdAt.toString(),
        "updatedAt" to updatedAt.toString(),
    ),
)
