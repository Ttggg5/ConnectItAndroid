package com.connectit.android.video

import com.connectit.android.model.ControlStateSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePlaybackSyncTest {
    private fun snapshot(
        positionMs: Long,
        isPlaying: Boolean = true,
        version: Long = 1,
        path: String? = "a.mp4",
        rate: Double = 1.0,
    ) = ControlStateSnapshot(
        enabled = true,
        videoRelativePath = path,
        isPlaying = isPlaying,
        positionMs = positionMs,
        playbackRate = rate,
        volume = 1.0,
        muted = false,
        version = version,
    )

    @Test
    fun heartbeatWithSameVersionIsNotAJump() {
        val prev = snapshot(10_000, version = 3)
        // 就算位置差很多(觀看端時鐘不準之類),版本沒變就只是心跳。
        assertFalse(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(30_000, version = 3), 5_000))
    }

    @Test
    fun forwardSeekWhilePlayingIsAJump() {
        val prev = snapshot(10_000, version = 3)
        // 2 秒後按了 +10 秒:應該在 12 秒,實際 22 秒。
        assertTrue(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(22_000, version = 4), 2_000))
    }

    @Test
    fun pauseKeepsPositionContinuous() {
        val prev = snapshot(10_000, version = 3)
        assertFalse(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(13_000, isPlaying = false, version = 4), 3_000))
    }

    @Test
    fun resumeAfterPauseIsNotAJump() {
        val prev = snapshot(10_000, isPlaying = false, version = 4)
        assertFalse(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(10_000, version = 5), 8_000))
    }

    @Test
    fun seekWhilePausedIsAJump() {
        val prev = snapshot(10_000, isPlaying = false, version = 4)
        assertTrue(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(0, isPlaying = false, version = 5), 1_000))
    }

    @Test
    fun playbackRateIsUsedForExtrapolation() {
        val prev = snapshot(10_000, version = 3, rate = 2.0)
        assertFalse(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(14_000, version = 4, rate = 2.0), 2_000))
    }

    @Test
    fun videoChangeIsAJump() {
        val prev = snapshot(10_000, version = 3)
        assertTrue(RemotePlaybackSync.isHostPositionJump(prev, 0, snapshot(12_000, version = 4, path = "b.mp4"), 2_000))
    }
}
