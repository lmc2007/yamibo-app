package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import kotlinx.serialization.json.Json
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationId
import me.thenano.yamibo.yamibo_app.repository.appsync.AppSyncPortabilityPolicy

internal interface SyncDomainMaterializer {
    fun apply(entity: ResolvedSyncEntity)
    fun reconcileProjections()
    fun clearSyncableData() = Unit
}

internal class SqlDelightSyncDomainStateAdapter(
    db: Database,
    private val materializer: SyncDomainMaterializer,
    private val reducer: OperationReducer = OperationReducer(),
    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = true
    },
    private val nowMillis: () -> Long,
    private val onFullStateRead: () -> Unit = {},
) : SyncDomainStateAdapter {
    private val queries = db.appSyncOperationQueries

    override fun currentState(): Map<SyncEntityKey, ResolvedSyncEntity> {
        onFullStateRead()
        return queries.getResolvedEntities().executeAsList()
            .map { decodeEntity(it.encodedState) }
            .latestGenerations()
            .associateBy { it.key }
    }

    fun entityState(domainId: SyncDomainId, entityId: SyncEntityId): Map<SyncEntityKey, ResolvedSyncEntity> =
        queries.getResolvedEntitiesByDomainAndEntity(domainId.value, entityId.value)
            .executeAsList()
            .map { decodeEntity(it.encodedState) }
            .maxByOrNull { it.key.generation }
            ?.let { mapOf(it.key to it) }
            .orEmpty()

    fun currentGeneration(domainId: SyncDomainId, entityId: SyncEntityId, recreate: Boolean = true): Long {
        val latest = entityState(domainId, entityId)
            .values
            .maxByOrNull { it.key.generation }
            ?: return 1
        return if (recreate && (latest.tombstone != null || latest.relationPresent == false)) {
            latest.key.generation + 1
        } else {
            latest.key.generation
        }
    }

    override fun apply(result: OperationReductionResult) {
        applyWithinTransaction(result)
        materializer.reconcileProjections()
    }

    override fun applyWithinTransaction(result: OperationReductionResult) {
        materialize(result.entities.values)
    }

    fun recordLocal(operation: SyncOperation) {
        val result = reducer.reduce(
            current = entityState(operation.domainId, operation.entityId),
            operations = listOf(operation),
        )
        result.entities.values.forEach(::persist)
    }

    fun replaceRecoveryOperations(
        obsoleteIds: Set<SyncOperationId>,
        replacements: List<SyncOperation>,
    ) {
        queries.getResolvedEntities().executeAsList().forEach { row ->
            val entity = decodeEntity(row.encodedState)
            val fields = entity.fields.filterValues { it.operation.operationId !in obsoleteIds }
            val relation = entity.relationOperation?.takeUnless { it.operationId in obsoleteIds }
            val tombstone = entity.tombstone?.takeUnless { it.operationId in obsoleteIds }
            if (fields != entity.fields || relation != entity.relationOperation || tombstone != entity.tombstone) {
                persist(entity.copy(
                    fields = fields,
                    relationPresent = entity.relationPresent.takeIf { relation != null },
                    relationOperation = relation,
                    tombstone = tombstone,
                ))
            }
        }
        replacements.forEach { operation ->
            val result = reducer.reduce(entityState(operation.domainId, operation.entityId), listOf(operation))
            check(result.quarantined.isEmpty()) { "Recovery replacement cannot be reduced safely" }
            result.entities.values.forEach(::persist)
        }
    }

    override fun reconcileProjections() {
        materializer.reconcileProjections()
    }

    override fun adoptCheckpoint(entities: Collection<ResolvedSyncEntity>) {
        adoptCheckpointWithinTransaction(entities)
        materializer.reconcileProjections()
    }

    override fun adoptCheckpointWithinTransaction(entities: Collection<ResolvedSyncEntity>) {
        queries.clearResolvedEntities()
        materializer.clearSyncableData()
        materialize(entities)
    }

    private fun materialize(entities: Collection<ResolvedSyncEntity>) {
        entities.latestGenerations().sortedWith(
            compareBy(
                { MATERIALIZATION_ORDER[it.key.domainId.value] ?: Int.MAX_VALUE },
                { it.key.entityId.value },
            ),
        ).forEach { entity ->
            persist(entity)
            materializer.apply(entity)
        }
    }

    override fun entityCount(domainId: SyncDomainId): Int =
        queries.getResolvedEntitiesByDomain(domainId.value).executeAsList().size

    private fun persist(entity: ResolvedSyncEntity) {
        if (entity.key.domainId.value == "settings" &&
            !AppSyncPortabilityPolicy.isSettingPortable(entity.key.entityId.value)
        ) {
            queries.deleteResolvedEntitiesByDomainAndEntity(
                domainId = entity.key.domainId.value,
                entityId = entity.key.entityId.value,
            )
            return
        }
        queries.deleteSupersededResolvedEntityGenerations(
            domainId = entity.key.domainId.value,
            entityId = entity.key.entityId.value,
            entityGeneration = entity.key.generation,
        )
        queries.upsertResolvedEntity(
            entityKey = entity.key.stableKey(),
            domainId = entity.key.domainId.value,
            entityId = entity.key.entityId.value,
            entityGeneration = entity.key.generation,
            encodedState = json.encodeToString(ResolvedSyncEntity.serializer(), entity),
            updatedAtEpochMillis = nowMillis(),
        )
    }

    // Older clients could checkpoint superseded generations together with the newer state.
    private fun Collection<ResolvedSyncEntity>.latestGenerations(): Collection<ResolvedSyncEntity> =
        groupingBy { it.key.domainId to it.key.entityId }
            .reduce { _, latest, candidate ->
                if (latest.key.generation >= candidate.key.generation) latest else candidate
            }.values

    private fun decodeEntity(encodedState: String): ResolvedSyncEntity =
        json.decodeFromString(ResolvedSyncEntity.serializer(), encodedState)

    private fun SyncEntityKey.stableKey(): String =
        "${domainId.value}|${entityId.value}|$generation"

    private companion object {
        val MATERIALIZATION_ORDER = mapOf(
            "settings" to 0,
            "favorite.category" to 10,
            "favorite.collection" to 20,
            "favorite.item" to 30,
            "rss.search-subscription" to 25,
            "favorite.item-category" to 40,
            "favorite.item-collection" to 50,
            "favorite.update-event" to 55,
            "favorite.update-fid-filter" to 56,
            "favorite.update-category-filter" to 57,
            "detail-note" to 60,
            "bookmark" to 70,
            "reading.thread" to 80,
            "reading.image" to 81,
            "reading.tag-manga" to 82,
            "reading.tag-catalog" to 83,
            "reading.rss-search" to 84,
            "reading.rss-catalog" to 85,
            "reading.time" to 86,
        )
    }
}
