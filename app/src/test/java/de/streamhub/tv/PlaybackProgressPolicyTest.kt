package de.streamhub.tv

import org.junit.Assert.*
import org.junit.Test

class PlaybackProgressPolicyTest {
    @Test fun shortPlaybackStartsFromBeginning() {
        assertEquals(0L, PlaybackProgressPolicy.resumePosition(10_000L))
        assertEquals(30_000L, PlaybackProgressPolicy.resumePosition(30_000L))
        assertEquals(0L, PlaybackProgressPolicy.resumePosition(-1L))
    }

    @Test fun completedMediaDoesNotResumeNearCredits() {
        assertEquals(0L, PlaybackProgressPolicy.storedPosition(95_000L, 100_000L))
        assertEquals(94_000L, PlaybackProgressPolicy.storedPosition(94_000L, 100_000L))
        assertEquals(0L, PlaybackProgressPolicy.storedPosition(-5L, 0L))
        assertEquals(30_000L, PlaybackProgressPolicy.storedPosition(30_000L, 0L))
    }

    @Test fun checkpointAvoidsDuplicateWritesButRecordsEnd() {
        assertTrue(PlaybackProgressPolicy.shouldCheckpoint(-1L, 0L, false))
        assertFalse(PlaybackProgressPolicy.shouldCheckpoint(10_000L, 10_500L, false))
        assertTrue(PlaybackProgressPolicy.shouldCheckpoint(10_000L, 12_000L, false))
        assertTrue(PlaybackProgressPolicy.shouldCheckpoint(10_000L, 10_000L, true))
        assertTrue(PlaybackProgressPolicy.shouldCheckpoint(10_000L, 0L, false))
    }
}
