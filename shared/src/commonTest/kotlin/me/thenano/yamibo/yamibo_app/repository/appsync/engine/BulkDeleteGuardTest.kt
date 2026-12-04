package me.thenano.yamibo.yamibo_app.repository.appsync.engine

import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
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

class BulkDeleteGuardTest {
    private val guard = BulkDeleteGuard { null }

    @Test
    fun confirmedRestoreAndAnOrdinaryDeleteCanArriveTogether() {
        val batch = (1L..21L).map { delete("restorer", it, "restore-confirmation", 21) }
        val ordinary = delete("another-device", 1)
        val incoming = listOf(ordinary) + batch

        val result = guard.evaluate(incoming) { 40 }

        assertEquals(incoming, result.accepted)
        assertTrue(result.quarantined.isEmpty())
    }

    @Test
    fun confirmedRestoreDoesNotAuthorizeAnotherDevicesUnconfirmedBulkDelete() {
        val batch = (1L..21L).map { delete("restorer", it, "restore-confirmation", 21) }
        val unconfirmed = (1L..21L).map { delete("another-device", it) }

        val result = guard.evaluate(batch + unconfirmed) { 40 }

        assertEquals(batch, result.accepted)
        assertEquals(unconfirmed, result.quarantined.map { it.operation })
    }

    private fun delete(deviceId: String, number: Long, authorization: String? = null, count: Int = 0): SyncOperation {
        val device = SyncDeviceId(deviceId)
        val epoch = SyncDeviceEpoch("epoch")
        val sequence = SyncSequence(number)
        return SyncOperation(
            operationId = SyncOperation.idFor(device, epoch, sequence),
            deviceId = device,
            deviceEpoch = epoch,
            sequence = sequence,
            accountBinding = SyncAccountBinding("account"),
            domainId = SyncDomainId("rss.search-subscription"),
            entityId = SyncEntityId("$deviceId-$number"),
            kind = SyncOperationKind.Delete,
            fields = if (authorization != null) mapOf(
                AppSyncBulkDeleteProofFields.SCOPE to "backup:overwrite-rss",
                AppSyncBulkDeleteProofFields.COUNT to count.toString(),
                AppSyncBulkDeleteProofFields.EXPIRES_AT to "200",
            ) else emptyMap(),
            createdAtEpochMillis = 100,
            origin = SyncOperationOrigin.UserAction,
            bulkDeleteAuthorizationId = authorization,
        )
    }
}
