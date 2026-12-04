package me.thenano.yamibo.yamibo_app.repository.appsync.remote

import kotlinx.serialization.json.Json
import me.thenano.yamibo.yamibo_app.repository.appsync.domain.stableAppSyncFingerprint
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.*
import me.thenano.yamibo.yamibo_app.repository.backup.YamiboBackupFile
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertFalse

class LegacyEnvelopeFingerprintTest {
    private val json = Json { encodeDefaults = true; explicitNulls = true }

    private fun envelope(marker: String, payload: String): String =
        "[$marker:BEGIN]\nschema=1\nfingerprint=${stableAppSyncFingerprint(payload)}\npayload=$payload\n[$marker:END]"

    @Test
    fun legacyJournalWithoutNewDefaultFieldValidatesAndDetectsTampering() {
        val payload = AppSyncJournalPayload(
            SyncAccountBinding("synthetic"), SyncDeviceId("device"), SyncDeviceEpoch("epoch"),
            SyncWriterNonce("nonce"), 0, 0, emptyList(), SyncCausalContext(), heartbeatAtEpochMillis = 1,
        )
        val serialized = json.encodeToString(AppSyncJournalPayload.serializer(), payload)
            .replace(",\"publishedThroughSequence\":null", "")
        assertFalse(serialized.contains("\"publishedThroughSequence\""))
        val encoded = envelope(AppSyncJournalDefaults.JOURNAL_MARKER, serialized)
        val codec = AppSyncJournalEnvelopeCodec()
        assertIs<AppSyncJournalValidation.Valid>(codec.validate(encoded))
        assertIs<AppSyncJournalValidation.Invalid>(codec.validate(encoded.replace("synthetic", "tampered")))
    }

    @Test
    fun legacyCheckpointWithoutNewDefaultFieldValidatesAndDetectsTampering() {
        val codec = AppSyncCheckpointEnvelopeCodec()
        val payload = codec.createPayload("synthetic", SyncAccountBinding("account"), SyncCausalContext(),
            YamiboBackupFile(appVersionCode = 1, createdAt = 1), emptyList(), emptyList(), 1)
        val serialized = json.encodeToString(AppSyncCheckpointPayload.serializer(), payload)
            .replace(",\"resolvedEntities\":[]", "")
        assertFalse(serialized.contains("\"resolvedEntities\""))
        val encoded = envelope(AppSyncJournalDefaults.CHECKPOINT_MARKER, serialized)
        assertIs<AppSyncCheckpointValidation.Valid>(codec.validate(encoded))
        assertIs<AppSyncCheckpointValidation.Invalid>(codec.validate(encoded.replace("synthetic", "tampered")))
    }
}
