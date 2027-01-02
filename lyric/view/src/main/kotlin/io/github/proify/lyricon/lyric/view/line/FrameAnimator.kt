/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.view.line

import android.view.Choreographer

/** Hidden background vocals still need progress events to reveal their first word. */
internal object LineFramePolicy {
    fun shouldRun(needsFrame: Boolean, shown: Boolean, runWhenHidden: Boolean): Boolean =
        needsFrame && (shown || runWhenHidden)

    // Delay the callback itself. FrameAnimator accounts for the real elapsed time.
    fun delayMillis(shown: Boolean, rendererDelay: Long): Long =
        if (shown) rendererDelay else maxOf(32L, rendererDelay)
}

/**
 * 基于 [Choreographer] 的帧调度器：与 [LyricLineView] 解耦。
 *
 * 每帧回调 [onFrame]（返回本帧是否有内容变化）；有变化时调用 [requestInvalidate] 请求重绘；
 * 当 [shouldRun] 不再满足（例如 View 脱离窗口）时自动停止。
 */
internal class FrameAnimator(
    private val onFrame: (deltaNanos: Long) -> Boolean,
    private val requestInvalidate: () -> Unit,
    private val shouldRun: () -> Boolean,
    private val keepRunning: () -> Boolean = shouldRun,
    private val post: (Runnable) -> Unit,
    private val removePost: (Runnable) -> Unit,
    private val frameIntervalNanos: Long = 0L,
    private val nextFrameDelayMillis: () -> Long = { 0L },
    private val scheduleFrame: (Choreographer.FrameCallback, Long) -> Unit = { callback, delay ->
        Choreographer.getInstance().postFrameCallbackDelayed(callback, delay)
    },
    private val cancelFrame: (Choreographer.FrameCallback) -> Unit = { callback ->
        Choreographer.getInstance().removeFrameCallback(callback)
    },
) : Choreographer.FrameCallback {

    private companion object {
        const val VSYNC_TOLERANCE_NANOS = 500_000L
    }

    private var generation = 0L
    private var running = false
    private var lastFrameNanos = 0L

    val isRunning: Boolean get() = running
    private val postFrame = Runnable {
        if (running && shouldRun()) scheduleFrame(this, 0L) else stop()
    }

    fun startIfNeeded() {
        if (!running && shouldRun()) {
            generation++
            running = true
            lastFrameNanos = 0L
            post(postFrame)
        }
    }

    fun stop() {
        generation++
        running = false
        removePost(postFrame)
        cancelFrame(this)
        lastFrameNanos = 0L
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running || !shouldRun()) {
            stop()
            return
        }

        val elapsed = if (lastFrameNanos == 0L) 0L else frameTimeNanos - lastFrameNanos
        if (lastFrameNanos != 0L && elapsed < frameIntervalNanos - VSYNC_TOLERANCE_NANOS) {
            scheduleFrame(this, ((frameIntervalNanos - elapsed) / 1_000_000L - 1).coerceAtLeast(0))
            return
        }
        lastFrameNanos = frameTimeNanos
        val frameGeneration = generation
        val changed = onFrame(elapsed)
        // A listener may replace the lyric/stop and restart while the renderer steps.
        if (frameGeneration != generation) return
        if (changed) requestInvalidate()

        if (running && shouldRun() && (changed || keepRunning())) {
            // Leave the next vsync to Android; preserve real elapsed time for scroll/highlight.
            scheduleFrame(this, maxOf(
                (frameIntervalNanos / 1_000_000L - 1).coerceAtLeast(0),
                nextFrameDelayMillis().coerceAtLeast(0),
            ))
        } else {
            stop()
        }
    }
}
