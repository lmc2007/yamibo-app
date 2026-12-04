package me.thenano.yamibo.yamibo_app.repository.appsync

import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncIdentityGenerator
import me.thenano.yamibo.yamibo_app.repository.backup.favoriteUpdateEventIdentity
import me.thenano.yamibo.yamibo_app.repository.rss.localRssSubscriptionId
import me.thenano.yamibo.yamibo_app.repository.rss.rssSyncReferenceId

internal fun backfillLocalFavoriteData(db: Database) {
    // These identities are also needed by local favorite filters and backups.
    if (!AppSyncService.MODULE_ENABLED && !db.favoriteUpdateEventQueries.needsLocalFavoriteBackfill().executeAsOne()) return
    db.transaction {
        backfillStableContainerIds(db)
        backfillFavoriteUpdateSyncState(db)
    }
}

private fun backfillStableContainerIds(db: Database) {
    db.localFavoriteCategoryQueries.getAll().executeAsList()
        .filter { it.syncId == null }
        .forEach {
            db.localFavoriteCategoryQueries.setSyncId(
                SyncIdentityGenerator.stableEntityId().value,
                it.id,
            )
        }
    db.localFavoriteCollectionQueries.getAll().executeAsList()
        .filter { it.syncId == null }
        .forEach {
            db.localFavoriteCollectionQueries.setSyncId(
                SyncIdentityGenerator.stableEntityId().value,
                it.id,
            )
        }
}

private fun backfillFavoriteUpdateSyncState(db: Database) {
    val eventQueries = db.favoriteUpdateEventQueries
    val existingBySyncId = linkedMapOf<String, Long>()
    eventQueries.getAll().executeAsList()
        .mapNotNull { storedEvent ->
            val event = if (storedEvent.targetType == "RssSearch" && storedEvent.targetId < 0) {
                val localId = db.localRssSubscriptionId(storedEvent.targetId) ?: return@mapNotNull null
                eventQueries.setTargetId(localId, storedEvent.syncId)
                storedEvent.copy(targetId = localId)
            } else storedEvent
            val detailIds = event.detailIds.orEmpty().split(",")
                .mapNotNull { it.trim().toLongOrNull() }
            fun identityFor(targetId: Long) = favoriteUpdateEventIdentity(
                targetType = event.targetType,
                targetId = targetId,
                authorId = event.authorId,
                mode = event.mode,
                detailIds = detailIds,
                ambiguous = event.ambiguous != 0L,
                detectedAt = event.detectedAt,
                summary = event.summary,
                title = event.title,
                sourceDiscriminator = event.sourceDiscriminator,
            )
            val legacyIdentity = identityFor(event.targetId)
            val identity = if (event.targetType == "RssSearch") {
                val referenceId = db.rssSyncReferenceId(event.targetId) ?: return@mapNotNull null
                identityFor(referenceId)
            } else legacyIdentity
            val storedIdentityIsValid = event.syncId.isBlank() ||
                (event.syncId == identity.syncId && event.sourceFingerprint == identity.sourceFingerprint) ||
                (event.syncId == legacyIdentity.syncId && event.sourceFingerprint == legacyIdentity.sourceFingerprint)
            require(storedIdentityIsValid) { "FavoriteUpdate identity does not match its canonical source" }
            event to identity
        }
        // Keep existing canonical rows to avoid a transient unique-key collision during migration.
        .sortedWith(compareBy({ (event, identity) -> event.syncId != identity.syncId }, { it.first.id }))
        .forEach { (event, identity) ->
            val syncId = identity.syncId
            val existingId = existingBySyncId[syncId]
            if (existingId == null) {
                if (event.syncId != syncId || event.sourceFingerprint != identity.sourceFingerprint ||
                    event.sourceDiscriminator != identity.sourceDiscriminator
                ) {
                    eventQueries.setIdentity(syncId, identity.sourceFingerprint, identity.sourceDiscriminator, event.id)
                }
                existingBySyncId[syncId] = event.id
            } else {
                val existing = eventQueries.getById(existingId).executeAsOne()
                listOfNotNull(existing.readAt, event.readAt).maxOrNull()
                    ?.let { eventQueries.markRead(it, existingId) }
                listOfNotNull(existing.dismissedAt, event.dismissedAt).maxOrNull()
                    ?.let { eventQueries.dismiss(it, existingId) }
                eventQueries.deleteById(event.id)
            }
        }

    val fidChoices = db.favoriteUpdateFidChoiceQueries
    db.favoriteUpdateFidFilterQueries.getAll().executeAsList().forEach { filter ->
        if (fidChoices.getByFid(filter.fid).executeAsOneOrNull() == null) {
            fidChoices.upsertChoice(filter.fid, filter.enabled, null, filter.updatedAt)
        }
    }

    val categoryChoices = db.favoriteUpdateCategoryChoiceQueries
    val categorySyncIds = db.localFavoriteCategoryQueries.getAll().executeAsList()
        .mapNotNull { category -> category.syncId?.let { category.id to it } }
        .toMap()
    db.favoriteUpdateCategoryFilterQueries.getAll().executeAsList().forEach { filter ->
        val syncId = categorySyncIds[filter.categoryId] ?: return@forEach
        if (categoryChoices.getBySyncId(syncId).executeAsOneOrNull() == null) {
            categoryChoices.upsertChoice(syncId, filter.enabled, null, filter.updatedAt)
        }
    }
}
