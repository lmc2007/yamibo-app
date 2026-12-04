package me.thenano.yamibo.yamibo_app.repository.appsync

import me.thenano.yamibo.yamibo_app.repository.forum.SmartComicSyncPosition
import me.thenano.yamibo.yamibo_app.repository.forum.SmartComicSyncKey
import me.thenano.yamibo.yamibo_app.repository.forum.smartComicAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationReducer
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDeviceEpoch
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDeviceId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationOrigin
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncSequence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SmartComicProgressSyncTest {
    @Test
    fun chapterKeyIncludesBoardAndThread() {
        val key = SmartComicSyncKey(47, 1234)
        assertEquals(key, SmartComicSyncKey.decode(key.encode()))
        assertNotEquals(key.encode(), SmartComicSyncKey(48, 1234).encode())
        assertNull(SmartComicSyncKey.decode("smartcomic.progress.-1.1234"))
        assertNull(SmartComicSyncKey.decode("smartcomic.progress.047.1234"))
    }

    @Test
    fun visitAndReadCarryCoherentGeometryAndResetHasNoGeometry() {
        val visit = SmartComicSyncPosition(55, 3, 6, 7, true, 1000)
        val account = smartComicAccountBinding(55)
        assertEquals(visit, SmartComicSyncPosition.decode(visit.encode(), account))
        val reset = SmartComicSyncPosition(55, 1, 0, 0, false, 2000)
        assertEquals(reset, SmartComicSyncPosition.decode(reset.encode(), account))
        assertNull(SmartComicSyncPosition.decode(visit.copy(imageIndex = 7).encode(), account))
        assertNull(SmartComicSyncPosition.decode(reset.copy(page = 2).encode(), account))
        assertNull(SmartComicSyncPosition.decode(visit.encode(), smartComicAccountBinding(56)))
    }

    @Test
    fun existingSettingsContractCarriesResetWithoutQuarantine() {
        val key = SmartComicSyncKey(47, 1234)
        val visit = SmartComicSyncPosition(55, 3, 6, 7, true, 1000)
        val reset = SmartComicSyncPosition(55, 1, 0, 0, false, 2000)
        val operations = listOf(operation(key, visit, 1), operation(key, reset, 2))
        val result = OperationReducer().reduce(operations = operations.reversed())
        assertTrue(result.quarantined.isEmpty())
        val resolved = result.entities.values.single()
        assertEquals(reset.encode(), resolved.fields.getValue("value").value)
        assertEquals("string", resolved.fields.getValue("type").value)
        assertNull(resolved.tombstone)
    }

    private fun operation(key: SmartComicSyncKey, position: SmartComicSyncPosition, sequence: Long): SyncOperation {
        val draft = position.draft(key, generation = 1)
        val device = SyncDeviceId("smart-comic-test-device")
        val epoch = SyncDeviceEpoch("smart-comic-test-epoch")
        val seq = SyncSequence(sequence)
        return SyncOperation(
            operationId = SyncOperation.idFor(device, epoch, seq),
            deviceId = device,
            deviceEpoch = epoch,
            sequence = seq,
            accountBinding = smartComicAccountBinding(position.owner),
            domainId = draft.domainId,
            entityId = draft.entityId,
            kind = draft.kind,
            fields = draft.fields,
            createdAtEpochMillis = position.observedAt,
            origin = SyncOperationOrigin.UserAction,
        )
    }
}
