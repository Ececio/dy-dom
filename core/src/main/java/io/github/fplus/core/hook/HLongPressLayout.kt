package io.github.fplus.core.hook

import android.app.ActivityOptions
import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import com.freegang.extension.activeActivity
import com.freegang.extension.asOrNull
import com.freegang.extension.findFieldGetValue
import com.freegang.extension.firstParentOrNull
import com.freegang.extension.forEachChild
import com.freegang.extension.isDarkMode
import com.freegang.extension.screenSize
import com.freegang.ktutils.other.KAutomationUtils
import com.freegang.ktutils.view.KViewUtils
import com.ss.android.ugc.aweme.ad.feed.VideoViewHolderRootView
import com.ss.android.ugc.aweme.feed.model.Aweme
import com.ss.android.ugc.aweme.feed.ui.PenetrateTouchRelativeLayout
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.hook.logic.DownloadAllUserWorksLogic
import io.github.fplus.core.hook.logic.DownloadLogic
import io.github.fplus.core.hook.logic.FavoriteAuthor
import io.github.fplus.core.hook.logic.FavoriteAuthorStore
import io.github.fplus.core.hook.logic.FavoriteAweme
import io.github.fplus.core.hook.logic.FavoriteAwemeStore
import io.github.fplus.core.hook.logic.FavoriteTags
import io.github.fplus.core.hook.logic.authorInfoText
import io.github.fplus.core.hook.logic.videoInfoText
import io.github.fplus.core.hook.logic.videoLink
import io.github.fplus.core.ui.activity.FreedomSettingActivity
import io.github.xpler.core.XplerLog
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import io.github.xpler.core.proxy.MethodParam
import io.github.xpler.core.thisView


class HLongPressLayout : BaseHook() {
    companion object {
        /**
         * 40.6.0：原生长按菜单改为 LongPressPanelFragmentImpl，
         * 旧版用于拦截原生长按的 LongPressEvent 类已不存在。
         * 这里在按下时记录“模块菜单是否会弹出”，供 [HFeedLongPressPanel]
         * 在原生面板启动时决定是否直接关闭，避免两个菜单同时出现。
         */
        @Volatile
        var suppressNativeMenu: Boolean = false

        // 防止原生双击回调与模块手势回调重复打开评论区
        @Volatile
        private var lastOpenCommentAt: Long = 0L
    }

    private val config
        get() = ConfigV1.get()

    private var lastTouchDown: Long = 0
    private var numberOfTaps: Int = 0
    private var lastTapTimeMs: Long = 0
    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f

    private val LONG_PRESS_TIME = ViewConfiguration.getLongPressTimeout()
    private val DOUBLE_TAP_TIME = ViewConfiguration.getDoubleTapTimeout()

    private var longPressRunnable: Runnable? = null

    private var aweme: Aweme? = null

    override fun setTargetClass(): Class<*> {
        return findClass("com.ss.android.ugc.aweme.feed.ui.LongPressLayout")
    }

