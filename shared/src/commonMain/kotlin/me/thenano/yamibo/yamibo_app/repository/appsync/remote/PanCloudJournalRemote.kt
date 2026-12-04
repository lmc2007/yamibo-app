package me.thenano.yamibo.yamibo_app.repository.appsync.remote

import io.github.littlesurvival.dto.value.FormHash
import kotlinx.coroutines.CancellationException
import me.thenano.yamibo.yamibo_app.repository.appsync.domain.stableAppSyncFingerprint
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncLegacyRecoveryRemote
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncLegacyRecoveryResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncLegacyOperationClassification
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncLegacyRemoteEvidence
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncLegacyRecoveryPlanner
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncRecoveryOperationStager
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncRecoveryPhase
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncRecoveryMode
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncCausalContext
import me.thenano.yamibo.yamibo_app.store.appsync.SqlDelightAppSyncRecoveryStore
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncCheckpointPublishResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncCheckpointRetentionResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalLoadResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalPublishResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalRemote
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalRetirementRemoteResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.LoadedAppSyncCheckpoint
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.LoadedAppSyncJournal
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncJournalRetirementIntent
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncAccountBinding
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.SyncReplicaKey
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudAccountRepository
import me.thenano.yamibo.yamibo_app.repository.pancloud.PanCloudApiClient
import me.thenano.yamibo.yamibo_app.util.time.currentTimeMillis

/**
 * 网盘实现 [AppSyncJournalRemote]：把 AppSync 的 Index / Journal / Checkpoint 映射为
 * 网盘 `yamibo` 文件夹内的文件，复用 AppSync 引擎层的多设备增量合并。
 *
 * - Index   → `index.json`
 * - Journal → `journal-<replicaKey>.json`（single-writer，每设备只写自己的文件）
 * - Checkpoint → `checkpoint-<id>.json`
 *
 * 论坛 Blog 的 `formHash` 参数在此忽略；文件内容即对应 codec 的 `encode(...)` 输出。
 */
