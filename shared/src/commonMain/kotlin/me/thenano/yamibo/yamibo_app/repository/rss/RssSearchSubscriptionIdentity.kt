package me.thenano.yamibo.yamibo_app.repository.rss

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
