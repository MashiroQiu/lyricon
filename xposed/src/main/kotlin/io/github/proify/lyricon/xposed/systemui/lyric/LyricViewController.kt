/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.xposed.systemui.lyric

import android.graphics.Rect
import android.view.View
import io.github.proify.lyricon.xposed.systemui.hook.MiuiIslandHooker
import android.os.Handler
import io.github.proify.common.android.extensions.crc32
import java.util.concurrent.atomic.AtomicBoolean
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.lyric.style.LyricStyle
import io.github.proify.lyricon.statusbarlyric.StatusBarLyric
import io.github.proify.lyricon.statusbarlyric.logo.CoverLogoStrategy
import io.github.proify.lyricon.subscriber.ActivePlayerListener
import io.github.proify.lyricon.subscriber.ProviderInfo
import io.github.proify.lyricon.xposed.logger.YLog
import io.github.proify.lyricon.xposed.systemui.hook.OplusCapsuleHooker
import io.github.proify.lyricon.xposed.systemui.lyric.StatusBarViewManager.MAIN_LOOPER
import io.github.proify.lyricon.xposed.systemui.util.NotificationCoverHelper
import java.io.File

/**
 * 歌词视图核心控制器 (Lyric View Controller)
 * * 负责接收播放器状态、歌曲信息及系统 UI 变更，并将数据分发至所有已注册的状态栏控制器。
 * 实现了 [ActivePlayerListener]、[OplusCapsuleHooker.CapsuleStateChangeListener] 等核心接口。
 * * @author Tomakino
 * @since 2026
 */