internal class PanCloudJournalRemote(
    private val apiClient: PanCloudApiClient,
    private val accountRepository: PanCloudAccountRepository,
    private val journalCodec: AppSyncJournalEnvelopeCodec = AppSyncJournalEnvelopeCodec(),
    private val indexCodec: AppSyncIndexEnvelopeCodec = AppSyncIndexEnvelopeCodec(),
    private val checkpointCodec: AppSyncCheckpointEnvelopeCodec = AppSyncCheckpointEnvelopeCodec(),
    private val nowMillis: () -> Long = ::currentTimeMillis,
    private val recoveryStore: SqlDelightAppSyncRecoveryStore? = null,
) : AppSyncLegacyRecoveryRemote {

    private data class CachedJournal(
        val updatedAt: Long?,
        val loaded: LoadedAppSyncJournal,
    )

    private data class CachedCheckpoint(
        val updatedAt: Long?,
        val loaded: LoadedAppSyncCheckpoint,
    )

    private data class CachedIndex(
        val updatedAt: Long?,
        val payload: AppSyncIndexPayload,
        val fileId: String,
    )

    private val journalCache = mutableMapOf<String, CachedJournal>()
    private val checkpointCache = mutableMapOf<String, CachedCheckpoint>()
    private var indexCache: CachedIndex? = null

    override suspend fun loadJournals(
        accountBinding: SyncAccountBinding,
        forceDiscovery: Boolean,
    ): AppSyncJournalLoadResult {
        val parentId = folderId()
            ?: return AppSyncJournalLoadResult.RetryableFailure("PanCloud folder is unavailable")
        return try {
            val files = apiClient.listFiles(parentId = parentId)
            val relevant = files.filter { it.name == INDEX_FILE || isJournalFile(it.name) || isCheckpointFile(it.name) }
            if (relevant.groupBy { it.name }.any { it.value.size > 1 }) {
                return AppSyncJournalLoadResult.RetryableFailure("Duplicate PanCloud sync files require reconciliation")
            }
            val journals = mutableListOf<LoadedAppSyncJournal>()
            val checkpoints = mutableListOf<LoadedAppSyncCheckpoint>()
            var indexedReplicaKeys = emptySet<String>()
            for (file in relevant) {
                when {
                    file.name == INDEX_FILE -> {
                        val cached = indexCache
                        if (!forceDiscovery && cached != null && file.updatedAt != null && cached.updatedAt == file.updatedAt && cached.fileId == file.id) {
                            indexedReplicaKeys = cached.payload.journals.map { it.replicaKey }.toSet()
                        } else {
                            val result = indexCodec.validate(apiClient.downloadFile(file.id).decodeToString())
                            if (result !is AppSyncIndexValidation.Valid) {
                                indexCache = null
                                return AppSyncJournalLoadResult.RetryableFailure("PanCloud index could not be validated")
                            }
                            indexedReplicaKeys = result.envelope.payload.journals.map { it.replicaKey }.toSet()
                            indexCache = CachedIndex(file.updatedAt, result.envelope.payload, file.id)
                        }
                    }
                    isJournalFile(file.name) -> {
                        val cached = journalCache[file.name]
                        val loaded = if (!forceDiscovery && cached != null && file.updatedAt != null &&
                            cached.updatedAt == file.updatedAt && cached.loaded.remoteId == file.id) {
                            cached.loaded
                        } else {
                            val result = journalCodec.validate(apiClient.downloadFile(file.id).decodeToString())
                            if (result !is AppSyncJournalValidation.Valid) {
                                journalCache.remove(file.name)
                                return AppSyncJournalLoadResult.RetryableFailure("PanCloud journal could not be validated")
                            }
                            LoadedAppSyncJournal(file.id, result.envelope.fingerprint, result.envelope.payload)
                                .also { journalCache[file.name] = CachedJournal(file.updatedAt, it) }
                        }
                        if (loaded.payload.accountBinding != accountBinding || journalFileName(loaded.payload) != file.name) {
                            return AppSyncJournalLoadResult.RetryableFailure("PanCloud journal identity does not match")
                        }
                        journals += loaded
                    }
                    else -> {
                        val cached = checkpointCache[file.name]
                        val loaded = if (!forceDiscovery && cached != null && file.updatedAt != null &&
                            cached.updatedAt == file.updatedAt && cached.loaded.remoteId == file.id) {
                            cached.loaded
                        } else {
                            val result = checkpointCodec.validate(apiClient.downloadFile(file.id).decodeToString())
                            if (result !is AppSyncCheckpointValidation.Valid) {
                                checkpointCache.remove(file.name)
                                return AppSyncJournalLoadResult.RetryableFailure("PanCloud checkpoint could not be validated")
                            }
                            LoadedAppSyncCheckpoint(file.id, result.envelope)
                                .also { checkpointCache[file.name] = CachedCheckpoint(file.updatedAt, it) }
                        }
                        if (loaded.envelope.payload.accountBinding != accountBinding) {
                            return AppSyncJournalLoadResult.RetryableFailure("PanCloud checkpoint identity does not match")
                        }
                        checkpoints += loaded
                    }
                }
            }
            if (relevant.none { it.name == INDEX_FILE }) indexCache = null
            journalCache.keys.retainAll(relevant.filter { isJournalFile(it.name) }.mapTo(hashSetOf()) { it.name })
            checkpointCache.keys.retainAll(relevant.filter { isCheckpointFile(it.name) }.mapTo(hashSetOf()) { it.name })
            val session = recoveryStore?.recoverySession(accountBinding)
            val visibleJournals = if (session != null && session.replacementFingerprint.startsWith(PAN_CLOUD_RECOVERY_PREFIX) &&
                session.phase != AppSyncRecoveryPhase.Completed) {
                journals.filterNot { it.payload.deviceId == session.targetDeviceId && it.payload.deviceEpoch == session.targetDeviceEpoch }
            } else journals
            AppSyncJournalLoadResult.Success(visibleJournals, checkpoints, indexedReplicaKeys)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppSyncJournalLoadResult.RetryableFailure("PanCloud discovery failed: ${error.message ?: error::class.simpleName}")
        }
    }

    override suspend fun recoverLegacyOperations(
        classifications: List<AppSyncLegacyOperationClassification>,
        observed: SyncCausalContext,
        checkpointAcknowledgements: List<AppSyncCheckpointAcknowledgement>,
        activeJournals: List<LoadedAppSyncJournal>,
        formHash: FormHash,
    ): AppSyncLegacyRecoveryResult {
        val store = recoveryStore ?: return AppSyncLegacyRecoveryResult.NeedsAttention("Durable recovery storage is unavailable")
        if (classifications.isEmpty()) return AppSyncLegacyRecoveryResult.Verified(0, 0, 0, 0)
        val binding = classifications.first().operation.accountBinding
        if (classifications.any { it.operation.accountBinding != binding }) {
            return AppSyncLegacyRecoveryResult.NeedsAttention("Recovery cannot span accounts")
        }
        val existing = store.recoverySession(binding)?.takeUnless { it.phase == AppSyncRecoveryPhase.Completed }
        if (existing != null && (existing.mode != AppSyncRecoveryMode.LegacyShadow ||
                !existing.replacementFingerprint.startsWith(PAN_CLOUD_RECOVERY_PREFIX) ||
                existing.phase == AppSyncRecoveryPhase.NeedsAttention)) {
            return AppSyncLegacyRecoveryResult.NeedsAttention("Existing recovery session requires attention")
        }
        val selected = if (existing == null) classifications else {
            val sources = classifications.filter { it.operation.operationId.value in existing.sourceOperationIds }
            if (sources.size != existing.sourceOperationIds.size) {
                return AppSyncLegacyRecoveryResult.NeedsAttention("Recovery source operations are missing")
            }
            sources.map { classified ->
                classified.copy(evidence = if (classified.operation.operationId.value in existing.acknowledgedSourceOperationIds)
                    AppSyncLegacyRemoteEvidence.VerifiedPresent else AppSyncLegacyRemoteEvidence.VerifiedAbsent)
            }
        }
        val plan = AppSyncLegacyRecoveryPlanner().plan(selected)
        if (plan.unknownOperationIds.isNotEmpty()) return AppSyncLegacyRecoveryResult.Retryable("Recovery evidence is incomplete")
        val sourceIds = selected.mapTo(linkedSetOf()) { it.operation.operationId.value }
        val fingerprint = existing?.replacementFingerprint ?: PAN_CLOUD_RECOVERY_PREFIX + stableAppSyncFingerprint(
            selected.sortedBy { it.operation.operationId.value }.joinToString("|") { it.toString() },
        )
        var session = store.createOrResume(binding, sourceIds, fingerprint, nowMillis(),
            plan.verifiedPresentSourceIds.mapTo(linkedSetOf()) { it.value })
        plan.needsAttention.firstOrNull()?.let { blocker ->
            if (session.phase == AppSyncRecoveryPhase.Classifying) {
                store.transition(session.sessionId, session.phase, AppSyncRecoveryPhase.NeedsAttention, nowMillis(),
                    lastErrorCategory = "ENTITY_SIZE_POLICY", blockingDomain = blocker.domain,
                    redactedBlockingEntity = blocker.redactedEntityId)
            }
            return AppSyncLegacyRecoveryResult.NeedsAttention("${blocker.domain} entity exceeds ${blocker.limitBytes} encoded bytes")
        }
        if (plan.replacements.isEmpty()) {
            store.completePanCloudRecoveryWithoutPublication(session.sessionId, nowMillis())
            return AppSyncLegacyRecoveryResult.Verified(sourceIds.size, plan.verifiedPresentSourceIds.size, 0,
                selected.count { it.requiresRecovery })
        }
        if (session.phase == AppSyncRecoveryPhase.Classifying || session.phase == AppSyncRecoveryPhase.Staging) {
            AppSyncRecoveryOperationStager(store).stage(session.sessionId, plan)
            session = requireNotNull(store.session(session.sessionId))
        }
        if (session.phase != AppSyncRecoveryPhase.PublishingSegments) {
            return AppSyncLegacyRecoveryResult.NeedsAttention("Recovery session is incompatible with PanCloud")
        }
        val operations = store.shadowOperations(session.sessionId)
        if (operations.isEmpty()) return AppSyncLegacyRecoveryResult.NeedsAttention("Recovery staging is empty")
        val replica = SyncReplicaKey(session.targetDeviceId, session.targetDeviceEpoch)
        val causal = operations.fold(SyncCausalContext()) { context, operation -> context.merge(operation.causalContext) }
            .advance(replica, operations.last().sequence)
        val payload = AppSyncJournalPayload(
            accountBinding = binding, deviceId = session.targetDeviceId, deviceEpoch = session.targetDeviceEpoch,
            writerNonce = session.targetWriterNonce, firstSequence = operations.first().sequence.value,
            lastSequence = operations.last().sequence.value, operations = operations, observed = causal,
            checkpointAcknowledgements = emptyList(), heartbeatAtEpochMillis = session.createdAtEpochMillis,
            protocolReadVersion = AppSyncProtocolCapabilities.READER_VERSION,
            protocolWriteVersion = AppSyncProtocolCapabilities.READER_FIRST_WRITE_VERSION,
            publishedThroughSequence = operations.last().sequence.value,
        )
        val encoded = journalCodec.encode(payload)
        val expected = (journalCodec.validate(encoded) as AppSyncJournalValidation.Valid).envelope.fingerprint
        val parentId = folderId() ?: return AppSyncLegacyRecoveryResult.Retryable("PanCloud folder is unavailable")
        val filename = journalFileName(payload)
        try {
            var matches = apiClient.listFiles(parentId = parentId).filter { it.name == filename }
            if (matches.size > 1) return AppSyncLegacyRecoveryResult.NeedsAttention("Duplicate recovery journals require reconciliation")
            if (matches.isEmpty()) {
                try {
                    apiClient.uploadFile(encoded.encodeToByteArray(), filename, MIME_TYPE, parentId)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    return AppSyncLegacyRecoveryResult.Retryable("Recovery upload outcome is unknown: ${error.message}")
                }
                matches = apiClient.listFiles(parentId = parentId).filter { it.name == filename }
            }
            val entry = matches.singleOrNull() ?: return AppSyncLegacyRecoveryResult.Retryable("Recovery journal is not yet visible")
            val validated = journalCodec.validate(apiClient.downloadFile(entry.id).decodeToString())
            if (validated !is AppSyncJournalValidation.Valid || validated.envelope.fingerprint != expected) {
                return AppSyncLegacyRecoveryResult.NeedsAttention("Recovery journal readback does not match staged operations")
            }
            store.activateVerifiedPanCloudRecovery(session.sessionId, nowMillis())
            journalCache.remove(filename)
            return AppSyncLegacyRecoveryResult.Verified(sourceIds.size, plan.verifiedPresentSourceIds.size,
                operations.size, selected.count { it.requiresRecovery })
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return AppSyncLegacyRecoveryResult.Retryable("Recovery verification failed: ${error.message ?: error::class.simpleName}")
        }
    }

    @Suppress("UNUSED_PARAMETER")
    override suspend fun publishOwnJournal(
        payload: AppSyncJournalPayload,
        expectedFingerprint: String?,
        formHash: FormHash,
    ): AppSyncJournalPublishResult {
        val parentId = folderId()
            ?: return AppSyncJournalPublishResult.TerminalFailure("網盤資料夾尚未綁定")
        val fileName = journalFileName(payload)

        val existing = try {
            apiClient.listFiles(parentId = parentId).firstOrNull { it.name == fileName }
        } catch (error: Throwable) {
            return AppSyncJournalPublishResult.Unknown(
                "網盤 list 失敗：${error.message ?: error::class.simpleName}",
            )
        }
        if (existing != null) {
            val existingText = downloadText(existing.id)
            if (existingText == null) {
                return AppSyncJournalPublishResult.Unknown("網盤下載既有 journal 失敗，未覆蓋")
            }
            when (val validation = journalCodec.validate(existingText)) {
                is AppSyncJournalValidation.Valid -> {
                    if (validation.envelope.payload.writerNonce != payload.writerNonce) {
                        return AppSyncJournalPublishResult.Conflict(
                            "Journal writer nonce belongs to another installation",
                        )
                    }
                    if (expectedFingerprint != null &&
                        validation.envelope.fingerprint != expectedFingerprint
                    ) {
                        return AppSyncJournalPublishResult.Conflict(
                            "Journal changed after the caller's verified load",
                        )
                    }
                }
                is AppSyncJournalValidation.Invalid ->
                    return AppSyncJournalPublishResult.TerminalFailure(
                        "既有 journal 檔案損壞，拒絕覆蓋：${validation.reason}",
                    )
            }
        }

        val encoded = journalCodec.encode(payload)
        val envelope = (journalCodec.validate(encoded) as AppSyncJournalValidation.Valid).envelope
        return try {
            if (existing != null) apiClient.deleteFile(existing.id)
            val uploaded = apiClient.uploadFile(
                bytes = encoded.encodeToByteArray(),
                name = fileName,
                mimeType = MIME_TYPE,
                parentId = parentId,
            )
            val journal = LoadedAppSyncJournal(
                remoteId = uploaded.fileId,
                fingerprint = envelope.fingerprint,
                payload = payload,
            )
            journalCache[fileName] = CachedJournal(nowMillis(), journal)
            AppSyncJournalPublishResult.Verified(journal)
        } catch (error: Throwable) {
            AppSyncJournalPublishResult.Unknown(
                "網盤上傳 journal 失敗：${error.message ?: error::class.simpleName}",
            )
        }
    }

    @Suppress("UNUSED_PARAMETER")
    override suspend fun publishCheckpoint(
        payload: AppSyncCheckpointPayload,
        formHash: FormHash,
    ): AppSyncCheckpointPublishResult {
        val parentId = folderId()
            ?: return AppSyncCheckpointPublishResult.TerminalFailure("網盤資料夾尚未綁定")
        val fileName = checkpointFileName(payload.checkpointId)
        val encoded = checkpointCodec.encode(payload)
        val envelope = (checkpointCodec.validate(encoded) as AppSyncCheckpointValidation.Valid).envelope
        return try {
            val uploaded = apiClient.uploadFile(
                bytes = encoded.encodeToByteArray(),
                name = fileName,
                mimeType = MIME_TYPE,
                parentId = parentId,
            )
            val loaded = LoadedAppSyncCheckpoint(uploaded.fileId, envelope)
            checkpointCache[fileName] = CachedCheckpoint(nowMillis(), loaded)
            AppSyncCheckpointPublishResult.Verified(loaded)
        } catch (error: Throwable) {
            AppSyncCheckpointPublishResult.Unknown(
                "網盤上傳 checkpoint 失敗：${error.message ?: error::class.simpleName}",
            )
        }
    }

    @Suppress("UNUSED_PARAMETER")
    override suspend fun enforceCheckpointRetention(
        accountBinding: SyncAccountBinding,
        formHash: FormHash,
        maximumCheckpoints: Int,
        pinnedCheckpointIds: Set<String>,
    ): AppSyncCheckpointRetentionResult {
        if (maximumCheckpoints <= 0) {
            return AppSyncCheckpointRetentionResult.TerminalFailure(
                "Checkpoint retention limit must be positive",
            )
        }
        val parentId = folderId()
            ?: return AppSyncCheckpointRetentionResult.NotNeeded
        val files = try {
            apiClient.listFiles(parentId = parentId).filter { isCheckpointFile(it.name) }
        } catch (error: Throwable) {
            return AppSyncCheckpointRetentionResult.RetryableFailure(
                "網盤 list 失敗：${error.message ?: error::class.simpleName}",
            )
        }
        if (files.size <= maximumCheckpoints && pinnedCheckpointIds.isEmpty()) {
            return AppSyncCheckpointRetentionResult.NotNeeded
        }
        val sorted = files.sortedByDescending { it.updatedAt ?: 0L }
        val pinned = sorted.filter { checkpointIdOf(it.name) in pinnedCheckpointIds }
        val retained = (
            pinned + sorted
                .filterNot { checkpointIdOf(it.name) in pinnedCheckpointIds }
                .take(maximumCheckpoints)
            ).distinctBy { it.id }
        val retainedIds = retained.mapTo(hashSetOf()) { it.id }
        val toDelete = files.filterNot { it.id in retainedIds }

        var deleted = 0
        for (file in toDelete) {
            runCatching { apiClient.deleteFile(file.id) }
                .onSuccess {
                    deleted += 1
                    checkpointCache.remove(file.name)
                }
                .onFailure { return AppSyncCheckpointRetentionResult.RetryableFailure(it.message ?: "delete failed") }
        }

        val retainedCheckpointIds = retained.mapTo(linkedSetOf()) { checkpointIdOf(it.name) }
        return if (retained.size > maximumCheckpoints) {
            AppSyncCheckpointRetentionResult.StoragePressure(
                reason = "退休復原基準已固定；暫時保留 ${retained.size} 個 checkpoint",
                retainedCheckpointIds = retainedCheckpointIds,
                deletedBlogCount = deleted,
            )
        } else {
            AppSyncCheckpointRetentionResult.Verified(
                retainedCheckpointIds = retainedCheckpointIds,
                deletedBlogCount = deleted,
            )
        }
    }

    override suspend fun publishRetirementIndex(
        intent: AppSyncJournalRetirementIntent,
        formHash: FormHash,
    ): AppSyncJournalRetirementRemoteResult {
        val current = readIndex()
            ?: return AppSyncJournalRetirementRemoteResult.RetryableFailure(
                "尚未取得可驗證的同步 index",
            )
        val retirement = AppSyncIndexRetirementReference(
            replicaKey = intent.replicaKey,
            blogId = intent.sourceBlogId.toInt(),
            fingerprint = intent.fingerprint,
            publishedThroughSequence = intent.publishedThroughSequence,
            checkpointId = intent.checkpointId,
        )
        val payload = current.copy(
            journals = current.journals.filterNot { it.replicaKey == intent.replicaKey },
            retirements = current.retirements
                .filterNot { it.replicaKey == intent.replicaKey } + retirement,
            updatedAtEpochMillis = nowMillis(),
        )
        val write = writeIndex(payload)
        if (write.isFailure) {
            return AppSyncJournalRetirementRemoteResult.RetryableFailure(
                write.exceptionOrNull()?.message ?: "index write failed",
            )
        }
        val reloaded = readIndex()
        if (reloaded != null &&
            reloaded.retirements.any { it == retirement } &&
            reloaded.journals.none { it.replicaKey == intent.replicaKey }
        ) {
            return AppSyncJournalRetirementRemoteResult.Verified
        }
        return AppSyncJournalRetirementRemoteResult.RetryableFailure(
            "index retirement metadata reload verification failed",
        )
    }

    override suspend fun deleteRetiredJournal(
        intent: AppSyncJournalRetirementIntent,
        formHash: FormHash,
    ): AppSyncJournalRetirementRemoteResult {
        val parentId = folderId()
            ?: return AppSyncJournalRetirementRemoteResult.RetryableFailure("網盤資料夾尚未綁定")
        val fileName = JOURNAL_PREFIX + sanitize(intent.replicaKey) + FILE_SUFFIX
        val files = try {
            apiClient.listFiles(parentId = parentId)
        } catch (error: Throwable) {
            return AppSyncJournalRetirementRemoteResult.RetryableFailure(
                error.message ?: "list failed",
            )
        }
        val entry = files.firstOrNull { it.name == fileName }
            ?: return AppSyncJournalRetirementRemoteResult.Verified

        downloadText(entry.id)?.let { text ->
            when (val result = journalCodec.validate(text)) {
                is AppSyncJournalValidation.Valid -> {
                    if (result.envelope.fingerprint != intent.fingerprint ||
                        result.envelope.payload.resolvedPublishedThroughSequence() !=
                        intent.publishedThroughSequence
                    ) {
                        return AppSyncJournalRetirementRemoteResult.TerminalFailure(
                            "Journal changed after retirement proof",
                        )
                    }
                }
                is AppSyncJournalValidation.Invalid ->
                    return AppSyncJournalRetirementRemoteResult.TerminalFailure(
                        "Journal 損壞，無法驗證退休",
                    )
            }
        }
        return try {
            apiClient.deleteFile(entry.id)
            journalCache.remove(fileName)
            AppSyncJournalRetirementRemoteResult.Verified
        } catch (error: Throwable) {
            AppSyncJournalRetirementRemoteResult.RetryableFailure(error.message ?: "delete failed")
        }
    }

    private suspend fun folderId(): String? =
        accountRepository.ensureFolderBound().getOrNull()

    private suspend fun downloadText(fileId: String): String? =
        runCatching { apiClient.downloadFile(fileId).decodeToString() }.getOrNull()

    private suspend fun readIndex(): AppSyncIndexPayload? {
        val parentId = folderId() ?: return null
        val files = try {
            apiClient.listFiles(parentId = parentId)
        } catch (_: Throwable) {
            return null
        }
        val entry = files.firstOrNull { it.name == INDEX_FILE } ?: return null
        val text = downloadText(entry.id) ?: return null
        return when (val result = indexCodec.validate(text)) {
            is AppSyncIndexValidation.Valid -> result.envelope.payload
            is AppSyncIndexValidation.Invalid -> null
        }
    }

    private suspend fun writeIndex(payload: AppSyncIndexPayload): Result<Unit> {
        val parentId = folderId()
            ?: return Result.failure(IllegalStateException("網盤資料夾尚未綁定"))
        return runCatching {
            val encoded = indexCodec.encode(payload)
            val files = apiClient.listFiles(parentId = parentId)
            files.firstOrNull { it.name == INDEX_FILE }?.let { apiClient.deleteFile(it.id) }
            apiClient.uploadFile(encoded.encodeToByteArray(), INDEX_FILE, MIME_TYPE, parentId)
        }
    }

    private fun journalFileName(payload: AppSyncJournalPayload): String =
        JOURNAL_PREFIX + sanitize(
            SyncReplicaKey(payload.deviceId, payload.deviceEpoch).stableKey,
        ) + FILE_SUFFIX

    private fun checkpointFileName(checkpointId: String): String =
        CHECKPOINT_PREFIX + sanitize(checkpointId) + FILE_SUFFIX

    private fun isJournalFile(name: String): Boolean =
        name.startsWith(JOURNAL_PREFIX) && name.endsWith(FILE_SUFFIX)

    private fun isCheckpointFile(name: String): Boolean =
        name.startsWith(CHECKPOINT_PREFIX) && name.endsWith(FILE_SUFFIX)

    private fun checkpointIdOf(fileName: String): String =
        fileName.removePrefix(CHECKPOINT_PREFIX).removeSuffix(FILE_SUFFIX)

    private fun sanitize(value: String): String =
        value.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private companion object {
        const val PAN_CLOUD_RECOVERY_PREFIX = "pancloud:"
        const val INDEX_FILE = "index.json"
        const val JOURNAL_PREFIX = "journal-"
        const val CHECKPOINT_PREFIX = "checkpoint-"
        const val FILE_SUFFIX = ".json"
        const val MIME_TYPE = "application/octet-stream"
    }
}
