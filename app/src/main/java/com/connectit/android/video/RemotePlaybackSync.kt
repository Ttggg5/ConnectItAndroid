package com.connectit.android.video

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.connectit.android.model.ControlStateSnapshot
import kotlin.math.abs

/**
 * 觀看端(手機 VideoPlayerScreen、電視 TvVideoPlayerScreen)播放區網影片用的 ExoPlayer。
 *
 * - 起播/重新緩衝門檻調低:預設要先緩衝 2.5 秒(重新緩衝 5 秒)的內容才開始播,是給網際網路串流用的;
 *   同一個區網的主機很快,不用等那麼多,遙控快轉/拖曳進度後能明顯更快恢復播放。
 * - seek 允許對齊到前後 1 秒內的關鍵影格:精確 seek 要從前一個關鍵影格一路解碼到目標位置,關鍵影格間隔長的
 *   影片在電視盒上常常要 1~2 秒;差不到 1 秒的位置對觀看沒有影響,也在 [RemotePlaybackSync] 的容許範圍內。
 */
@OptIn(UnstableApi::class)
fun buildLanVideoPlayer(context: Context): ExoPlayer {
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
            DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
            LAN_BUFFER_FOR_PLAYBACK_MS,
            LAN_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        )
        .build()
    return ExoPlayer.Builder(context)
        .setLoadControl(loadControl)
        .setSeekParameters(SeekParameters(SEEK_TOLERANCE_US, SEEK_TOLERANCE_US))
        .build()
}

private const val LAN_BUFFER_FOR_PLAYBACK_MS = 1_000
private const val LAN_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_000
private const val SEEK_TOLERANCE_US = 1_000_000L

/**
 * 把主機推送的遠端控制狀態(見 net/VideoManifestClient.kt 的 observeControlState)套用到 ExoPlayer。
 *
 * 「主機下的指令」跟「心跳時順便校正漂移」分開處理:
 * - 指令(播放/暫停、快轉/倒轉/拖曳進度、換片):收到就立刻套用。以前所有位置校正共用一個 1 秒冷卻,
 *   連按兩次快轉時第二次會被吃掉,要等下一次心跳(最多 5 秒)才跟上。
 * - 漂移:觀看端開始播放、seek 後都要緩衝,本來就會比主機的碼表慢一點。落差不大時不去追——每追一次又要
 *   重新緩衝、又落後,以前門檻只有 1.5 秒,常常每次心跳都在 seek,畫面一直卡、指令看起來也更慢。
 *   只有落差真的很大、而且播放器沒有在緩衝時才 seek。
 *
 * 只能在主執行緒上使用(ExoPlayer 的規定)。
 */
