package io.github.proify.lyricon.xposed.systemui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SessionSnapshot
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.Stop
import io.github.proify.lyricon.lyric.model.LyricWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.xposed.logger.YLog
import io.github.proify.lyricon.xposed.systemui.util.SystemUIMediaUtils
import java.util.concurrent.Executors

/** Only the serial worker touches the API subscription. Player state belongs to the main thread. */
internal object SuperLyricInput : SystemUIMediaUtils.MediaControllerCallback {
    private const val TAG = "SuperLyricInput"
    private const val READY = "com.hchen.superlyricx.SERVICE_READY"
    private const val CHECK_MS = 30_000L
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Lyricon-SLX") }
    private val receiver = SuperLyric.receiver()
    private var context: Context? = null
    private var listener: InputListener? = null
    private var output: LyriconProvider? = null
    private var publisher: String? = null
    private var document: Lyric? = null
    private var checking = false
    private var connected = false
    private var failures = 0
    private var playing = false
    private var activeMedia: String? = null
    private var lastMediaCheck = -5_000L
    private val retry = Runnable { checkConnection() }
    private val health = Runnable { checkConnection(healthCheck = true) }

    private class InputListener : LyricListener {
        var revision = 0L
        override fun onLyric(view: LyricView) = deliver { show(view) }
        override fun onStop(stop: Stop) = deliver {
            if (SuperLyricMapping.acceptStop(publisher, document?.id, stop.publisher, stop.id)) clear()
        }

