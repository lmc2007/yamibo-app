package me.thenano.yamibo.yamibo_app.repository.settings

import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationReducer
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
import me.thenano.yamibo.yamibo_app.repository.rss.rssSearchSubscriptionSyncId
import kotlin.test.Test
import kotlin.test.assertEquals

class ImageReaderModeSyncTest {
    @Test
    fun legacyOverridesUseIndividualStableKeysAndIgnoreInvalidOrOrphanEntries() {
        val firstRssId = rssSearchSubscriptionSyncId("  New  RELEASE ", 2)
        val secondRssId = rssSearchSubscriptionSyncId("new release", 2)
        val legacy = """{
            "longStripTagKeys": ["35", "invalid"],
            "longStripRssKeys": ["99", "17"],
            "threadModes": {"123:all":"SCROLL_CONTINUOUS", "123:5":"unknown", "junk":"SCROLL_CONTINUOUS"}
        }"""

        val migrated = legacyImageReaderModeSyncValues(legacy) { if (it == 17L) firstRssId else null }

        assertEquals(
            mapOf(
                ImageReaderModeSyncKeys.tag(35) to "true",
                ImageReaderModeSyncKeys.rss(secondRssId) to "true",
                ImageReaderModeSyncKeys.thread(123, null) to "SCROLL_CONTINUOUS",
            ),
            migrated,
        )
    }

    @Test
    fun knownValuesAndDeletionsPreventLegacyReimportPerKey() {
        val deleted = ImageReaderModeSyncKeys.tag(1)
        val original = ImageReaderModeSyncKeys.tag(2)
        val replaced = ImageReaderModeSyncKeys.thread(3, null)
        val new = ImageReaderModeSyncKeys.thread(4, null)
        assertEquals(
            mapOf(original to "true"),
            pendingLegacyImageReaderModeValues(
                legacy = mapOf(deleted to "true", original to "true", replaced to "PAGED"),
                knownKeys = setOf(deleted, replaced, new),
            ),
        )
    }

    @Test
    fun devicesMergeChangesToDifferentOverridesAndKeepAnExplicitReset() {
        val tag = settingChange("first", 1, ImageReaderModeSyncKeys.tag(35), "true")
        val thread = settingChange("second", 1, ImageReaderModeSyncKeys.thread(35, null), "SINGLE_RTL")
        val reset = settingChange("second", 2, tag.entityId.value, null,
            SyncCausalContext().advance(tag.replicaKey, tag.sequence))

        val reduced = OperationReducer().reduce(emptyMap(), listOf(thread, reset, tag))
        assertEquals(emptyList(), reduced.quarantined)
        assertEquals(reset, reduced.entities.values.single { it.key.entityId == tag.entityId }.tombstone)
        assertEquals("SINGLE_RTL", reduced.entities.values.single { it.key.entityId == thread.entityId }.fields["value"]?.value)
    }

    private fun settingChange(
        deviceName: String,
        number: Long,
        key: String,
        value: String?,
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
            accountBinding = SyncAccountBinding("test-account"),
            domainId = SyncDomainId("settings"),
            entityId = SyncEntityId(key),
            kind = if (value == null) SyncOperationKind.Delete else SyncOperationKind.Put,
            fields = mapOf("type" to "string", "value" to value),
            causalContext = context,
            createdAtEpochMillis = number,
            origin = SyncOperationOrigin.UserAction,
        )
    }
}
