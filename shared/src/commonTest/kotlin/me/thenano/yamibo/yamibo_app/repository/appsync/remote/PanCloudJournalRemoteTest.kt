package me.thenano.yamibo.yamibo_app.repository.appsync.remote

import io.github.littlesurvival.dto.value.FormHash
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalRemote
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncCheckpointPublishResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncCheckpointRetentionResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalLoadResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalPublishResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.LoadedAppSyncJournal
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
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncWriterNonce
import me.thenano.yamibo.yamibo_app.repository.backup.YamiboBackupFile
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudAccountRepository
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudApiClient
import me.thenano.yamibo.yamibo_app.repository.settings.AppSettingsRepository
import me.thenano.yamibo.yamibo_app.repository.settings.AppSyncBackend
import me.thenano.yamibo.yamibo_app.repository.settings.ImageReaderModeSyncKeys
import me.thenano.yamibo.yamibo_app.repository.settings.ReadingMode
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class PanCloudJournalRemoteTest {

    private class MemorySettingsStore : SettingsStore {
        private val values = mutableMapOf<String, String>()

        override fun getInt(key: String, defaultValue: Int): Int = values[key]?.toIntOrNull() ?: defaultValue
        override fun putInt(key: String, value: Int) {
            values[key] = value.toString()
        }

        override fun getFloat(key: String, defaultValue: Float): Float = values[key]?.toFloatOrNull() ?: defaultValue
        override fun putFloat(key: String, value: Float) {
            values[key] = value.toString()
        }

        override fun getString(key: String, defaultValue: String): String = values[key] ?: defaultValue
        override fun putString(key: String, value: String) {
            values[key] = value
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = values[key]?.toBooleanStrictOrNull() ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) {
            values[key] = value.toString()
        }

        override fun remove(key: String) {
            values.remove(key)
        }

        override fun hasKey(key: String): Boolean = key in values
    }

    private data class FileEntry(
        val id: String,
        val name: String,
        val updatedAt: Long,
        val content: String,
    )

    private class Harness {
        private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val settingsStore = MemorySettingsStore()
        val appSettings = AppSettingsRepository(settingsStore)
        val files = mutableListOf<FileEntry>()
        var downloadCount = 0
        val deletedFiles = mutableListOf<String>()
        var rejectUpload = false
        var acceptWithoutStoring = false
        var rejectJournalPromotion = false
        var rejectPreviousRestoration = false
        var loseNextStageUploadReceipt = false
        private var uploadCount = 0

        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/api/files" && request.method == HttpMethod.Get -> {
                    val items = files.joinToString(",") { f ->
                        """{"id":"${f.id}","name":"${f.name}","type":"file","size":1,"is_chunks":false,"updated_at":${f.updatedAt}}"""
                    }
                    respond("""{"success":true,"data":[$items]}""", HttpStatusCode.OK, jsonHeaders)
                }
                request.url.encodedPath == "/api/files/upload" && request.method == HttpMethod.Post -> {
                    if (rejectUpload) return@MockEngine respond("""{"success":false,"error":"offline"}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                    val contentType = requireNotNull(request.body.contentType)
                    assertEquals(ContentType.MultiPart.FormData, contentType.withoutParameters())
                    val boundary = requireNotNull(contentType.parameter("boundary"))
                    val parts = request.body.toByteArray().decodeToString().split("--$boundary")
                    val file = parts.single { it.contains("name=\"file\"") }
                    val name = file.substringAfter("filename=\"").substringBefore('"')
                    val content = file.substringAfter("\r\n\r\n").removeSuffix("\r\n")
                    val parent = parts.single { it.contains("name=\"parent_id\"") }
                    assertEquals("folder-1", parent.substringAfter("\r\n\r\n").removeSuffix("\r\n"))
                    check(files.none { it.name == name }) { "Existing file must be deleted before replacement" }
                    val id = "upload-${++uploadCount}"
                    if (!acceptWithoutStoring) files += FileEntry(id, name, uploadCount.toLong(), content)
                    if (loseNextStageUploadReceipt && name.startsWith("yamibo-stage-")) {
                        loseNextStageUploadReceipt = false
                        return@MockEngine respond("""{"success":false}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                    }
                    respond("""{"success":true,"data":{"file_id":"$id","name":"$name","size":${content.length}}}""",
                        HttpStatusCode.OK, jsonHeaders)
                }
                request.url.encodedPath.endsWith("/rename") && request.method == HttpMethod.Put -> {
                    val id = request.url.encodedPath.removePrefix("/api/files/").removeSuffix("/rename")
                    val name = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("name").jsonPrimitive.content
                    if (rejectJournalPromotion && name.startsWith("journal-")) {
                        return@MockEngine respond("""{"success":false,"error":"offline"}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                    }
                    check(files.none { it.name == name && it.id != id }) { "Name already exists: $name" }
                    val at = files.indexOfFirst { it.id == id }
                    if (rejectPreviousRestoration && files[at].name.startsWith("yamibo-previous-")) {
                        return@MockEngine respond("""{"success":false}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                    }
                    files[at] = files[at].copy(name = name)
                    respond("""{"success":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                request.url.encodedPath.startsWith("/api/files/") && request.method == HttpMethod.Delete -> {
                    val id = request.url.encodedPath.removePrefix("/api/files/")
                    check(files.removeAll { it.id == id }) { "No file to delete: $id" }
                    deletedFiles += id
                    respond("""{"success":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                request.url.encodedPath.startsWith("/api/files/") &&
                    request.url.encodedPath.endsWith("/download") && request.method == HttpMethod.Get -> {
                    val id = request.url.encodedPath
                        .removePrefix("/api/files/")
                        .removeSuffix("/download")
                    downloadCount++
                    val file = files.singleOrNull { it.id == id }
                    if (file == null) respond("not found", HttpStatusCode.NotFound)
                    else respond(file.content.encodeToByteArray(), HttpStatusCode.OK)
                }
                else -> respond("""{"success":false,"error":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }

        val apiClient = PanCloudApiClient(HttpClient(engine), baseUrl = "https://pan.test/api").also {
            it.accessToken = "at"
        }
        val accountRepository = PanCloudAccountRepository(apiClient, appSettings)
        val remote = PanCloudJournalRemote(apiClient, accountRepository)

        init {
            appSettings.panCloudFolderId.setValue("folder-1")
        }
    }

    @Test
    fun failedReplacementUploadKeepsTheVerifiedJournalVisible() = runBlocking {
        val h = Harness()
        val payload = emptyJournalPayload()
        val formHash = FormHash("test")
        val first = assertIs<AppSyncJournalPublishResult.Verified>(h.remote.publishOwnJournal(payload, null, formHash))
        h.rejectUpload = true
        assertIs<AppSyncJournalPublishResult.Unknown>(h.remote.publishOwnJournal(payload.copy(heartbeatAtEpochMillis = 20), first.journal.fingerprint, formHash))
        val reader = PanCloudJournalRemote(h.apiClient, h.accountRepository)
        val reloaded = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(accountBinding, true))
        assertEquals(listOf(first.journal.remoteId), reloaded.journals.map { it.remoteId })
    }

    @Test
    fun publishDoesNotTrustAReceiptWithoutReadback() = runBlocking {
        val h = Harness()
        h.acceptWithoutStoring = true
        assertIs<AppSyncJournalPublishResult.Unknown>(h.remote.publishOwnJournal(emptyJournalPayload(), null, FormHash("test")))
        Unit
    }

    @Test
    fun interruptedPromotionKeepsOldJournalReadableAndCanResume() = runBlocking {
        val h = Harness()
        val formHash = FormHash("test")
        val original = emptyJournalPayload()
        val first = assertIs<AppSyncJournalPublishResult.Verified>(h.remote.publishOwnJournal(original, null, formHash)).journal
        val replacement = original.copy(heartbeatAtEpochMillis = 25)
        h.rejectJournalPromotion = true
        h.rejectPreviousRestoration = true
        assertIs<AppSyncJournalPublishResult.Unknown>(h.remote.publishOwnJournal(replacement, first.fingerprint, formHash))
        assertEquals("yamibo-previous-journal-device-1_epoch-1.json", h.files.first { it.id == first.remoteId }.name)
        val reader = PanCloudJournalRemote(h.apiClient, h.accountRepository)
        val afterFailure = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(accountBinding, true))
        assertEquals(listOf(first.remoteId), afterFailure.journals.map { it.remoteId })
        h.rejectJournalPromotion = false
        assertIs<AppSyncJournalPublishResult.Verified>(reader.publishOwnJournal(replacement, first.fingerprint, formHash))
        val reloaded = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(accountBinding, true))
        assertEquals(replacement, reloaded.journals.single().payload)
        assertEquals(1, h.files.size)
    }

    @Test
    fun aFreshHeartbeatDoesNotStrandTheSupersededStage() = runBlocking {
        val h = Harness()
        val formHash = FormHash("test")
        val payload = emptyJournalPayload()
        val first = assertIs<AppSyncJournalPublishResult.Verified>(h.remote.publishOwnJournal(payload, null, formHash)).journal
        h.loseNextStageUploadReceipt = true
        assertIs<AppSyncJournalPublishResult.Unknown>(h.remote.publishOwnJournal(payload.copy(heartbeatAtEpochMillis = 10), first.fingerprint, formHash))
        val newProcess = PanCloudJournalRemote(h.apiClient, h.accountRepository)
        val next = assertIs<AppSyncJournalPublishResult.Verified>(newProcess.publishOwnJournal(payload.copy(heartbeatAtEpochMillis = 20), first.fingerprint, formHash))
        assertEquals(listOf(next.journal.remoteId), h.files.map { it.id })
    }

    @Test
    fun discoveryExcludesVerifiedFilesOfAnotherForumAccount() = runBlocking {
        val h = Harness()
        val payload = emptyJournalPayload()
        val formHash = FormHash("test")
        assertIs<AppSyncJournalPublishResult.Verified>(h.remote.publishOwnJournal(payload, null, formHash))
        val other = SyncAccountBinding("other")
        val ownPayload = payload.copy(accountBinding = other, deviceId = SyncDeviceId("device-2"))
        assertIs<AppSyncJournalPublishResult.Verified>(h.remote.publishOwnJournal(ownPayload, null, formHash))
        val index = AppSyncIndexPayload(accountBinding, updatedAtEpochMillis = 1, journals = listOf(AppSyncIndexJournalReference("foreign-replica", 1, null)))
        h.files += FileEntry("index", "index.json", 1, AppSyncIndexEnvelopeCodec().encode(index))
        val reloaded = assertIs<AppSyncJournalLoadResult.Success>(h.remote.loadJournals(other, true))
        assertEquals(listOf(ownPayload), reloaded.journals.map { it.payload })
        assertEquals(emptySet(), reloaded.indexedReplicaKeys)
    }

    @Test
    fun checkpointPublishRequiresReadbackAndDoesNotDuplicateSamePublication() = runBlocking {
        val h = Harness()
        val hash = FormHash("test")
        val payload = checkpoint("one", accountBinding)
        h.acceptWithoutStoring = true
        assertIs<AppSyncCheckpointPublishResult.Unknown>(h.remote.publishCheckpoint(payload, hash))
        h.acceptWithoutStoring = false
        val verified = assertIs<AppSyncCheckpointPublishResult.Verified>(h.remote.publishCheckpoint(payload, hash))
        assertEquals(verified, h.remote.publishCheckpoint(payload, hash))
        assertEquals(listOf(verified.checkpoint.remoteId), h.files.map { it.id })
    }

    @Test
    fun sharingAFolderDoesNotOverwriteOrPruneAnotherAccountsCheckpoints() = runBlocking {
        val h = Harness()
        val hash = FormHash("test")
        val foreign = SyncAccountBinding("other")
        val oldForeign = checkpoint("same", foreign)
        val foreignFile = assertIs<AppSyncCheckpointPublishResult.Verified>(h.remote.publishCheckpoint(oldForeign, hash))
        assertIs<AppSyncCheckpointPublishResult.Verified>(h.remote.publishCheckpoint(checkpoint("same", accountBinding), hash))
        assertIs<AppSyncCheckpointPublishResult.Verified>(h.remote.publishCheckpoint(checkpoint("new", accountBinding), hash))

        val retained = assertIs<AppSyncCheckpointRetentionResult.Verified>(
            h.remote.enforceCheckpointRetention(accountBinding, hash, maximumCheckpoints = 1),
        )
        assertEquals(setOf("new"), retained.retainedCheckpointIds)
        val foreignView = assertIs<AppSyncJournalLoadResult.Success>(h.remote.loadJournals(foreign, true))
        assertEquals(listOf(foreignFile.checkpoint), foreignView.checkpoints)
        val ownView = assertIs<AppSyncJournalLoadResult.Success>(h.remote.loadJournals(accountBinding, true))
        assertEquals(listOf("new"), ownView.checkpoints.map { it.envelope.payload.checkpointId })
    }

    @Test
    fun removingForeignLegacyCheckpointDoesNotChangeCurrentAccountsPublication() = runBlocking {
        val h = Harness()
        val hash = FormHash("test")
        val foreign = checkpoint("same", SyncAccountBinding("other"))
        h.files += FileEntry("legacy", "checkpoint-same.json", 1, AppSyncCheckpointEnvelopeCodec().encode(foreign))
        val payload = checkpoint("same", accountBinding)
        val result = assertIs<AppSyncCheckpointPublishResult.Verified>(h.remote.publishCheckpoint(payload, hash))
        h.files.removeAll { it.id == "legacy" }
        assertEquals(result, h.remote.publishCheckpoint(payload, hash))
        assertEquals(listOf(result.checkpoint.remoteId), h.files.map { it.id })
    }

    private fun checkpoint(id: String, binding: SyncAccountBinding) = AppSyncCheckpointEnvelopeCodec().createPayload(
        checkpointId = id,
        accountBinding = binding,
        coverage = SyncCausalContext(),
        snapshot = YamiboBackupFile(appVersionCode = 1, createdAt = 1),
        tombstones = emptyList(),
        createdAtEpochMillis = 1,
    )

    @Test
    fun authoritativeDiscoveryRejectsCorruptJournalInsteadOfTreatingItAsAbsent() = runBlocking {
        val harness = Harness()
        harness.files += FileEntry("broken", "journal-legacy.json", 1, "not a valid journal")
        val loaded = harness.remote.loadJournals(SyncAccountBinding("account-1"), forceDiscovery = true)
        assertIs<AppSyncJournalLoadResult.RetryableFailure>(loaded)
        Unit
    }

    private val accountBinding = SyncAccountBinding("account-1")

    private fun emptyJournalPayload() = AppSyncJournalPayload(
        accountBinding = accountBinding,
        deviceId = SyncDeviceId("device-1"),
        deviceEpoch = SyncDeviceEpoch("epoch-1"),
        writerNonce = SyncWriterNonce("nonce-1"),
        firstSequence = 0,
        lastSequence = 0,
        operations = emptyList(),
        observed = SyncCausalContext(),
        heartbeatAtEpochMillis = 0,
    )

    @Test
    fun selectedPanCloudWaitsUntilAttachedAndNeverSendsOperationsToForum() = runBlocking {
        val forum = RecordingRemote()
        val pan = RecordingRemote()
        var attached: AppSyncJournalRemote? = null
        var choice = AppSyncBackend.PAN_CLOUD
        val remote = SwitchableAppSyncJournalRemote(forum, { attached }, { choice })
        val hash = FormHash("test-form-hash")

        assertIs<AppSyncJournalLoadResult.RetryableFailure>(remote.loadJournals(accountBinding, true))
        assertIs<AppSyncJournalPublishResult.Unknown>(remote.publishOwnJournal(emptyJournalPayload(), null, hash))
        assertIs<AppSyncCloudResetResult.RetryableFailure>(remote.deleteAllVerifiedSyncData(accountBinding, hash))
        assertEquals(emptyList(), forum.calls)

        attached = pan
        remote.loadJournals(accountBinding, true)
        remote.publishOwnJournal(emptyJournalPayload(), null, hash)
        assertEquals(listOf("load", "publish"), pan.calls)
        assertEquals(emptyList(), forum.calls)

        choice = AppSyncBackend.FORUM
        remote.loadJournals(accountBinding, false)
        assertEquals(listOf("load"), forum.calls)
    }

    private class RecordingRemote : AppSyncJournalRemote {
        val calls = mutableListOf<String>()

        override suspend fun loadJournals(accountBinding: SyncAccountBinding, forceDiscovery: Boolean): AppSyncJournalLoadResult {
            calls += "load"
            return AppSyncJournalLoadResult.Success(emptyList())
        }

        override suspend fun publishOwnJournal(payload: AppSyncJournalPayload, expectedFingerprint: String?, formHash: FormHash): AppSyncJournalPublishResult {
            calls += "publish"
            return AppSyncJournalPublishResult.Verified(LoadedAppSyncJournal("1", "fingerprint", payload))
        }

        override suspend fun deleteAllVerifiedSyncData(accountBinding: SyncAccountBinding, formHash: FormHash): AppSyncCloudResetResult {
            calls += "delete"
            return AppSyncCloudResetResult.Verified(1)
        }
    }

    @Test
    fun loadJournalsUsesCacheWhenUnchanged() = runBlocking {
        val h = Harness()
        val encoded = AppSyncJournalEnvelopeCodec().encode(emptyJournalPayload())
        h.files += FileEntry("file-1", "journal-device-1_epoch-1.json", 1000L, encoded)

        val first = h.remote.loadJournals(accountBinding, false)
        assertEquals(1, h.downloadCount)
        assertEquals(1, (first as AppSyncJournalLoadResult.Success).journals.size)

        h.remote.loadJournals(accountBinding, false)
        // updatedAt 未变，不重复下载
        assertEquals(1, h.downloadCount)
    }

    @Test
    fun loadJournalsRedownloadsWhenUpdatedAtChanges() = runBlocking {
        val h = Harness()
        val encoded = AppSyncJournalEnvelopeCodec().encode(emptyJournalPayload())
        h.files += FileEntry("file-1", "journal-device-1_epoch-1.json", 1000L, encoded)

        h.remote.loadJournals(accountBinding, false)
        assertEquals(1, h.downloadCount)

        h.files[0] = h.files[0].copy(updatedAt = 2000L)
        h.remote.loadJournals(accountBinding, false)
        assertEquals(2, h.downloadCount)
    }

    @Test
    fun readerOverrideWriteUpdateAndClearRoundTripThroughPanCloudJournal() = runBlocking {
        val harness = Harness()
        val owner = emptyJournalPayload()
        val entity = SyncEntityId(ImageReaderModeSyncKeys.thread(42, null))
        val credentials = FormHash("test-form-hash")
        var coverage = SyncCausalContext()
        var previousFingerprint: String? = null
        val operations = mutableListOf<SyncOperation>()

        suspend fun publishAndRead(kind: SyncOperationKind, mode: ReadingMode?): SyncOperation {
            val sequence = SyncSequence(operations.size + 1L)
            val operation = SyncOperation(
                operationId = SyncOperation.idFor(owner.deviceId, owner.deviceEpoch, sequence),
                deviceId = owner.deviceId,
                deviceEpoch = owner.deviceEpoch,
                sequence = sequence,
                accountBinding = accountBinding,
                domainId = SyncDomainId("settings"),
                entityId = entity,
                kind = kind,
                fields = mapOf("type" to "string", "value" to mode?.name),
                causalContext = coverage,
                createdAtEpochMillis = sequence.value,
                origin = SyncOperationOrigin.UserAction,
            )
            operations += operation
            coverage = coverage.advance(operation.replicaKey, sequence)
            val payload = owner.copy(
                firstSequence = 1L,
                lastSequence = sequence.value,
                operations = operations.toList(),
                observed = coverage,
                heartbeatAtEpochMillis = sequence.value,
            )
            val result = harness.remote.publishOwnJournal(payload, previousFingerprint, credentials)
            val published = assertIs<AppSyncJournalPublishResult.Verified>(result).journal
            val priorDownloads = harness.downloadCount
            val reader = PanCloudJournalRemote(harness.apiClient, harness.accountRepository)
            val loaded = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(accountBinding, false))
                .journals.single()
            assertEquals(priorDownloads + 1, harness.downloadCount)
            assertEquals(published.remoteId, loaded.remoteId)
            assertEquals(published.fingerprint, loaded.fingerprint)
            assertEquals(payload, loaded.payload)
            previousFingerprint = loaded.fingerprint

            val reduced = OperationReducer().reduce(emptyMap(), loaded.payload.operations)
            assertEquals(emptyList(), reduced.quarantined)
            val state = reduced.entities.values.single()
            assertEquals(entity, state.key.entityId)
            assertEquals(mode?.name, state.fields["value"]?.value)
            if (kind == SyncOperationKind.Delete) {
                assertEquals(operation, state.tombstone)
            } else {
                assertNull(state.tombstone)
            }
            return loaded.payload.operations.last()
        }

        publishAndRead(SyncOperationKind.Put, ReadingMode.SCROLL_CONTINUOUS)
        publishAndRead(SyncOperationKind.Patch, ReadingMode.SINGLE_RTL)
        val clear = publishAndRead(SyncOperationKind.Delete, null)
        assertEquals(mapOf("type" to "string", "value" to null), clear.fields)
        assertEquals(listOf("upload-1", "upload-2"), harness.deletedFiles)
        assertEquals("upload-3", harness.files.single().id)
    }
}