        private fun deliver(action: () -> Unit) {
            main.post {
                if (listener !== this) return@post
                revision++
                runCatching(action).onFailure { YLog.error(TAG, "Delivery failed", it) }
            }
        }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> suspendInput()
                Intent.ACTION_SCREEN_ON -> resumeInput()
                READY, Intent.ACTION_USER_UNLOCKED -> if (listener != null) {
                    suspendInput()
                    resumeInput()
                }
            }
        }
    }

    fun start(app: Context) {
        if (context != null) return
        val ctx = app.applicationContext ?: app
        ContextCompat.registerReceiver(ctx, events, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(READY)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        context = ctx
        SystemUIMediaUtils.registerListener(this)
        if (ctx.getSystemService(PowerManager::class.java)?.isInteractive != false) resumeInput()
    }

    private fun resumeInput() {
        if (listener != null || context == null) return
        listener = InputListener()
        activeMedia = activeMediaPackage()
        failures = 0
        checkConnection()
    }

    private fun suspendInput() {
        val old = listener ?: return
        listener = null
        main.removeCallbacks(retry)
        main.removeCallbacks(health)
        connected = false
        checking = false
        playing = false
        output?.player?.setPlaybackState(false)
        worker.execute { runCatching { receiver.unregister(old) }.onFailure { YLog.error(TAG, "Detach failed", it) } }
    }

    private fun checkConnection(healthCheck: Boolean = false) {
        val owner = listener ?: return
        if (checking) return
        checking = true
        main.removeCallbacks(retry)
        val version = owner.revision
        val wasConnected = connected
        worker.execute {
            // A healthy subscription never needs to pull snapshots on a timer.
            val result = runCatching {
                val healthy = wasConnected && (healthCheck &&
                    SuperLyricMapping.recent(receiver.stats().lastDeliveryAtMs, SystemClock.elapsedRealtime()) ||
                    receiver.isRegistered(owner))
                when {
                    healthy -> null
                    // R9 already has its own output. Never publish a second copy alongside it.
                    SuperLyric.status() != SuperLyric.ServiceStatus.V5 -> SessionSnapshot.Unavailable
                    receiver.register(owner) != Receiver.RegisterResult.OK -> SessionSnapshot.Unavailable
                    else -> receiver.latest()
                }
            }
            main.post {
                if (listener !== owner) return@post
                checking = false
                val snapshot = result.getOrElse {
                    YLog.error(TAG, "Subscription failed", it)
                    SessionSnapshot.Unavailable
                }
                if (snapshot == SessionSnapshot.Unavailable) {
                    connected = false
                    if (failures == 0) YLog.warning(TAG, "SuperLyricApi 5 unavailable")
                    if (failures < 6) main.postDelayed(retry, 1000L shl failures++)
                    return@post
                }
                if (!connected || snapshot != null) YLog.info(TAG, "SuperLyricApi 5 connected")
                connected = true
                failures = 0
                // register() may synchronously deliver a newer frame before latest() returns.
                if (version == owner.revision) runCatching {
                    when (snapshot) {
                        is SessionSnapshot.Active -> show(snapshot.view)
                        is SessionSnapshot.Ended, SessionSnapshot.Idle -> clear()
                        else -> Unit
                    }
                }.onFailure { YLog.error(TAG, "Snapshot failed", it) }
                scheduleHealthCheck()
            }
        }
    }

    private fun activeMediaPackage(): String? = SystemUIMediaUtils.getController()
        ?.takeIf { it.playbackState?.let { state -> SystemUIMediaUtils.isPlayingLike(state.state) } == true }
        ?.packageName

    private fun scheduleHealthCheck() {
        if ((!playing && activeMedia == null) || listener == null || !connected) {
            main.removeCallbacks(health)
        } else if (!main.hasCallbacks(health)) {
            main.postDelayed(health, CHECK_MS)
        }
    }

    // Frequent position callbacks must neither restart the watchdog nor bypass retry backoff.
    private fun checkAfterMediaChange() {
        val now = SystemClock.elapsedRealtime()
        if (checking || main.hasCallbacks(retry) || now - lastMediaCheck < 5_000L) return
        lastMediaCheck = now
        main.postDelayed(retry, 350)
    }

    private fun show(view: LyricView) {
        val ctx = context ?: return
        val pkg = view.publisher?.takeIf { it.isNotBlank() } ?: return
        val native = SystemUIMediaUtils.getController(pkg)?.playbackState
        if (publisher != pkg) {
            // A delayed callback from a paused player must not displace the active player.
            if (native != null && !SystemUIMediaUtils.isPlayingLike(native.state) &&
                activeMediaPackage()?.let { it != pkg } == true) return
            clear()
            val provider = LyriconFactory.createProvider(
                ctx, providerPackageName = "com.hchen.superlyricx", playerPackageName = pkg, processName = null
            )
            output = provider
            publisher = pkg
            provider.register()
        }
        val player = output?.player ?: return
        if (document !== view.lyric) {
            player.setSong(SuperLyricMapping.song(view.lyric))
            player.setDisplayTranslation(true)
            document = view.lyric
        }
        val now = SystemClock.elapsedRealtime()
        val state = when {
            native != null && SystemUIMediaUtils.isPlayingLike(native.state) -> native
            view.state == com.hchen.superlyricapi.model.PlaybackState.PLAYING ->
                PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, view.positionAt(now),
                    view.speed.takeIf { it.isFinite() && it > 0 } ?: 1f, now).build()
            else -> native ?: PlaybackState.Builder().setState(
                PlaybackState.STATE_PAUSED, view.position.coerceAtLeast(0L), 0f, now).build()
        }
        sync(state)
    }

    private fun sync(state: PlaybackState) {
        output?.player?.setPlaybackState(state)
        playing = SystemUIMediaUtils.isPlayingLike(state.state)
        scheduleHealthCheck()
    }

    override fun onMediaChanged(controller: MediaController, metadata: MediaMetadata) {
        if (listener == null) return
        if (!connected || publisher != controller.packageName) checkAfterMediaChange()
    }

    override fun onPlaybackStateChanged(controller: MediaController, state: PlaybackState) {
        if (listener == null) return
        val active = SystemUIMediaUtils.isPlayingLike(state.state)
        val changed = active && activeMedia != controller.packageName
        activeMedia = if (active) controller.packageName else activeMediaPackage()
        if (changed) checkAfterMediaChange()
        scheduleHealthCheck()
        if (publisher == controller.packageName && document != null) {
            val best = if (active) state else SystemUIMediaUtils.getController(controller.packageName)?.playbackState
            sync(best ?: state)
        }
    }

    override fun onSessionDestroyed(controller: MediaController) {
        if (listener == null) return
        activeMedia = activeMediaPackage()
        scheduleHealthCheck()
        if (publisher != controller.packageName) return
        val next = SystemUIMediaUtils.getController(controller.packageName)
            ?.takeIf { it.sessionToken != controller.sessionToken }?.playbackState
        if (next != null) {
            sync(next)
        } else {
            output?.player?.setPlaybackState(false)
            playing = false
            scheduleHealthCheck()
        }
    }

    private fun clear() {
        playing = false
        scheduleHealthCheck()
        document = null
        publisher = null
        output?.let {
            it.player.setPlaybackState(false)
            it.player.setSong(null)
            it.destroy()
        }
        output = null
    }

    fun close() {
        val ctx = context ?: return
        context = null
        ctx.unregisterReceiver(events)
        SystemUIMediaUtils.unregisterListener(this)
        suspendInput()
        clear()
        worker.shutdown()
    }

    // Called off the UI thread after close(). API 5 has no public shutdown for its repair worker.
    fun finishRetirement() {
        if (!worker.isShutdown) return
        if (!worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) worker.shutdownNow()
        runCatching {
            val background = Class.forName("com.hchen.superlyricapi.internal.Background")
            if (background.classLoader == javaClass.classLoader) {
                val field = background.getDeclaredField("executor").apply { isAccessible = true }
                (field.get(null) as java.util.concurrent.ExecutorService).shutdownNow()
            }
        }.onFailure { YLog.warning(TAG, "Could not stop API 5 worker") }
    }
}

internal object SuperLyricMapping {
    fun acceptStop(pkg: String?, id: String?, source: String?, track: String?) =
        (source == null || pkg == source) && (track.isNullOrBlank() || id == track)

    fun recent(delivery: Long, now: Long) = delivery > 0 && now - delivery in 0L until 15_000L

    fun song(input: Lyric) = Song(
        id = input.id, name = input.title, artist = input.artist, duration = input.duration.coerceAtLeast(0),
        lyrics = input.lines.map { line ->
            RichLyricLine(
                begin = line.start, end = line.end, text = line.text,
                translation = line.translation, secondary = line.phonetic,
                words = line.words?.map { LyricWord(begin = it.start, end = it.end, text = it.text) }
            )
        }
    )
}