class RemotePlaybackSync(
    private val player: Player,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private var previous: ControlStateSnapshot? = null
    private var previousReceivedAt = 0L
    private var lastSeekAt = Long.MIN_VALUE / 2

    /** 遠端控制關閉時呼叫,下次開啟時重新開始判斷(第一個狀態一律當成指令)。 */
    fun reset() {
        previous = null
    }

    /** [videoChanged]:呼叫端剛因為主機換片而重新載入了影片(位置要直接跳到主機的位置)。 */
    fun apply(state: ControlStateSnapshot, videoChanged: Boolean) {
        val now = clockMs()
        val prev = previous
        val isCommand = videoChanged || prev == null || isHostPositionJump(prev, previousReceivedAt, state, now)
        previous = state
        previousReceivedAt = now

        // 用 playWhenReady 而不是 isPlaying 判斷:剛 seek 完/剛換片還在緩衝時 isPlaying 是 false,
        // 這時候收到「暫停」會被當成「本來就沒在播」忽略掉,緩衝完又自己播下去,要等下次心跳才停。
        if (player.playWhenReady != state.isPlaying) player.playWhenReady = state.isPlaying

        val drift = abs(player.currentPosition - state.positionMs)
        if (isCommand) {
            if (drift > COMMAND_SEEK_MIN_DIFF_MS) seekTo(state.positionMs, now)
        } else if (drift > DRIFT_RESYNC_THRESHOLD_MS &&
            player.playbackState == Player.STATE_READY &&
            now - lastSeekAt > DRIFT_RESYNC_COOLDOWN_MS
        ) {
            seekTo(state.positionMs, now)
        }

        // 遠端控制中,音量/靜音/播放速度也一併跟主機同步(控制列被鎖住了,觀眾本來就不能自己調),
        // 跟網頁版 applyRemoteState 的做法一致。
        val rate = state.playbackRate.toFloat()
        if (player.playbackParameters.speed != rate) player.setPlaybackSpeed(rate)
        val targetVolume = if (state.muted) 0f else state.volume.toFloat()
        if (abs(player.volume - targetVolume) > 0.001f) player.volume = targetVolume
    }

    private fun seekTo(positionMs: Long, now: Long) {
        val duration = player.duration
        player.seekTo(if (duration > 0) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L))
        lastSeekAt = now
    }

    companion object {
        /** 指令要求的位置跟目前位置差不到這麼多就不 seek(例如只是按了播放/暫停,位置本來就接得上)。 */
        private const val COMMAND_SEEK_MIN_DIFF_MS = 500L

        /** 主機回報的位置跟「依上一個狀態外插的位置」差超過這麼多,就是主機那邊 seek/換位置了。 */
        private const val HOST_JUMP_TOLERANCE_MS = 1_000L

        /** 心跳校正:落後/超前主機超過這麼多才 seek。 */
        private const val DRIFT_RESYNC_THRESHOLD_MS = 3_000L

        /** 上一次 seek 之後至少隔這麼久才做心跳校正,讓播放器先緩衝完、穩定下來。 */
        private const val DRIFT_RESYNC_COOLDOWN_MS = 3_000L

        /**
         * 主機的位置是不是「跳」了(seek/快轉/倒轉/拖曳),而不是照著碼表連續走下去。版本沒變就是單純的心跳。
         * 用上一個狀態外插出「現在應該在哪」來比:播放/暫停切換時位置是連續的,不算跳。
         */
        internal fun isHostPositionJump(
            prev: ControlStateSnapshot,
            prevReceivedAt: Long,
            state: ControlStateSnapshot,
            now: Long,
        ): Boolean {
            if (state.version == prev.version) return false
            if (state.videoRelativePath != prev.videoRelativePath) return true
            val elapsed = (now - prevReceivedAt).coerceAtLeast(0L)
            val expected = prev.positionMs + if (prev.isPlaying) (elapsed * prev.playbackRate).toLong() else 0L
            // 暫停 -> 播放:上一個狀態是暫停,外插不會往前走;播放 -> 暫停:主機在收到前的某個時間點定住,
            // 外插可能多算一點點。事件都是一變更就推送,這兩種誤差都遠小於容許值。
            return abs(state.positionMs - expected) > HOST_JUMP_TOLERANCE_MS
        }
    }
}

/**
 * 遠端控制模式下讓 Wi-Fi 不要進省電模式。電視盒/手機閒置一下 Wi-Fi 就會進省電,收到的封包要等下一次喚醒
 * 才處理——暫停中、或兩次指令之間幾乎沒有流量,主機推送的指令可能晚好幾百毫秒到一兩秒才收到。
 * Android 10 以上用低延遲模式(只在 App 在前景、螢幕亮著時生效),之前的版本用高效能模式。
 */
class LowLatencyWifiLock(context: Context) {
    private val lock: WifiManager.WifiLock? = runCatching {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi.createWifiLock(mode, "ConnectIt:remote-playback").apply { setReferenceCounted(false) }
    }.getOrNull()

    fun setActive(active: Boolean) {
        runCatching {
            if (active && lock?.isHeld == false) lock.acquire()
            else if (!active && lock?.isHeld == true) lock.release()
        }
    }
}
