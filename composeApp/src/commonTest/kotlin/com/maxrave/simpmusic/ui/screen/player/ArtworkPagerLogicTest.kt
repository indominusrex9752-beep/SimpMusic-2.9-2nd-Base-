package com.maxrave.simpmusic.ui.screen.player

import com.maxrave.domain.data.model.browse.album.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class ArtworkPagerLogicTest {
    @Test
    fun `player index wins when queue contains duplicate video ids`() {
        val queue = listOf(track("same"), track("middle"), track("same"))

        assertEquals(0, deriveOrderIndex(queue, "same", playerOrderIndex = 0))
        assertEquals(2, deriveOrderIndex(queue, "same", playerOrderIndex = 2))
    }

    @Test
    fun `stale player index falls back to matching queue track`() {
        val queue = listOf(track("first"), track("current"), track("last"))

        assertEquals(1, deriveOrderIndex(queue, "current", playerOrderIndex = 2))
    }

    @Test
    fun `missing track id keeps a valid player index and invalid positions fall back safely`() {
        val queue = listOf(track("first"), track("second"))

        assertEquals(1, deriveOrderIndex(queue, null, playerOrderIndex = 1))
        assertEquals(0, deriveOrderIndex(queue, "missing", playerOrderIndex = -1))
        assertEquals(0, deriveOrderIndex(emptyList(), "missing", playerOrderIndex = 4))
    }

    @Test
    fun `adjacent artwork pages preserve next and previous playback events`() {
        assertEquals(ArtworkSeekAction.Next, computeSeekAction(newPage = 4, currentOrderIndex = 3))
        assertEquals(ArtworkSeekAction.Previous, computeSeekAction(newPage = 2, currentOrderIndex = 3))
        assertEquals(ArtworkSeekAction.NoOp, computeSeekAction(newPage = 3, currentOrderIndex = 3))
    }

    @Test
    fun `non adjacent artwork page becomes an explicit queue skip`() {
        assertEquals(ArtworkSeekAction.Skip(7), computeSeekAction(newPage = 7, currentOrderIndex = 3))
    }

    private fun track(videoId: String) =
        Track(
            album = null,
            artists = null,
            duration = null,
            durationSeconds = null,
            isAvailable = true,
            isExplicit = false,
            likeStatus = null,
            thumbnails = null,
            title = videoId,
            videoId = videoId,
            videoType = null,
            category = null,
            feedbackTokens = null,
            resultType = null,
        )
}
