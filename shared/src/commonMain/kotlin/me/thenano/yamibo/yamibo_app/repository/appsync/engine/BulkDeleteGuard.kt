package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncBulkDeleteAuthorization
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind

internal data class BulkDeleteThreshold(
    val absoluteCount: Int,
    val fraction: Double,
) {
    init {
        require(absoluteCount > 0)
        require(fraction > 0.0 && fraction <= 1.0)
    }
}

internal object AppSyncBulkDeletePolicy {
    private val thresholds = mapOf(
        SyncDomainId("settings") to BulkDeleteThreshold(20, 0.20),
        SyncDomainId("favorite.item") to BulkDeleteThreshold(50, 0.20),
        SyncDomainId("favorite.category") to BulkDeleteThreshold(20, 0.20),
        SyncDomainId("favorite.collection") to BulkDeleteThreshold(30, 0.20),
        SyncDomainId("detail-note") to BulkDeleteThreshold(50, 0.20),
        SyncDomainId("bookmark") to BulkDeleteThreshold(50, 0.20),
        SyncDomainId("reading.thread") to BulkDeleteThreshold(100, 0.20),
        SyncDomainId("reading.image") to BulkDeleteThreshold(100, 0.20),
        SyncDomainId("reading.tag-manga") to BulkDeleteThreshold(100, 0.20),
        SyncDomainId("reading.time") to BulkDeleteThreshold(100, 0.20),
    )

    fun threshold(domainId: SyncDomainId): BulkDeleteThreshold =
        thresholds[domainId] ?: BulkDeleteThreshold(20, 0.20)

    fun configuredThresholds(): Map<SyncDomainId, BulkDeleteThreshold> = thresholds.toMap()
}

internal object AppSyncBulkDeleteProofFields {
    const val SCOPE = "appsyncBulkDeleteScope"
    const val COUNT = "appsyncBulkDeleteCount"
    const val EXPIRES_AT = "appsyncBulkDeleteExpiresAt"
}

internal data class BulkDeleteGuardResult(
    val accepted: List<SyncOperation>,
    val quarantined: List<SyncQuarantinedOperation>,
)

internal class BulkDeleteGuard(
    private val authorizationLookup: (String) -> AppSyncBulkDeleteAuthorization?,
) {
    fun evaluate(
        operations: List<SyncOperation>,
        domainEntityCount: (SyncDomainId) -> Int,
    ): BulkDeleteGuardResult {
        val quarantined = mutableListOf<SyncQuarantinedOperation>()
        operations
            .filter { it.kind == SyncOperationKind.Delete }
            .groupBy { it.domainId }
            .forEach { (domainId, deletes) ->
                val total = domainEntityCount(domainId).coerceAtLeast(0)
                val threshold = AppSyncBulkDeletePolicy.threshold(domainId)
                val unconfirmed = deletes.groupBy { operation ->
                    Triple(operation.accountBinding, operation.replicaKey, operation.bulkDeleteAuthorizationId)
                }.flatMap { (group, batch) ->
                    val authorizationId = group.third
                    if (authorizationId != null && isAuthorized(domainId, authorizationId, batch)) {
                        emptyList()
                    } else {
                        batch
                    }
                }
                if (unconfirmed.size > threshold.absoluteCount &&
                    total > 0 && unconfirmed.size.toDouble() / total > threshold.fraction
                ) {
                    quarantined += unconfirmed.map { operation ->
                        SyncQuarantinedOperation(operation, "Suspicious bulk delete lacks matching authorization")
                    }
                }
            }
        val rejected = quarantined.mapTo(hashSetOf()) { it.operation.operationId }
        return BulkDeleteGuardResult(operations.filterNot { it.operationId in rejected }, quarantined)
    }

    private fun isAuthorized(domainId: SyncDomainId, authorizationId: String, batch: List<SyncOperation>): Boolean {
        val stored = authorizationLookup(authorizationId)
        if (stored != null && stored.domainId == domainId.value && stored.operationCount == batch.size.toLong() &&
            batch.all { it.createdAtEpochMillis <= stored.expiresAtEpochMillis }
        ) {
            return true
        }
        val commonScope = batch.first().fields[AppSyncBulkDeleteProofFields.SCOPE]
        if (commonScope.isNullOrBlank()) return false
        return batch.all { operation ->
            val expiresAt = operation.fields[AppSyncBulkDeleteProofFields.EXPIRES_AT]?.toLongOrNull() ?: return@all false
            operation.fields[AppSyncBulkDeleteProofFields.SCOPE] == commonScope &&
                operation.fields[AppSyncBulkDeleteProofFields.COUNT]?.toLongOrNull() == batch.size.toLong() &&
                operation.createdAtEpochMillis <= expiresAt
        }
    }
}
