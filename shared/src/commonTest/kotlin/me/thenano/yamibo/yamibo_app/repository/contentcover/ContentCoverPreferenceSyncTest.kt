package me.thenano.yamibo.yamibo_app.repository.contentcover

import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.Key
import me.thenano.yamibo.yamibo_app.repository.ContentCoverRepository.TargetType.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContentCoverPreferenceSyncTest {
    @Test
    fun stableKeysDistinguishContentKindsAndUseRssSubscriptionFingerprint() {
        assertEquals("contentcover.preference.threadnormal.42", contentCoverPreferenceKey(Key(ThreadNormal, 42)))
        assertEquals("contentcover.preference.threadnovel.42", contentCoverPreferenceKey(Key(ThreadNovel, 42)))
        assertEquals("contentcover.preference.tagmanga.42", contentCoverPreferenceKey(Key(TagManga, 42)))
        val first = contentCoverPreferenceKey(Key(RssSearch, 42), " My  Search ", 7L)
        assertTrue(first.orEmpty().startsWith("contentcover.preference.rsssearch.rss:"))
        assertEquals(first, contentCoverPreferenceKey(Key(RssSearch, 815), "my search", 7L))
        assertNotEquals(first, contentCoverPreferenceKey(Key(RssSearch, 815), "my search", 8L))
        assertNull(contentCoverPreferenceKey(Key(RssSearch, 42)))
    }

    @Test
    fun onlyRemoteManualReferencesArePortable() {
        assertEquals("https://example.org/a.jpg", portableManualCoverUrl(" https://example.org/a.jpg "))
        assertEquals("http://example.org/a.jpg", portableManualCoverUrl("http://example.org/a.jpg"))
        for (url in listOf(
            "file:///tmp/cover.jpg", "content://media/42", "data:image/png;base64,abc",
            "https://bbs.yamibo.com/content://media/42", "https://bbs.yamibo.com/file:///tmp/cover.jpg",
            "https://bbs.yamibo.com/yamibo-image://local", "https://user:pass@example.org/cover.jpg",
            "https:///", "https://example.org/" + "x".repeat(8192),
        )) assertNull(portableManualCoverUrl(url), url)
    }

    @Test
    fun legacySnapshotCapturesOnlyExplicitPortableChoicesAndRetainsExplicitReset() {
        assertNull(legacyCoverPreference(null, dynamicEnabled = true))
        assertNull(legacyCoverPreference("file:///tmp/cover.jpg", dynamicEnabled = false))
        assertEquals(ContentCoverPreference(false), legacyCoverPreference(null, dynamicEnabled = false))
        assertEquals(
            ContentCoverPreference(true, "https://example.org/manual.jpg"),
            legacyCoverPreference("https://example.org/manual.jpg", dynamicEnabled = true),
        )
        val reset = ContentCoverPreference(true)
        assertEquals(reset, decodeContentCoverPreference(encodeContentCoverPreference(reset)))
        assertNull(decodeContentCoverPreference("malformed"))
    }

    @Test
    fun trackedCoverDeletionDoesNotFallBackToPortableLegacyChoice() {
        val key = Key(TagManga, 42)
        val default = projectedContentCoverPreference(encoded = null, known = true)
        assertEquals(ContentCoverPreference(dynamicEnabled = true), default)
        assertNull(projectedContentCoverPreference(encoded = null, known = false))
        val cover = buildContentCover(key, "https://example.org/auto.jpg", "https://example.org/legacy.jpg",
            false, 42, default)
        assertEquals("https://example.org/auto.jpg", cover.resolvedUrl)
        assertNull(cover.manualCoverUrl)
        assertTrue(cover.dynamicEnabled)
    }

    @Test
    fun remotePreferencePreservesLocalAutomaticAndManualUrisAndResetShadowsOldHttp() {
        val key = Key(TagManga, 12)
        val remote = ContentCoverPreference(false, "https://example.org/remote.jpg")
        val local = buildContentCover(key, "file:///automatic.jpg", "content://manual/42", true, 42, remote)
        assertEquals("file:///automatic.jpg", local.automaticCoverUrl)
        assertEquals("content://manual/42", local.manualCoverUrl)
        assertFalse(local.dynamicEnabled)
        assertEquals("content://manual/42", local.resolvedUrl)
        val reset = buildContentCover(key, "file:///automatic.jpg", "https://example.org/old.jpg", false, 42,
            ContentCoverPreference(true))
        assertNull(reset.manualCoverUrl)
        assertEquals("file:///automatic.jpg", reset.resolvedUrl)
        assertTrue(reset.dynamicEnabled)
    }
}