    @OnAfter("onTouchEvent")
    fun onTouchEventAfter(params: MethodParam, event: MotionEvent) {
        hookBlockRunning(params) {
            longPressRunnable = longPressRunnable ?: Runnable { onLongPress(thisView, event) }

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    longPressRunnable?.let { handler.postDelayed(it, LONG_PRESS_TIME.toLong()) }
                    touchDownX = event.x
                    touchDownY = event.y
                    lastTouchDown = System.currentTimeMillis()
                    // 按下时就能确定模块菜单是否会弹出，提前标记以便关闭原生菜单
                    suppressNativeMenu = shouldShowOptionsMenu(event)
                    // 40.6.0：原生菜单由 LongPressLayout 自己的 longPressRunnable 触发，
                    // 在会弹出模块菜单的手势里直接移除它，避免两套菜单同时出现
                    if (suppressNativeMenu) cancelNativeLongPress(thisView)
                }

                MotionEvent.ACTION_UP -> {
                    longPressRunnable?.let {
                        handler.removeCallbacks(it)
                        longPressRunnable = null
                    }
                    suppressNativeMenu = false

                    if (System.currentTimeMillis() - lastTouchDown < LONG_PRESS_TIME) {
                        // onClick(thisView,event)
                        if (System.currentTimeMillis() - lastTapTimeMs < DOUBLE_TAP_TIME) {
                            if (numberOfTaps == 1) {
                                onDoubleClick(thisView, event)
                                numberOfTaps = 0
                            }
                        } else {
                            numberOfTaps = 1
                        }
                        lastTapTimeMs = System.currentTimeMillis()
                    }
                }

                else -> {
                    if (isMoved(event) || event.action == MotionEvent.ACTION_CANCEL) {
                        longPressRunnable?.let {
                            handler.removeCallbacks(it)
                            longPressRunnable = null
                        }
                        suppressNativeMenu = false
                    }
                }
            }

        }.onFailure {
            XplerLog.e(it)
        }
    }

    private fun isMoved(event: MotionEvent): Boolean {
        return Math.abs(touchDownX - event.x) > 10 || Math.abs(touchDownY - event.y) > 10
    }

    /**
     * 取消原生 LongPressLayout 已经排队的 longPressRunnable。
     *
     * 40.6.0 的原生菜单不再经过 LongPressEvent，而是由 LongPressLayout 内部的
     * longPressRunnable 直接触发。该 runnable 通过
     * com.ss.android.cloudcontrol.library.utils.Worker 投递，
     * Worker.LIZ(Runnable) 等价于 removeCallbacks。
     */
    private fun cancelNativeLongPress(layout: View) {
        runCatching {
            val nativeRunnable = layout.findFieldGetValue<Runnable> { name("longPressRunnable") } ?: return
            val workerClass = Class.forName(
                "com.ss.android.cloudcontrol.library.utils.Worker",
                false,
                layout.javaClass.classLoader,
            )
            workerClass.getDeclaredMethod("LIZ", Runnable::class.java).invoke(null, nativeRunnable)
        }.onFailure {
            XplerLog.e(it)
        }
    }

    private fun onClick(view: View, event: MotionEvent) {

    }

    private fun onDoubleClick(view: View, event: MotionEvent) {
        if (!config.isDoubleClickType)
            return

        when (config.doubleClickType) {
            1 -> openCommentPanel() // 打开评论区
            2 -> {} // 点赞
        }
    }

    /**
     * 40.6.0：双击「打开评论」不再依赖 LongPressLayout 自己统计点击次数。
     * 原生双击入口是 BaseListFragmentPanel#LLJL(MotionEvent, IFeedViewHolder, Aweme)，
     * 在那里吞掉原生点赞/登录提示后再调用本方法打开评论区。
     */
    private fun openCommentPanel() {
        val now = System.currentTimeMillis()
        if (now - lastOpenCommentAt < 1000L)
            return

        lastOpenCommentAt = now
        val root = activeActivity?.window?.decorView as? ViewGroup ?: return
        onClickView(root, targetContent = Regex("评论(.*?)，按钮"))
    }

    private fun onLongPress(view: View, event: MotionEvent) {
        // 预留出长按快进
        if (event.x < screenSize.width / 8 || event.x > screenSize.width - screenSize.width / 8)
            return

        if (!shouldShowOptionsMenu(event))
            return

        // 40.6.0：原来记录 Aweme 的 LongPressEvent 已删除，改为使用当前 VideoViewHolder 的 Aweme
        aweme = HVideoViewHolder.aweme

        val holderRootView = view.firstParentOrNull(VideoViewHolderRootView::class.java) ?: return
        showOptionsMenu(holderRootView)
    }

    /**
     * 模块长按菜单是否应该在此位置弹出。
     * 与旧版 LongPressEvent 的拦截区域保持一致：
     * 普通模式只在下半屏响应，长按直播上半部分开启时只在上半屏响应。
     */
    private fun shouldShowOptionsMenu(event: MotionEvent): Boolean {
        if (!config.isNeatMode)
            return false

        if (event.x < screenSize.width / 8 || event.x > screenSize.width - screenSize.width / 8)
            return false

        return if (!config.longPressMode) {
            event.y > screenSize.height / 2
        } else {
            event.y < screenSize.height / 2
        }
    }

    private fun showOptionsMenu(view: ViewGroup) {
        if (HDetailPageFragment.isComment) return

        val items = getChoiceItems(view).toTypedArray()
        showChoiceDialog(
            context = view.context,
            title = "Freedom+",
            items = items,
            onChoice = { _, item, _ ->
                onChoiceSelected(view, item)
            }
        )
    }

    private fun getChoiceItems(view: View): List<String> {
        val items = mutableListOf("评论", "收藏", "分享")

        if (config.isDownload) {
            items.add("下载")
            items.add("下载所有作品")
        }

        items.add("收藏作者")
        items.add("收藏作品")
        items.add("获取作者信息")

        if (config.isNeatMode) {
            items.add(0, if (!config.neatModeState) "清爽模式" else "普通模式")
        }

        // if (config.isVideoFilter) {
        //     items.add("过滤统计")
        // }

        items.add("视频信息")

        if (!config.isDisablePlugin) {
            items.add("模块设置")
        }
        return items
    }

    private fun onChoiceSelected(view: View, item: CharSequence) {
        when (item) {
            "清爽模式", "普通模式" -> {
                config.neatModeState = !config.neatModeState
                toggleView(view, !config.neatModeState)
                showToast(view.context, if (config.neatModeState) "清爽模式" else "普通模式")
            }

            "评论" -> {
                onClickView(view, targetContent = Regex("评论(.*?)，按钮"))
            }

            "收藏" -> {
                onClickView(view, targetContent = Regex("收藏(.*?)，按钮"))
            }

            "分享" -> {
                onClickView(view, targetContent = Regex("分享(.*?)，按钮"))
            }

            "下载" -> {
                DownloadLogic(
                    hook = this@HLongPressLayout,
                    context = view.context,
                    aweme = aweme,
                )
            }

            "下载所有作品" -> {
                DownloadAllUserWorksLogic(
                    hook = this@HLongPressLayout,
                    context = view.context,
                    aweme = aweme,
                ).start()
            }

            "收藏作者" -> {
                val author = FavoriteAuthor.fromAweme(aweme)
                if (author == null) {
                    showToast(view.context, "未获取到作者信息")
                    return
                }
                val context = view.context
                // 先读已有的标签和所有用过的标签，弹窗里可以点选，也可以继续手输
                singleLaunchIO("findFavoriteAuthor") {
                    val existing = runCatching {
                        FavoriteAuthorStore.find(context, author.key)
                    }.getOrNull()
                    val allTags = runCatching { FavoriteTags.all(context) }.getOrDefault(emptyList())
                    singleLaunchMain("favoriteAuthor") {
                        showTagInputDialog(
                            context = context,
                            title = if (existing == null) "收藏作者" else "更新收藏作者",
                            message = "给「${author.displayName}」添加标签，可留空。" +
                                "多个标签用空格或逗号分隔，最多 8 个；清空后保存会删除原有标签。",
                            hint = "例如：广西 搞笑",
                            allTags = allTags,
                            defaultTags = existing?.tags.orEmpty(),
                            confirm = "保存",
                            onConfirm = { text ->
                                val tagged = author.copy(tags = FavoriteAuthor.parseTags(text))
                                singleLaunchIO("favoriteAuthor") {
                                    val tagSuffix = tagged.tags.orEmpty()
                                        .takeIf { it.isNotEmpty() }
                                        ?.joinToString("", prefix = "，标签：") { "#$it" }
                                        .orEmpty()
                                    when (FavoriteAuthorStore.upsert(context, tagged)) {
                                        FavoriteAuthorStore.Result.ADDED ->
                                            showToast(context, "已收藏作者：${tagged.displayName}$tagSuffix")

                                        FavoriteAuthorStore.Result.UPDATED ->
                                            showToast(context, "已更新收藏：${tagged.displayName}$tagSuffix")

                                        FavoriteAuthorStore.Result.FAILED ->
                                            showToast(context, "收藏失败，请检查存储权限")
                                    }
                                }
                            },
                        )
                    }
                }
            }

            "收藏作品" -> {
                val favorite = FavoriteAweme.fromAweme(aweme)
                if (favorite == null) {
                    showToast(view.context, "未获取到作品 ID")
                    return
                }
                val context = view.context
                singleLaunchIO("findFavoriteAweme") {
                    val existing = runCatching {
                        FavoriteAwemeStore.find(context, favorite.key)
                    }.getOrNull()
                    val allTags = runCatching { FavoriteTags.all(context) }.getOrDefault(emptyList())
                    singleLaunchMain("favoriteAweme") {
                        showTagInputDialog(
                            context = context,
                            title = if (existing == null) "收藏作品" else "更新收藏作品",
                            message = "给「${favorite.displayName.take(40)}」添加标签，可留空。" +
                                "多个标签用空格或逗号分隔，最多 8 个；清空后保存会删除原有标签。",
                            hint = "例如：广西 搞笑",
                            allTags = allTags,
                            defaultTags = existing?.tags.orEmpty(),
                            confirm = "保存",
                            onConfirm = { text ->
                                val tagged = favorite.copy(tags = FavoriteAuthor.parseTags(text))
                                singleLaunchIO("favoriteAweme") {
                                    val tagSuffix = tagged.tags.orEmpty()
                                        .takeIf { it.isNotEmpty() }
                                        ?.joinToString("", prefix = "，标签：") { "#$it" }
                                        .orEmpty()
                                    when (FavoriteAwemeStore.upsert(context, tagged)) {
                                        FavoriteAwemeStore.Result.ADDED ->
                                            showToast(context, "已收藏作品：${tagged.displayName.take(20)}$tagSuffix")

                                        FavoriteAwemeStore.Result.UPDATED ->
                                            showToast(context, "已更新收藏：${tagged.displayName.take(20)}$tagSuffix")

                                        FavoriteAwemeStore.Result.FAILED ->
                                            showToast(context, "收藏失败，请检查存储权限")
                                    }
                                }
                            },
                        )
                    }
                }
            }

            "获取作者信息" -> {
                singleLaunchMain("$item") {
                    val target = aweme
                    val msg = target?.authorInfoText() ?: "未知"
                    val author = FavoriteAuthor.fromAweme(target)
                    val uid = author?.uid.orEmpty()
                    val secUid = author?.secUid.orEmpty()
                    val context = view.context
                    val homeUrl = "https://www.douyin.com/user/$secUid"

                    showMessageDialog(
                        context = context,
                        title = "作者信息",
                        content = msg,
                        singleButton = true,
                        actions = listOf(
                            "复制主要信息" to {
                                copyToClipboard(context, "作者信息", msg)
                                showToast(context, "已复制作者信息")
                            },
                            "复制 UID" to {
                                if (uid.isBlank()) {
                                    showToast(context, "没有获取到 UID")
                                } else {
                                    copyToClipboard(context, "UID", uid)
                                    showToast(context, "已复制 UID：$uid")
                                }
                            },
                            "复制 secUid" to {
                                if (secUid.isBlank()) {
                                    showToast(context, "没有获取到 secUid")
                                } else {
                                    copyToClipboard(context, "secUid", secUid)
                                    showToast(context, "已复制 secUid：$secUid")
                                }
                            },
                            "复制主页链接" to {
                                if (secUid.isBlank()) {
                                    showToast(context, "作者信息里没有 secUid")
                                } else {
                                    copyToClipboard(context, "主页链接", homeUrl)
                                    showToast(context, "已复制主页链接")
                                }
                            },
                        ),
                    )
                }
            }

            "视频信息" -> {
                singleLaunchMain("$item") {
                    val target = aweme
                    val context = view.context
                    val msg = target?.videoInfoText(context) ?: "未知"
                    val videoId = target?.aid.orEmpty()
                    val link = target?.videoLink().orEmpty()
                    showMessageDialog(
                        context = context,
                        title = "视频信息",
                        content = msg,
                        copyText = msg,
                        singleButton = true,
                        actions = listOf(
                            "复制视频ID" to {
                                if (videoId.isBlank()) {
                                    showToast(context, "没有获取到视频 ID")
                                } else {
                                    copyToClipboard(context, "视频ID", videoId)
                                    showToast(context, "已复制视频ID：$videoId")
                                }
                            },
                            "复制视频链接" to {
                                if (link.isBlank()) {
                                    showToast(context, "没有获取到视频链接")
                                } else {
                                    copyToClipboard(context, "视频链接", link)
                                    showToast(context, "已复制视频链接")
                                }
                            },
                        ),
                    )
                }
            }

            "过滤统计" -> {
                val builder = StringBuilder()
                if (HVerticalViewPager.filterLiveCount > 0) {
                    builder.append("直播过滤: ")
                        .append(HVerticalViewPager.filterLiveCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterImageCount > 0) {
                    builder.append("图文过滤: ")
                        .append(HVerticalViewPager.filterImageCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterAdCount > 0) {
                    builder.append("广告过滤: ")
                        .append(HVerticalViewPager.filterAdCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterLongVideoCount > 0) {
                    builder.append("长视频过滤: ")
                        .append(HVerticalViewPager.filterLongVideoCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterRecommendedCardsCount > 0) {
                    builder.append("推荐卡片过滤: ")
                        .append(HVerticalViewPager.filterRecommendedCardsCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterRecommendedMerchantsCount > 0) {
                    builder.append("推荐商家过滤: ")
                        .append(HVerticalViewPager.filterRecommendedMerchantsCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterEmptyDescCount > 0) {
                    builder.append("空文案过滤: ")
                        .append(HVerticalViewPager.filterEmptyDescCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterOtherCount > 0) {
                    builder.append("关键字过滤: ").append(HVerticalViewPager.filterOtherCount)
                }
                val msg = builder.toString().trim()
                if (msg.isEmpty()) {
                    showToast(view.context, "未过滤视频")
                } else {
                    showToast(view.context, msg)
                }
            }

            "模块设置" -> {
                val intent = Intent().setClass(view.context, FreedomSettingActivity::class.java)
                intent.putExtra("isDark", view.context.isDarkMode)
                val options = ActivityOptions.makeCustomAnimation(
                    activeActivity,
                    android.R.anim.slide_in_left,
                    android.R.anim.slide_out_right
                )
                view.context.startActivity(intent, options.toBundle())
            }
        }
    }

    private fun toggleView(view: View, visible: Boolean) {
        val viewHolderRootView = view as VideoViewHolderRootView
        val monitorScrollFrameLayout = viewHolderRootView.children.lastOrNull {
            it.javaClass.name.contains("MonitorScrollFrameLayout")
        }?.asOrNull<ViewGroup>()

        // 清爽模式
        monitorScrollFrameLayout?.children?.forEach {
            if (it is PenetrateTouchRelativeLayout) {
                it.isVisible = visible
            }
        }

        HMainActivity.toggleView(visible)
    }

    private fun onClickView(
        parent: View,
        targetView: Class<out View>? = null,
        targetText: Regex = Regex(""),
        targetHint: Regex = Regex(""),
        targetContent: Regex = Regex(""),
    ) {
        parent.forEachChild {
            var needClick = false
            if (it is TextView) {
                needClick = "${it.text}".containsNotEmpty(targetText)
                needClick = needClick || "${it.hint}".containsNotEmpty(targetHint)
            }
            needClick = needClick || "${it.contentDescription}".containsNotEmpty(targetContent)
            needClick = needClick || (targetView?.isInstance(it) ?: false)
            if (!needClick) return@forEachChild
            // KLogCat.d("找到: \n${this}")

            // 是否具有点击事件
            val onClickListener = KViewUtils.getOnClickListener(it)
            if (onClickListener != null) {
                if (!KViewUtils.isFastClick(200L)) {
                    onClickListener.onClick(it)
                }
                return@forEachChild
            }
            // KLogCat.d("没有点击事件")

            // 模拟手势
            val location = IntArray(2) { 0 }
            it.getLocationOnScreen(location)
            if (location[1] > 0 && location[1] < screenSize.height) { // 是否在屏幕内
                location[0] = location[0] + it.right / 2
                location[1] = location[1] + it.bottom / 2
                if (!KViewUtils.isFastClick(200)) {
                    KAutomationUtils.simulateClickByView(it, location[0].toFloat(), location[1].toFloat())
                }
                return@forEachChild
            }
        }
    }

    private fun CharSequence.containsNotEmpty(regex: Regex): Boolean {
        if (regex.pattern.isEmpty()) return false
        return contains(regex)
    }

    override fun onInit() {

        // 长按菜单事件拦截
        DexkitBuilder.longPressEventClazz?.also {
            lparam.hookClass(it)
                .method(
                    "onLongPressAwemeSure",
                    Float::class.java,
                    Float::class.java,
                ) {
                    onBefore {
                        val x = args[0] as Float
                        val y = args[1] as Float

                        if (!config.isNeatMode)
                            return@onBefore

                        aweme = thisObject?.findFieldGetValue { type(Aweme::class.java) }
                            ?: HVideoViewHolder.aweme

                        if (config.longPressMode) {
                            if (y < screenSize.height / 2)
                                setResultVoid()
                        } else {
                            if (y > screenSize.height / 2)
                                setResultVoid()
                        }
                    }
                }
        }

        // 40.6.0：双击点赞/未登录提示的入口是
        // BaseListFragmentPanel#LLJL(MotionEvent, IFeedViewHolder, Aweme)。
        // 双击模式为「打开评论」时直接吞掉原生逻辑，并打开评论区。
        runCatching {
            lparam.hookClass("com.ss.android.ugc.aweme.feed.panel.BaseListFragmentPanel")
                .methodAllByParamTypes(
                    MotionEvent::class.java,
                    findClass("com.ss.android.ugc.aweme.feed.adapter.IFeedViewHolder"),
                    Aweme::class.java,
                ) {
                    onBefore {
                        if (!config.isDoubleClickType)
                            return@onBefore

                        if (config.doubleClickType != 1)
                            return@onBefore

                        setResultVoid()
                        openCommentPanel()
                    }
                }
        }.onFailure {
            XplerLog.e(it)
        }

        // 兜底：其他入口直接调用 ViewHolder#handleDoubleClick 时也不要点赞
        listOf(
            "com.ss.android.ugc.aweme.feed.adapter.VideoViewHolder",
            "com.ss.android.ugc.aweme.feed.adapter.FeedImageViewHolder",
        ).forEach { className ->
            runCatching {
                lparam.hookClass(className)
                    .method("handleDoubleClick", Aweme::class.java) {
                        onBefore {
                            if (!config.isDoubleClickType)
                                return@onBefore

                            if (config.doubleClickType == 1)
                                setResultVoid()
                        }
                    }
            }.onFailure {
                XplerLog.e(it)
            }
        }
    }
}