package me.thenano.yamibo.yamibo_app.repository.appsync.remote

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.littlesurvival.dto.value.FormHash
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.thenano.yamibo.yamibo_app.Database
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.DatabaseSyncDomainMaterializer
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationSyncEngine
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationSyncResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.SqlDelightSyncDomainStateAdapter
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncInstallationState
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncDomainId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncEntityId
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationKind
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperationOrigin
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudAccountRepository
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudApiClient
import me.thenano.yamibo.yamibo_app.repository.settings.AppSettingsRepository
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncOperationStore
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncRecoveryStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PanCloudRecoveryIntegrationTest {
    @Test
    fun legacyLocalSettingAndCoverAreSanitizedBeforePublication() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()

            val result = fixture.sync()

            assertIs<OperationSyncResult.Converged>(result)
            assertTrue(fixture.store.pendingOperations().isEmpty())
            val operations = fixture.publishedOperations()
            val coverOperation = operations.single { it.domainId.value == "reading.thread" }
            assertTrue(fixture.store.causalContext().includes(coverOperation))
            assertEquals(coverOperation.operationId, fixture.resolvedThreadCoverOperationId())
            assertFalse(operations.any { it.fields.values.any { value -> value == "secret-refresh-token" } })
            assertFalse(operations.any { it.fields.values.any { value -> value == "file:///local/cover.jpg" } })
            assertTrue(operations.any { it.fields["threadName"] == "portable-title" })
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { receiverDriver ->
                assertEquals("portable-title", fixture.readFromAnotherDevice(receiverDriver))
            }
        }
    }

    @Test
    fun ambiguousUploadKeepsPendingOperationsUntilRetryIsVerified() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            val originalIds = fixture.store.pendingOperations().map { it.operationId }.toSet()
            fixture.failNextUploadAfterSaving = true

            val first = fixture.sync()

            assertFalse(first is OperationSyncResult.Converged)
            assertTrue(fixture.store.pendingOperations().map { it.operationId }.containsAll(originalIds))
            val retry = fixture.sync()
            assertIs<OperationSyncResult.Converged>(retry)
            assertTrue(fixture.store.pendingOperations().isEmpty())
            val operations = fixture.publishedOperations()
            assertFalse(operations.any { it.fields.values.any { value -> value == "secret-refresh-token" } })
            assertFalse(operations.any { it.fields.values.any { value -> value == "file:///local/cover.jpg" } })
            assertTrue(operations.any { it.fields["threadName"] == "portable-title" })
        }
    }

    @Test
    fun localEditsMadeDuringAnInterruptedRecoveryAreEventuallyUploaded() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            fixture.failNextUploadAfterSaving = true
            assertFalse(fixture.sync() is OperationSyncResult.Converged)
            fixture.addPortableSetting("new-local-edit")
            repeat(3) { if (fixture.store.pendingOperations().isNotEmpty()) fixture.sync() }
            assertTrue(fixture.store.pendingOperations().isEmpty())
            assertTrue(fixture.publishedOperations().any { it.fields["value"] == "new-local-edit" })
        }
    }

    @Test
    fun publishedLegacyCoverGetsCausallyNewerCleanup() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            val original = fixture.publishLegacyOperations()
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            val cleanup = fixture.publishedOperations().single {
                it.domainId.value == "reading.thread" && it.kind == SyncOperationKind.Patch
            }
            assertEquals(null, cleanup.fields["threadCover"])
            assertTrue(cleanup.causalContext.includes(original.single { it.domainId.value == "reading.thread" }))
        }
    }

    @Test
    fun checkpointCoveredLegacyOperationsProduceCompensatingCleanup() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            val original = fixture.publishCheckpointCoveringLegacyOperations()
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            val cleanup = fixture.publishedOperations().single {
                it.domainId.value == "reading.thread" && it.kind == SyncOperationKind.Patch
            }
            assertTrue(cleanup.causalContext.includes(original.single { it.domainId.value == "reading.thread" }))
        }
    }

    @Test
    fun recoveryWithOnlyDeviceLocalValuesAllowsFutureEditsToSync() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addPortableSetting("first")
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            fixture.addDeviceLocalSetting()
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            fixture.addPortableSetting("later")
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            assertTrue(fixture.store.pendingOperations().isEmpty())
            assertTrue(fixture.publishedOperations().any { it.fields["value"] == "later" })
        }
    }

    @Test
    fun missingIndexedJournalBlocksLegacyRecoveryButNormalPublicationCanRepairIt() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addDeviceLocalSetting()
            fixture.addMissingIndexForOwnReplica()
            val pending = fixture.store.pendingOperations()
            assertIs<OperationSyncResult.RetryScheduled>(fixture.sync())
            assertEquals(pending, fixture.store.pendingOperations())
        }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addPortableSetting("normal")
            fixture.addMissingIndexForOwnReplica()
            assertIs<OperationSyncResult.Converged>(fixture.sync())
            assertTrue(fixture.store.pendingOperations().isEmpty())
        }
    }

    @Test
    fun invalidRemoteJournalDoesNotSupersedePendingOperations() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            val original = fixture.store.pendingOperations()
            fixture.files["bad"] = FileEntry("journal-invalid.json", "not-json", 1)

            assertFalse(fixture.sync() is OperationSyncResult.Converged)
            assertEquals(original, fixture.store.pendingOperations())
            assertEquals("not-json", fixture.files.getValue("bad").content)
        }
    }

    @Test
    fun failedRemoteDownloadDoesNotSupersedePendingOperations() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val fixture = Fixture(driver)
            fixture.addLegacyOperations()
            val original = fixture.store.pendingOperations()
            fixture.files["unavailable"] = FileEntry("journal-unavailable.json", "unavailable", 1)
            fixture.failedDownloads += "unavailable"

            assertFalse(fixture.sync() is OperationSyncResult.Converged)
            assertEquals(original, fixture.store.pendingOperations())
            assertTrue("unavailable" in fixture.files)
        }
    }

    private data class FileEntry(val name: String, val content: String, val updatedAt: Long)

    private class Fixture(driver: JdbcSqliteDriver) {
        private val binding = SyncAccountBinding("account-1")
        private val settings = MemorySettings()
        private val db = Database(driver).also { Database.Schema.create(driver) }
        val store = SqlDelightAppSyncOperationStore(db).apply {
            initialize("recovery-test")
            bindAccount(binding, AppSyncInstallationState.Active)
        }
        val files = linkedMapOf<String, FileEntry>()
        val failedDownloads = mutableSetOf<String>()
        var failNextUploadAfterSaving = false
        private var nextId = 0
        private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        private val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/files" && request.method == HttpMethod.Get -> {
                    val entries = files.entries.joinToString(",") { (id, file) ->
                        """{"id":"$id","name":"${file.name}","type":"file","size":1,"is_chunks":false,"updated_at":${file.updatedAt}}"""
                    }
                    respond("""{"success":true,"data":[$entries]}""", HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/files/upload" && request.method == HttpMethod.Post -> {
                    val boundary = requireNotNull(request.body.contentType?.parameter("boundary"))
                    val parts = request.body.toByteArray().decodeToString().split("--$boundary")
                    val part = parts.single { it.contains("name=\"file\"") }
                    val name = part.substringAfter("filename=\"").substringBefore('"')
                    val content = part.substringAfter("\r\n\r\n").removeSuffix("\r\n")
                    check(files.values.none { it.name == name })
                    val id = "upload-${++nextId}"
                    files[id] = FileEntry(name, content, nextId.toLong() + 10)
                    if (failNextUploadAfterSaving) {
                        failNextUploadAfterSaving = false
                        respond("""{"success":false}""", HttpStatusCode.InternalServerError, jsonHeaders)
                    } else {
                        respond("""{"success":true,"data":{"file_id":"$id","name":"$name","size":${content.length}}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
                path.startsWith("/api/files/") && path.endsWith("/download") && request.method == HttpMethod.Get -> {
                    val id = path.removePrefix("/api/files/").removeSuffix("/download")
                    if (id in failedDownloads) respond("failure", HttpStatusCode.InternalServerError)
                    else respond(files.getValue(id).content.encodeToByteArray(), HttpStatusCode.OK)
                }
                path.startsWith("/api/files/") && path.endsWith("/rename") && request.method == HttpMethod.Put -> {
                    val id = path.removePrefix("/api/files/").removeSuffix("/rename")
                    val name = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("name").jsonPrimitive.content
                    check(files.none { (otherId, file) -> otherId != id && file.name == name })
                    files[id] = files.getValue(id).copy(name = name)
                    respond("""{"success":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                path.startsWith("/api/files/") && request.method == HttpMethod.Delete -> {
                    files.remove(path.removePrefix("/api/files/"))
                    respond("""{"success":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("""{"success":false}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        })
        private val api = PanCloudApiClient(http, baseUrl = "https://pan.test/api").also { it.accessToken = "test" }
        private val appSettings = AppSettingsRepository(settings).also { it.panCloudFolderId.setValue("folder-1") }
        private val remote = PanCloudJournalRemote(api, PanCloudAccountRepository(api, appSettings), recoveryStore = SqlDelightAppSyncRecoveryStore(db))
        private val state = SqlDelightSyncDomainStateAdapter(db, DatabaseSyncDomainMaterializer(db, settings), nowMillis = { 100L })
        private val engine = OperationSyncEngine(store, remote, state, nowMillis = { 100L }, ownerId = { "test" }, maxAttempts = 1)

        suspend fun readFromAnotherDevice(driver: JdbcSqliteDriver): String? {
            val receiverDb = Database(driver).also { Database.Schema.create(driver) }
            val receiverStore = SqlDelightAppSyncOperationStore(receiverDb).apply {
                initialize("receiver-db")
                bindAccount(binding, AppSyncInstallationState.Active)
            }
            val receiverState = SqlDelightSyncDomainStateAdapter(
                receiverDb, DatabaseSyncDomainMaterializer(receiverDb, MemorySettings()), nowMillis = { 100L },
            )
            val result = OperationSyncEngine(receiverStore, remote, receiverState, nowMillis = { 100L },
                ownerId = { "receiver" }).synchronize(binding, FormHash("test-form-hash"))
            assertIs<OperationSyncResult.Converged>(result)
            assertEquals(1, result.appliedRemoteCount, "Receiver sync result $result")
            return receiverDb.readingHistoryQueries.getAll().executeAsList().single().threadName
        }

        fun resolvedThreadCoverOperationId() = state.currentState().values.single {
            it.key.domainId.value == "reading.thread"
        }.fields.getValue("threadCover").operation.operationId

        fun publishCheckpointCoveringLegacyOperations(): List<me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation> {
            val operations = store.pendingOperations()
            val last = operations.last()
            val codec = AppSyncCheckpointEnvelopeCodec()
            val payload = codec.createPayload(
                checkpointId = "covered", accountBinding = binding,
                coverage = store.causalContext().advance(last.replicaKey, last.sequence),
                snapshot = me.thenano.yamibo.yamibo_app.repository.backup.YamiboBackupFile(appVersionCode = 1, createdAt = 1),
                tombstones = emptyList(), createdAtEpochMillis = 100L,
            )
            files["checkpoint"] = FileEntry("checkpoint-covered.json", codec.encode(payload), 1)
            return operations
        }

        fun publishLegacyOperations(): List<me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncOperation> {
            val operations = store.pendingOperations()
            val installation = requireNotNull(store.installation())
            val payload = AppSyncJournalPayload(
                accountBinding = binding, deviceId = installation.deviceId, deviceEpoch = installation.deviceEpoch,
                writerNonce = installation.writerNonce, firstSequence = operations.first().sequence.value,
                lastSequence = operations.last().sequence.value, operations = operations,
                observed = store.causalContext().advance(operations.last().replicaKey, operations.last().sequence),
                heartbeatAtEpochMillis = 100L,
            )
            val name = "journal-" + me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncReplicaKey(payload.deviceId, payload.deviceEpoch).stableKey.replace(":", "_") + ".json"
            files["legacy"] = FileEntry(name, AppSyncJournalEnvelopeCodec().encode(payload), 1)
            return operations
        }

        fun publishedOperations() = files.values.filter { it.name.startsWith("journal-") }.flatMap { file ->
            val valid = assertIs<AppSyncJournalValidation.Valid>(AppSyncJournalEnvelopeCodec().validate(file.content))
            valid.envelope.payload.operations
        }

        fun addLegacyOperations() {
            append("settings", "appsettings.pancloudrefreshtoken", mapOf("type" to "string", "value" to "secret-refresh-token"))
            append("reading.thread", "42|Novel|0|Direct", mapOf(
                "threadId" to "42", "threadType" to "Novel", "threadName" to "portable-title",
                "threadCover" to "file:///local/cover.jpg", "authorId" to "0", "page" to "1",
                "postId" to "1", "postTitle" to "Chapter", "anchorPostId" to "1",
                "historyOrigin" to "Direct", "lastVisitTime" to "10", "lastUpdatedTime" to "10",
            ))
        }

        fun addMissingIndexForOwnReplica() {
            val installation = requireNotNull(store.installation())
            val replica = me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncReplicaKey(
                installation.deviceId, installation.deviceEpoch,
            )
            val index = AppSyncIndexPayload(binding, journals = listOf(
                AppSyncIndexJournalReference(replica.stableKey, 1, null),
            ), updatedAtEpochMillis = 1)
            files["index"] = FileEntry("index.json", AppSyncIndexEnvelopeCodec().encode(index), 1)
        }

        fun addDeviceLocalSetting() {
            append("settings", "appsettings.pancloudrefreshtoken", mapOf("type" to "string", "value" to "local-only"))
        }

        fun addPortableSetting(value: String) {
            append("settings", "appsettings.theme", mapOf("type" to "string", "value" to value))
        }

        private fun append(domain: String, entity: String, fields: Map<String, String?>) {
            store.appendLocalOperation(binding, SyncDomainId(domain), SyncEntityId(entity), 1,
                SyncOperationKind.Put, fields, store.causalContext(), 100L,
                SyncOperationOrigin.UserAction, null) { operation -> state.recordLocal(operation) }
        }

        suspend fun sync() = engine.synchronize(binding, FormHash("test-form-hash"))
    }

    private class MemorySettings : SettingsStore {
        private val values = mutableMapOf<String, String>()
        override fun getInt(key: String, defaultValue: Int) = values[key]?.toIntOrNull() ?: defaultValue
        override fun putInt(key: String, value: Int) { values[key] = value.toString() }
        override fun getFloat(key: String, defaultValue: Float) = values[key]?.toFloatOrNull() ?: defaultValue
        override fun putFloat(key: String, value: Float) { values[key] = value.toString() }
        override fun getString(key: String, defaultValue: String) = values[key] ?: defaultValue
        override fun putString(key: String, value: String) { values[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean) = values[key]?.toBooleanStrictOrNull() ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { values[key] = value.toString() }
        override fun remove(key: String) { values.remove(key) }
        override fun hasKey(key: String) = key in values
    }
}
