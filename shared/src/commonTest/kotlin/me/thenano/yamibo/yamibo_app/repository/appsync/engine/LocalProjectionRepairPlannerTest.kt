package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncCausalContext
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDeviceEpoch
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDeviceId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationOrigin
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncSequence
import me.thenano.yamibo.yamibo_app.store.appsync.LocalSyncOperationDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalProjectionRepairPlannerTest {
    private val planner = LocalProjectionRepairPlanner()
    private val families = listOf<(Int) -> String>(
        { "appsettings.forumReadingMode.$it" },
        { "imagereadermodeoverride.tag.$it" },
        { "contentcover.preference.thread.$it" },
        { "appsync.chapter.v1.TagThread.1.$it" },
        { "smartcomic.progress.1.$it" },
    )

    @Test
    fun firstJoinFillsOnlyAbsentIdentitiesInTheNewPortableFamilies() {
        val localDrafts = families.flatMap { key -> (1..3).map { draft(key(it)) } }
        val cloud = reduce(families.flatMap { key ->
            listOf(draft(key(1), "cloud"), draft(key(2), kind = SyncOperationKind.Delete, generation = 2))
        })

        assertEquals(families.map { draft(it(3)) }, planner.planFirstJoin(localDrafts, cloud))
    }

    @Test
    fun sameAccountRejoinCarriesOnlyNewFamiliesMissingFromBothReplicas() {
        val localDrafts = families.flatMap { key -> (1..5).map { draft(key(it)) } } +
            draft("appsettings.applanguage")
        val previous = reduce(families.flatMap { key ->
            listOf(draft(key(1), "previous"), draft(key(2), kind = SyncOperationKind.Delete))
        })
        val cloud = reduce(families.flatMap { key ->
            listOf(draft(key(3), "cloud"), draft(key(4), kind = SyncOperationKind.Delete))
        })

        assertEquals(families.map { draft(it(5)) }, planner.planSameAccountRejoin(localDrafts, previous, cloud))
    }

    @Test
    fun boundAuditAcceptsDeletesAndChapterResetWithoutResurrectingStaleValues() {
        val deleted = families.map { draft(it(1)) }
        val chapter = draft("appsync.chapter.v1.TagThread.1.2")
        val cloud = reduce(deleted.map { it.copy(kind = SyncOperationKind.Delete, entityGeneration = 2) } +
            chapter.copy(fields = settingFields("null")))
        val localDrafts = deleted + chapter

        assertEquals(emptyList(), planner.plan(localDrafts, cloud))
        assertTrue(planner.isRepresented(localDrafts, cloud))
    }

    @Test
    fun boundAuditStillRepairsLiveMismatchesAndMissingIdentities() {
        val live = draft("appsettings.forumReadingMode.1")
        val missing = draft("imagereadermodeoverride.tag.2")
        val cloud = reduce(listOf(live.copy(fields = settingFields("cloud"), entityGeneration = 3)))

        assertEquals(listOf(live.copy(entityGeneration = 3), missing), planner.plan(listOf(live, missing), cloud))
        assertFalse(planner.isRepresented(listOf(live, missing), cloud))
    }

    @Test
    fun firstJoinPreservesOrdinarySettingsAndBoundAuditRepairsDivergence() {
        val live = draft("appsettings.applanguage")
        val deleted = draft("appsettings.apptheme")
        val cloud = reduce(listOf(live.copy(fields = settingFields("cloud"), entityGeneration = 2),
            deleted.copy(kind = SyncOperationKind.Delete, entityGeneration = 3)))
        val expected = listOf(live.copy(entityGeneration = 2), deleted.copy(entityGeneration = 4))

        assertEquals(emptyList(), planner.planFirstJoin(listOf(live, deleted), cloud))
        assertEquals(expected, planner.plan(listOf(live, deleted), cloud))
        assertFalse(planner.isRepresented(listOf(live, deleted), cloud))
    }

    @Test
    fun boundAuditTreatsEnumAndStringEncodingsOfTheSameSettingAsEqual() {
        val value = draft("appsettings.thememode", "DARK")
        val enum = value.copy(fields = value.fields + ("type" to "enum"))

        assertTrue(planner.isRepresented(listOf(enum), reduce(listOf(value))))
        assertEquals(emptyList(), planner.plan(listOf(enum), reduce(listOf(value))))
        assertTrue(planner.isRepresented(listOf(value), reduce(listOf(enum))))
        assertEquals(listOf(enum), planner.plan(listOf(enum), reduce(listOf(draft("appsettings.thememode", "LIGHT")))))
    }

    private fun draft(
        key: String,
        value: String = "local",
        kind: SyncOperationKind = SyncOperationKind.Put,
        generation: Long = 1,
    ) = LocalSyncOperationDraft(
        domainId = SyncDomainId("settings"),
        entityId = SyncEntityId(key),
        entityGeneration = generation,
        kind = kind,
        fields = settingFields(value),
    )

    private fun settingFields(value: String) = mapOf("type" to "string", "value" to value)

    private fun reduce(drafts: List<LocalSyncOperationDraft>): Map<SyncEntityKey, ResolvedSyncEntity> {
        val device = SyncDeviceId("cloud-device")
        val epoch = SyncDeviceEpoch("epoch")
        val operations = drafts.mapIndexed { index, draft ->
            val sequence = SyncSequence(index + 1L)
            SyncOperation(
                operationId = SyncOperation.idFor(device, epoch, sequence),
                deviceId = device,
                deviceEpoch = epoch,
                sequence = sequence,
                accountBinding = SyncAccountBinding("test-account"),
                domainId = draft.domainId,
                entityId = draft.entityId,
                entityGeneration = draft.entityGeneration,
                kind = draft.kind,
                fields = draft.fields,
                causalContext = SyncCausalContext(),
                createdAtEpochMillis = index + 1L,
                origin = SyncOperationOrigin.UserAction,
            )
        }
        val result = OperationReducer().reduce(emptyMap(), operations)
        assertEquals(emptyList(), result.quarantined)
        return result.entities
    }
}
