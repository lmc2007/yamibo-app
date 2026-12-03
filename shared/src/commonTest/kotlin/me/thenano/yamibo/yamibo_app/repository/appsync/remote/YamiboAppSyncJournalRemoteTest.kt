package me.thenano.yamibo.yamibo_app.repository.appsync.remote

import io.github.littlesurvival.dto.model.BlogSummary
import io.github.littlesurvival.dto.model.TimeInfo
import io.github.littlesurvival.dto.model.User
import io.github.littlesurvival.dto.page.BlogComment
import io.github.littlesurvival.dto.page.BlogInfo
import io.github.littlesurvival.dto.page.BlogPage
import io.github.littlesurvival.dto.page.BlogPageClassInfo
import io.github.littlesurvival.dto.page.UserSpaceBlogPage
import io.github.littlesurvival.dto.value.BlogClassId
import io.github.littlesurvival.dto.value.BlogId
import io.github.littlesurvival.dto.value.FormHash
import io.github.littlesurvival.dto.value.UserId
import kotlinx.coroutines.runBlocking
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalLoadResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.AppSyncJournalPublishResult
import me.thenano.yamibo.yamibo_app.repository.appsync.engine.OperationReducer
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncCloudConfigDefaults
import me.thenano.yamibo.yamibo_app.repository.appsync.model.AppSyncCloudResult
import me.thenano.yamibo.yamibo_app.repository.appsync.operation.*
import me.thenano.yamibo.yamibo_app.store.appsync.AppSyncRemoteBlogKind
import me.thenano.yamibo.yamibo_app.store.appsync.AppSyncRemoteBlogStore
import me.thenano.yamibo.yamibo_app.store.appsync.StoredAppSyncRemoteBlog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class YamiboAppSyncJournalRemoteTest {
    @Test
    fun freshForumReplicaReadsPublishedReaderPreferenceAndItsReset() = runBlocking {
        val provider = MemoryBlogProvider()
        val writer = remote(provider)
        val reader = remote(provider)
        val set = operation(1, SyncOperationKind.Put, "SCROLL_CONTINUOUS")
        val first = assertIs<AppSyncJournalPublishResult.Verified>(
            writer.publishOwnJournal(payload(listOf(set)), null, FormHash("test-form")),
        )
        val firstRead = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(account, true))
        assertEquals(listOf(set), firstRead.journals.single().payload.operations)

        val reset = operation(2, SyncOperationKind.Delete, null)
        val updated = assertIs<AppSyncJournalPublishResult.Verified>(
            writer.publishOwnJournal(payload(listOf(set, reset)), first.journal.fingerprint, FormHash("test-form")),
        )
        assertEquals(first.journal.remoteId, updated.journal.remoteId)
        val secondRead = assertIs<AppSyncJournalLoadResult.Success>(reader.loadJournals(account, true))
        val remoteOperations = secondRead.journals.single().payload.operations
        assertEquals(listOf(set, reset), remoteOperations)
        val applied = OperationReducer().reduce(operations = remoteOperations)
        assertEquals(reset, applied.entities.values.single().tombstone)
        assertNull(applied.entities.values.single().fields["value"])
    }

    @Test
    fun forumAcknowledgementWithStaleJournalLeavesReaderOverridePendingForRetry() = runBlocking {
        val provider = MemoryBlogProvider()
        val writer = remote(provider)
        val formHash = FormHash("test-form")
        val set = operation(1, SyncOperationKind.Put, "SCROLL_CONTINUOUS")
        val first = assertIs<AppSyncJournalPublishResult.Verified>(
            writer.publishOwnJournal(payload(listOf(set)), null, formHash),
        )
        val reset = operation(2, SyncOperationKind.Delete, null)
        val update = payload(listOf(set, reset))
        provider.ignoreNextWrite = true
        assertIs<AppSyncJournalPublishResult.Unknown>(
            writer.publishOwnJournal(update, first.journal.fingerprint, formHash),
        )
        val retry = assertIs<AppSyncJournalPublishResult.Verified>(
            writer.publishOwnJournal(update, first.journal.fingerprint, formHash),
        )
        assertEquals(first.journal.remoteId, retry.journal.remoteId)
        assertEquals(listOf(set, reset), retry.journal.payload.operations)
    }

    private fun remote(provider: AppSyncBlogProvider) = YamiboAppSyncJournalRemote(provider, MemoryBlogStore())

    private val account = SyncAccountBinding("test-account")
    private val device = SyncDeviceId("device-1")
    private val epoch = SyncDeviceEpoch("epoch-1")

    private fun operation(number: Long, kind: SyncOperationKind, value: String?): SyncOperation {
        val sequence = SyncSequence(number)
        return SyncOperation(
            SyncOperation.idFor(device, epoch, sequence), device, epoch, sequence, account,
            SyncDomainId("settings"), SyncEntityId("imagereadermodeoverride.thread.42.all"),
            kind = kind, fields = mapOf("type" to "string", "value" to value),
            createdAtEpochMillis = number, origin = SyncOperationOrigin.UserAction,
        )
    }

    private fun payload(operations: List<SyncOperation>) = AppSyncJournalPayload(
        accountBinding = account, deviceId = device, deviceEpoch = epoch, writerNonce = SyncWriterNonce("nonce-1"),
        firstSequence = operations.first().sequence.value, lastSequence = operations.last().sequence.value,
        operations = operations, observed = SyncCausalContext(), heartbeatAtEpochMillis = operations.last().sequence.value,
    )

    private class MemoryBlogProvider : AppSyncBlogProvider {
        private val owner = User(UserId(1), "test user")
        private val category = BlogPageClassInfo(AppSyncCloudConfigDefaults.BLOG_CLASS_NAME, BlogClassId(1))
        private val posts = linkedMapOf<BlogId, AppSyncBlogWriteRequest>()
        private var nextId = 1
        var ignoreNextWrite = false

        override suspend fun fetchMyBlogs(blogClassId: BlogClassId?, page: Int): AppSyncCloudResult<UserSpaceBlogPage> =
            AppSyncCloudResult.VerifiedSuccess(UserSpaceBlogPage(
                blogs = posts.map { (id, post) ->
                    BlogSummary(post.title, id, "", "", owner, TimeInfo("", null, 1L))
                },
                pageNav = null,
                blogClasses = listOf(category),
            ))

        override suspend fun fetchBlog(blogId: BlogId): AppSyncCloudResult<BlogPage> {
            val post = posts[blogId] ?: return AppSyncCloudResult.NotFound
            val escapedMessage = post.message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            return AppSyncCloudResult.VerifiedSuccess(BlogPage(
                blogInfo = BlogInfo(blogId, post.title),
                rootBlog = BlogComment(null, owner, "<pre>$escapedMessage</pre>", emptyList(), TimeInfo("", null, 1L)),
                blogComments = emptyList(),
                pageNav = null,
            ))
        }

        override suspend fun submitBlog(request: AppSyncBlogWriteRequest): AppSyncCloudResult<AppSyncPostAcknowledgement> {
            val id = request.blogId ?: BlogId(nextId++)
            if (!ignoreNextWrite) posts[id] = request
            ignoreNextWrite = false
            return AppSyncCloudResult.VerifiedSuccess(AppSyncPostAcknowledgement(null, listOf(id)))
        }

        override suspend fun deleteBlog(request: AppSyncBlogDeleteRequest): AppSyncCloudResult<AppSyncPostAcknowledgement> =
            AppSyncCloudResult.NotFound
    }

    private class MemoryBlogStore : AppSyncRemoteBlogStore {
        private val links = mutableMapOf<String, StoredAppSyncRemoteBlog>()
        override fun load(remoteKey: String) = links[remoteKey]
        override fun loadKind(kind: AppSyncRemoteBlogKind) = links.values.filter { it.kind == kind }
        override fun save(blog: StoredAppSyncRemoteBlog) { links[blog.remoteKey] = blog }
        override fun remove(remoteKey: String) { links.remove(remoteKey) }
        override fun clear() { links.clear() }
    }
}
