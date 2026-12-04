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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OperationReducerGenerationTest {
    private val reducer = OperationReducer()

    @Test
    fun deviceCatchingUpAppliesUpdateAfterTheRecreatedSetting() {
        val old = change("old", 1, 1, SyncOperationKind.Put, "SINGLE_RTL")
        val cleared = change("old", 2, 1, SyncOperationKind.Delete)
        val recreated = change("writer-z", 1, 2, SyncOperationKind.Put, "SCROLL_CONTINUOUS", observed(cleared))
        val updated = change("writer-a", 1, 2, SyncOperationKind.Patch, "SINGLE_LTR", observed(recreated))
        val previous = reducer.reduce(operations = listOf(old, cleared)).entities

        val result = reducer.reduce(previous, listOf(updated, recreated))

        assertTrue(result.quarantined.isEmpty())
        assertEquals(setOf(recreated.operationId, updated.operationId), result.appliedOperationIds)
        val entity = result.entities.values.single()
        assertEquals(2L, entity.key.generation)
        assertEquals("SINGLE_LTR", entity.fields["value"]?.value)
    }

    @Test
    fun patchCannotCreateANewerGenerationWithoutPut() {
        val old = change("old", 1, 1, SyncOperationKind.Put, "SINGLE_RTL")
        val previous = reducer.reduce(operations = listOf(old)).entities
        val patch = change("writer-a", 1, 2, SyncOperationKind.Patch, "SINGLE_LTR", observed(old))

        val result = reducer.reduce(previous, listOf(patch))

        assertEquals(previous, result.entities)
        assertEquals(patch, result.quarantined.single().operation)
    }

    @Test
    fun laterReadingTimeCorrectionFromSameReplicaWinsWithoutACloudWatermark() {
        val original = readingTime("device", 1, "5000", SyncOperationKind.Put)
        val corrected = readingTime("device", 2, "3000", SyncOperationKind.Patch)

        val result = reducer.reduce(operations = listOf(corrected, original))

        assertEquals("3000", result.entities.values.single().fields["durationMillis"]?.value)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test
    fun concurrentReadingTimeFromDifferentReplicasStillKeepsTheLargerValue() {
        val original = readingTime("device-a", 1, "5000", SyncOperationKind.Put)
        val concurrent = readingTime("device-b", 2, "3000", SyncOperationKind.Patch)

        val result = reducer.reduce(operations = listOf(concurrent, original))

        assertEquals("5000", result.entities.values.single().fields["durationMillis"]?.value)
    }

    private fun readingTime(device: String, number: Long, duration: String, kind: SyncOperationKind): SyncOperation =
        change(device, number, 1, kind).copy(
            domainId = SyncDomainId("reading.time"),
            entityId = SyncEntityId("2026-12-03"),
            fields = mapOf("durationMillis" to duration),
        )

    private fun observed(op: SyncOperation) = SyncCausalContext().advance(op.replicaKey, op.sequence)

    private fun change(
        deviceName: String,
        number: Long,
        generation: Long,
        kind: SyncOperationKind,
        value: String? = null,
        context: SyncCausalContext = SyncCausalContext(),
    ): SyncOperation {
        val device = SyncDeviceId(deviceName)
        val epoch = SyncDeviceEpoch("epoch")
        val sequence = SyncSequence(number)
        return SyncOperation(
            operationId = SyncOperation.idFor(device, epoch, sequence),
            deviceId = device,
            deviceEpoch = epoch,
            sequence = sequence,
            accountBinding = SyncAccountBinding("account"),
            domainId = SyncDomainId("settings"),
            entityId = SyncEntityId("imagereadermodeoverride.thread.42.all"),
            entityGeneration = generation,
            kind = kind,
            fields = if (value == null) emptyMap() else mapOf("type" to "string", "value" to value),
            causalContext = context,
            createdAtEpochMillis = number,
            origin = SyncOperationOrigin.UserAction,
        )
    }
}