object LyricViewController : ActivePlayerListener,
    MiuiIslandHooker.IslandStateChangeListener,
    OplusCapsuleHooker.CapsuleStateChangeListener,
    NotificationCoverHelper.OnCoverUpdateListener {

    private const val TAG = "LyricViewController"
    private const val DEBUG = true

    /** 当前播放状态 */
    @Volatile
    var isPlaying: Boolean = false
        private set

    /** 当前活跃播放器的包名 */
    @Volatile
    var activePackage: String = ""
        private set

    /** 是否显示翻译内容 */
    @Volatile
    private var isDisplayTranslation: Boolean = true

    /** 是否显示罗马音内容 */
    @Volatile
    private var isDisplayRoma: Boolean = true

    /** 当前歌曲的逻辑播放进度（毫秒） */
    @Volatile
    var currentLogicPosition: Long = 0
        private set

    /** 当前播放歌曲（已加工），供控制窗口读取歌名/歌手/歌词 */
    @Volatile
    var currentSong: Song? = null
        private set

    private var currentText: String? = null
    private var currentProvider: ProviderInfo? = null
    private var currentCover: File? = null

    /** 用于处理 UI 刷新任务的 Handler */
    private val mainHandler by lazy { Handler(MAIN_LOOPER) }

    /** * 高频进度更新任务。
     * 使用单例 Runnable 减少 GC 压力，仅在进度变更时由主线程调度。
     */
    private val frameUpdatePending = AtomicBoolean(false)
    private val frameUpdater = Runnable {
        frameUpdatePending.set(false)
        val controllers = StatusBarViewManager.controllers
        for (i in controllers.indices) {
            controllers[i].lyricView.setPosition(currentLogicPosition)
        }
    }

    init {
        if (DEBUG) YLog.debug(TAG, "Initializing LyricViewController...")
        // 注册数据总线、系统钩子及封面更新监听
        LyricDataHub.addListener(this)
        MiuiIslandHooker.registerListener(this)
        OplusCapsuleHooker.registerListener(this)
        NotificationCoverHelper.registerListener(this)
    }

    fun close() {
        mainHandler.removeCallbacksAndMessages(null)
        LyricDataHub.removeListener(this)
        MiuiIslandHooker.unregisterListener(this)
        OplusCapsuleHooker.unregisterListener(this)
        NotificationCoverHelper.unregisterListener(this)
        currentSong = null
        currentText = null
        currentProvider = null
        currentCover = null
    }

    /**
     * 当歌曲发生切换时回调。
     * @param song 新歌曲对象，若停止播放则为 null
     */
    override fun onSongChanged(song: Song?) {
        YLog.info(TAG, "onSongChanged: id=${song?.id}, name=${song?.name}, lines=${song?.lyrics?.size ?: 0}")
        this.currentSong = song
        currentText = null

        updateAllControllers {
            lyricView.setSong(song)
            refreshTranslationVisibility(lyricView)
        }

        updateCoverFileFromSong(song)
    }

    private fun updateCoverFileFromSong(song: Song?) {
        val activePackage = this.activePackage
        val name = song?.name
        val artist = song?.artist
        if (activePackage.isBlank() || name.isNullOrBlank() || artist.isNullOrBlank()) {
            return
        }
        val file = NotificationCoverHelper.getCachedCoverFile(activePackage, name, artist)
        if (file != null && file.exists()) {
            YLog.info(TAG, "Cover cache file found: $name - $artist")
            updateCoverFile(file)
        }
    }

    /**
     * 当活跃播放源发生切换时回调（如从网易云切换至 QQ 音乐）。
     * @param providerInfo 播放器信息
     */
    override fun onActiveProviderChanged(providerInfo: ProviderInfo?) {
        YLog.info(TAG, "onActiveProviderChanged: $providerInfo")

        currentProvider = providerInfo
        this.activePackage = providerInfo?.playerPackageName.orEmpty()
        currentSong = null
        currentText = null
        currentCover = null
        lastCoverSignature = 0L
        currentLogicPosition = 0L
        isPlaying = false
        mainHandler.removeCallbacks(frameUpdater)
        frameUpdatePending.set(false)
        LyricPrefs.activePackageName = this.activePackage

        updateAllControllers {
            resetViewForNewPlayer(this, providerInfo)
        }
    }

    /**
     * 播放状态变更回调（播放/暂停）。
     * @param isPlaying 播放状态
     */
    override fun onPlaybackStateChanged(isPlaying: Boolean) {
        if (this.isPlaying == isPlaying) return
        YLog.info(TAG, "onPlaybackStateChanged: $isPlaying")

        this.isPlaying = isPlaying
        updateAllControllers { lyricView.setPlaying(isPlaying) }
    }

    /**
     * 播放进度正常步进时的回调（通常每秒触发）。
     * @param position 当前逻辑时间戳
     */
    override fun onPositionChanged(position: Long) {
        this.currentLogicPosition = position
        // 进度更新极其频繁，直接 post 到 Handler
        if (frameUpdatePending.compareAndSet(false, true) && !mainHandler.post(frameUpdater)) {
            frameUpdatePending.set(false)
        }
    }

    /**
     * 用户手动调整进度（Seek）时的回调。
     * @param position 目标时间戳
     */
    override fun onSeekTo(position: Long) {
        this.currentLogicPosition = position
        updateAllControllers { lyricView.seekTo(position) }
    }

    /**
     * 接收到纯文本歌词时的回调（通常用于未匹配到 Lrc 的情况）。
     * @param text 歌词文本内容
     */
    override fun onReceiveText(text: String?) {
        YLog.debug(TAG, "onReceiveText: hasText=${!text.isNullOrBlank()}")
        currentSong = null
        currentText = text
        updateAllControllers { lyricView.setText(text) }
    }

    /**
     * 翻译显示开关状态变更。
     * @param isDisplayTranslation 是否开启
     */
    override fun onDisplayTranslationChanged(isDisplayTranslation: Boolean) {
        YLog.info(TAG, "onDisplayTranslationChanged: $isDisplayTranslation")

        this.isDisplayTranslation = isDisplayTranslation
        updateAllControllers { refreshTranslationVisibility(lyricView) }
    }

    /**
     * 罗马音显示开关状态变更。
     * @param isDisplayRoma 是否开启
     */
    override fun onDisplayRomaChanged(isDisplayRoma: Boolean) {
        YLog.info(TAG, "onDisplayRomaChanged: $isDisplayRoma")

        this.isDisplayRoma = isDisplayRoma
        updateAllControllers { lyricView.updateDisplayTranslation(displayRoma = isDisplayRoma) }
    }

    /**
     * 应用全局配置更新（如字体颜色、阴影等样式变更）。
     * @param style 新的歌词样式配置
     */
    fun applyConfigurationUpdate(style: LyricStyle) {
        updateAllControllers { updateLyricStyle(style) }
        LyricDataHub.reprocessCurrentSong()
    }

    internal fun restoreView(controller: StatusBarViewController) {
        val provider = currentProvider ?: return
        val view = controller.lyricView
        view.logoView.activePackage = provider.playerPackageName
        view.logoView.providerLogo = provider.logo
        view.logoView.coverFile = currentCover
        controller.updateCoverThemeColors(currentCover)
        refreshTranslationVisibility(view)
        view.updateDisplayTranslation(displayRoma = isDisplayRoma)
        view.setPlaying(isPlaying)
        val text = currentText
        if (text != null) view.setText(text) else view.setSong(currentSong)
        view.seekTo(currentLogicPosition)
    }

    /**
     * 针对新播放器重置视图状态。
     * @param controller 具体的控制器实例
     * @param provider 播放源信息
     */
    private fun resetViewForNewPlayer(
        controller: StatusBarViewController,
        provider: ProviderInfo?
    ) {
        controller.setUserShowClock(false)
        val clockId = controller.context.resources.getIdentifier("clock", "id", controller.context.packageName)
        controller.statusBarView.findViewById<View>(clockId)?.setOnClickListener(null)
        val view = controller.lyricView
        view.logoView.coverFile = null
        controller.updateCoverThemeColors(null)
        view.setSong(null)
        view.setPlaying(false)
        controller.updateLyricStyle(LyricPrefs.getLyricStyle())
        view.updateVisibility()

        view.logoView.apply {
            val pkg = provider?.playerPackageName.orEmpty()
            this.activePackage = pkg
//
//            val cover =
//                if (pkg.isBlank()) {
//                    null
//                } else {
//                    NotificationCoverHelper.getLatestCoverFile(pkg)
//                }
//            this.coverFile = cover
//            controller.updateCoverThemeColors(cover)

            this.providerLogo = provider?.logo
        }
    }

    /**
     * 根据当前用户配置和样式决定翻译行的显示状态。
     * @param view 状态栏歌词视图
     */
    private fun refreshTranslationVisibility(view: StatusBarLyric) {
        val style = LyricPrefs.activePackageStyle
        val shouldShow = isDisplayTranslation &&
                !style.text.isDisableTranslation &&
                !style.text.isTranslationOnly
        view.updateDisplayTranslation(displayTranslation = shouldShow)
    }

    /**
     * 核心分发方法：在主线程遍历所有控制器并执行操作。
     * @param block 需要在每个控制器上执行的逻辑
     */
    private inline fun updateAllControllers(crossinline block: StatusBarViewController.() -> Unit) {
        StatusBarViewManager.forEachOnMainThread { controller ->
            runCatching {
                controller.block()
            }.onFailure { e ->
                YLog.error(TAG, "UI Update distribution error", e)
            }
        }
    }

    /**
     * Oplus (ColorOS) 胶囊状态变更监听。
     * 用于在系统胶囊出现时自动隐藏歌词，避免遮挡。
     * @param isShowing 胶囊是否正在显示
     */
    override fun onColorOsCapsuleVisibilityChanged(isShowing: Boolean) {
        updateAllControllers { lyricView.setOplusCapsuleVisibility(isShowing) }
    }

    /**
     * 专辑封面更新回调。
     * @param packageName 触发更新的播放器包名
     * @param coverFile 封面文件对象
     */
    override fun onCoverUpdated(packageName: String, coverFile: File) {
        if (packageName != activePackage) return
        updateCoverFile(coverFile)
    }

    fun onOrientationChanged(landscape: Boolean) {
        YLog.debug(TAG, "onOrientationChanged: landscape=$landscape")
        if (landscape) {
            // 横屏：隐藏歌词，清除点击监听，完全交由系统接管
            // 借鉴1.0.32：setUserShowClock(true) → setUserHideLyric(true) → updateVisibility() 自然返回 false
            // 这样任何后续的 layout pass / updateVisibility 调用都不会把歌词再显示出来
            updateAllControllers {
                setUserShowClock(true)

                val clockId = context.resources.getIdentifier("clock", "id", context.packageName)
                statusBarView.findViewById<View>(clockId)?.setOnClickListener(null)
                YLog.debug(TAG, "onOrientationChanged landscape: userShowClock set to true, lyric hidden")
            }
        } else {
            // 竖屏恢复：重置 userShowClock，让 updateVisibility() 根据播放状态自然决定
            updateAllControllers {
                setUserShowClock(false)
                // Fix Bug2（横屏→竖屏路径）：补刷翻译行可见性
                refreshTranslationVisibility(lyricView)
                // 横屏时清除了 lyricView 的点击监听，竖屏恢复时补回常驻监听

                YLog.debug(TAG, "onOrientationChanged portrait: userShowClock reset, lyric restored")
            }
        }
    }

    override fun onMiuiIslandChanged(rect: Rect?) {
        val isShowing = rect != null
        updateAllControllers {
            isMiuiIslandShowing = isShowing
            if (isShowing) {
                // 岛出现：applyVisibilityRulesNow 会自动通过 islandRule 隐藏时钟（只要 userShowClock=false）
                // lyricView 的点击监听已在 onCreate 时常驻注册，无需每次重复设置
                YLog.debug("LyricViewController", "超级岛出现，隐藏时钟（由 islandRule 驱动）userShowClock=$userShowClock")
            } else {
                // 岛消失：若用户之前切到时钟，恢复歌词并补刷翻译行
                if (userShowClock) {
                    setUserShowClock(false)
                    // Fix Bug2（岛消失路径）：补刷翻译行防止恢复后翻译行残留在 GONE 状态
                    refreshTranslationVisibility(lyricView)
                }
                // Fix Bug3：清除时钟上可能残留的 onClockClicked 僵尸监听。
                // lyricView 的监听保持常驻，不在此清除，保证岛消失后用户仍可点击歌词切时钟。
                val clockId = context.resources.getIdentifier("clock", "id", context.packageName)
                statusBarView.findViewById<View>(clockId)?.setOnClickListener(null)
                YLog.debug("LyricViewController", "超级岛消失，恢复时钟")
            }
            lyricView.setMiuiIslandRect(rect)
            // 岛收起后，补执行被推迟的位置更新
            if (!isShowing && pendingLocationUpdate) {
                YLog.info("LyricViewController", "Flushing deferred location update after island hidden")
                updateLyricStyle(currentLyricStyle)
            }
        }
    }

    internal fun onLyricClickedPublic(controller: StatusBarViewController) {
        YLog.debug(TAG, "onLyricClicked → 切换到时钟")
        controller.setUserShowClock(true)
        // 给时钟注册点击，点击后切回歌词
        val clockId = controller.context.resources.getIdentifier("clock", "id", controller.context.packageName)
        controller.statusBarView.findViewById<View>(clockId)?.setOnClickListener {
            onClockClicked(controller)
        }
    }

    private fun onClockClicked(controller: StatusBarViewController) {
        if (!controller.userShowClock) return
        YLog.debug(TAG, "onClockClicked → 切回歌词")
        controller.setUserShowClock(false)
        // Fix Bug2: 补刷翻译行，防止恢复后翻译行残留在 GONE 状态
        refreshTranslationVisibility(controller.lyricView)
        // 移除时钟点击监听；lyricView 的监听已常驻，无需重复注册
        val clockId = controller.context.resources.getIdentifier("clock", "id", controller.context.packageName)
        controller.statusBarView.findViewById<View>(clockId)?.setOnClickListener(null)
    }

    private var lastCoverSignature = 0L
    private fun updateCoverFile(coverFile: File?) {
        if (coverFile != null) {
            val signature = coverFile.crc32()
            if (signature == lastCoverSignature) {
                YLog.verbose(TAG, "Cover file is the same, skip update")
                return
            }
            lastCoverSignature = signature
        } else {
            lastCoverSignature = 0
        }

        currentCover = coverFile
        updateAllControllers {
            lyricView.logoView.apply {
                this.coverFile = coverFile
                (strategy as? CoverLogoStrategy)?.updateContent()
            }
            updateCoverThemeColors(coverFile)
        }
    }
}
