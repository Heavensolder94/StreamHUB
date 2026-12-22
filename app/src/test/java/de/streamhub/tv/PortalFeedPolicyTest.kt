package de.streamhub.tv

import org.junit.Assert.*
import org.junit.Test

class PortalFeedPolicyTest {
    private val home = "https://media.example.org/catalog"

    @Test fun resolvesExplicitSameOriginFeed() {
        assertEquals("https://media.example.org/feed.xml",
            PortalFeedPolicy.declaredFeedUrl(home, "/feed.xml", "application/rss+xml"))
        assertEquals("https://media.example.org/atom.xml",
            PortalFeedPolicy.declaredFeedUrl(home, "atom.xml", "Application/Atom+XML; charset=utf-8"))
    }

    @Test fun rejectsGuessedOrCrossOriginFeed() {
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "/watch", "text/html"))
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "//unrelated.example.org/feed", "application/rss+xml"))
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "http://media.example.org/feed", "application/rss+xml"))
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "https://media.example.org:444/feed", "application/rss+xml"))
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "", "application/rss+xml"))
        assertNull(PortalFeedPolicy.declaredFeedUrl(home, "/feed#private", "application/rss+xml"))
    }

    @Test fun verifiesMediaMimeRatherThanPageLinks() {
        assertEquals("application/x-mpegURL", PortalFeedPolicy.videoMime("application/vnd.apple.mpegurl"))
        assertEquals("application/x-mpegURL", PortalFeedPolicy.videoMime("application/x-mpegURL; charset=UTF-8"))
        assertEquals("application/dash+xml", PortalFeedPolicy.videoMime("application/dash+xml"))
        assertEquals("video/mp4", PortalFeedPolicy.videoMime("video/mp4"))
        assertNull(PortalFeedPolicy.videoMime("text/html"))
        assertNull(PortalFeedPolicy.videoMime(""))
    }

    @Test fun associatesOnlyExactPortalIdentity() {
        assertTrue(PortalFeedPolicy.belongsTo("portal-a", "portal-a"))
        assertFalse(PortalFeedPolicy.belongsTo("portal-a", "portal-b"))
        assertFalse(PortalFeedPolicy.belongsTo("", ""))
        assertFalse(PortalFeedPolicy.belongsTo("portal-a", ""))
    }
}
