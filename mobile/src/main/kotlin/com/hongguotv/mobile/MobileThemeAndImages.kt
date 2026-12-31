// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListAdapter
import android.widget.TextView
import android.widget.WrapperListAdapter
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.hongguotv.core.Series
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 复刻哔哩哔哩安卓客户端设计系统：支持 B 站经典亮白（默认）与深邃暗夜双主题 + Edge-to-Edge 安全边距。
 */
internal object MobileStyle {
    @Volatile var isDark: Boolean = false

    val bgPrimary get() = if (isDark) 0xFF121318.toInt() else 0xFFF1F2F3.toInt()
    val bgCard get() = if (isDark) 0xFF1B1D24.toInt() else 0xFFFFFFFF.toInt()
    val bgSurface get() = if (isDark) 0xFF252834.toInt() else 0xFFF6F7F8.toInt()
    val bgElevated get() = if (isDark) 0xFF2E3240.toInt() else 0xFFEAECEF.toInt()
    val border get() = if (isDark) 0xFF2E3342.toInt() else 0xFFE5E7EB.toInt()
    val dividerColor get() = if (isDark) 0x1AFFFFFF else 0xFFEAECEF.toInt()
    const val accent = 0xFFFB7299.toInt()
    const val accentStart = 0xFFD6336C.toInt()
    const val accentEnd = 0xFFFB7299.toInt()
    /** 亮白底面可读主色文字（WCAG AA >= 4.5:1），暗夜维持樱花粉。 */
    val accentText get() = if (isDark) 0xFFFB7299.toInt() else 0xFFD6336C.toInt()
    val accentSoft get() = if (isDark) 0x29FB7299 else 0x1AD6336C
    const val accentBlue = 0xFF00AEEC.toInt()
    val textPrimary get() = if (isDark) 0xFFF1F2F5.toInt() else 0xFF18191C.toInt()
    val textSecondary get() = if (isDark) 0xFF9EA5B8.toInt() else 0xFF525864.toInt()
    val textMuted get() = if (isDark) 0xFF8A92A8.toInt() else 0xFF68707D.toInt()
    const val success = 0xFF00B578.toInt()
    const val warning = 0xFFF59E0B.toInt()
    const val danger = 0xFFF56C6C.toInt()
    // 始终覆盖在深色视频画面上的控件专用常量，避免浅色主题下对比度失效。
    const val overlayTextSecondary = 0xFF9EA5B8.toInt()
    const val overlayBgSurface = 0xFF252834.toInt()
    const val overlayBorder = 0xFF2E3342.toInt()
    const val overlayPillFill = 0x6612151E
    const val overlayPillStroke = 0x28FFFFFF
    const val overlayAccentBorder = 0x80FB7299.toInt()
    const val overlaySuccessBorder = 0x8034D399.toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 统一开启沉浸式 Edge-to-Edge，并根据当前页面亮暗自动切换状态栏与导航栏图标颜色。
     * @param darkSurface 当前页面是否为深色背景（决定状态栏/导航栏图标为浅色还是深色）
     * @param transparentNavBar 是否保持导航栏完全透明（如全屏视频播放器）
     */
    @Suppress("DEPRECATION")
    fun setupEdgeToEdge(
        activity: Activity,
        darkSurface: Boolean = isDark,
        transparentNavBar: Boolean = false,
    ) {
        val window = activity.window ?: return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = when {
            transparentNavBar -> Color.TRANSPARENT
            darkSurface -> 0xFF14161D.toInt()
            else -> 0xFFFFFFFF.toInt()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val lightBars = !darkSurface
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }

    /**
     * 安全适配系统状态栏、刘海挖孔与手势导航栏，基于视图初始基础内边距计算，避免重复回调累加。
     */
    fun applySystemBarInsets(
        view: View,
        applyTop: Boolean = false,
        applyBottom: Boolean = false,
        applyLeft: Boolean = false,
        applyRight: Boolean = false,
    ) {
        val basePadding = (view.getTag(R.id.tag_base_insets_padding) as? IntArray) ?: intArrayOf(
            view.paddingLeft,
            view.paddingTop,
            view.paddingRight,
            view.paddingBottom,
        ).also { view.setTag(R.id.tag_base_insets_padding, it) }

        ViewCompat.setOnApplyWindowInsetsListener(view) { target, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            target.setPadding(
                basePadding[0] + if (applyLeft) insets.left else 0,
                basePadding[1] + if (applyTop) insets.top else 0,
                basePadding[2] + if (applyRight) insets.right else 0,
                basePadding[3] + if (applyBottom) insets.bottom else 0,
            )
            windowInsets
        }
        (view.getTag(R.id.tag_insets_attach_listener) as? View.OnAttachStateChangeListener)?.let { old ->
            view.removeOnAttachStateChangeListener(old)
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        view.setTag(R.id.tag_insets_attach_listener, attachListener)
        view.addOnAttachStateChangeListener(attachListener)
        if (ViewCompat.isAttachedToWindow(view)) {
            ViewCompat.requestApplyInsets(view)
        }
    }

    fun roundedBg(
        fill: Int,
        radiusDp: Int,
        context: Context,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeColor != Color.TRANSPARENT) {
            setStroke(dp(context, strokeWidthDp).coerceAtLeast(1), strokeColor)
        }
    }

    fun coralGradientBg(radiusDp: Int, context: Context): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(accentStart, accentEnd),
        ).apply {
            cornerRadius = dp(context, radiusDp).toFloat()
        }

    fun gradientBg(
        topColor: Int,
        bottomColor: Int,
        radiusDp: Int = 0,
        context: Context? = null,
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(topColor, bottomColor),
    ).apply {
        if (radiusDp > 0 && context != null) {
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    /** 为可点击控件统一注入原生按压涟漪反馈。 */
    fun ripple(context: Context, content: Drawable, radiusDp: Int, lightMask: Boolean = false): Drawable {
        val color = if (lightMask || isDark) 0x33FFFFFF else 0x1F18191C
        return RippleDrawable(ColorStateList.valueOf(color), content, roundedBg(Color.WHITE, radiusDp, context))
    }

    fun button(
        context: Context,
        label: String,
        primary: Boolean = false,
        radiusDp: Int = 10,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        textSize = 14f
        typeface = if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else textPrimary)
        val baseBg = if (primary) coralGradientBg(radiusDp, context) else roundedBg(bgSurface, radiusDp, context, border)
        background = ripple(context, baseBg, radiusDp, lightMask = primary)
        val h = dp(context, 16)
        val v = dp(context, 10)
        setPadding(h, v, h, v)
        minimumHeight = dp(context, 44)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { onClick() }
    }

    /** 三端统一的暗色圆角输入框：聚焦显示品牌红边，去除系统默认丑陋底线。 */
    fun input(
        context: Context,
        hintText: String,
        inputTypeFlags: Int = android.text.InputType.TYPE_CLASS_TEXT,
        maxLength: Int = 64,
    ): EditText = EditText(context).apply {
        hint = hintText
        inputType = inputTypeFlags
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(maxLength))
        textSize = 14f
        setTextColor(textPrimary)
        setHintTextColor(textMuted)
        val h = dp(context, 13)
        val v = dp(context, 10)
        setPadding(h, v, h, v)
        minimumHeight = dp(context, 42)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), roundedBg(bgSurface, 10, context, accent, 1))
            addState(intArrayOf(), roundedBg(bgSurface, 10, context, border, 1))
        }
    }

    fun dialogBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(
            context,
            if (isDark) R.style.MobileDialogTheme else R.style.MobileDialogThemeLight,
        )

    private fun applyDialogListTextColor(view: View, color: Int) {
        if (view is TextView) {
            view.setTextColor(color)
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyDialogListTextColor(view.getChildAt(i), color)
            }
        }
    }

    private class ThemedDialogListAdapter(
        private val delegate: ListAdapter,
        private val itemTextColor: Int,
    ) : ListAdapter by delegate, WrapperListAdapter {
        override fun getWrappedAdapter(): ListAdapter = delegate

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = delegate.getView(position, convertView, parent)
            applyDialogListTextColor(view, itemTextColor)
            return view
        }
    }

    /** 统一弹窗视觉系统：适配亮/暗双主题面板、列表项对比度、加粗标题与品牌主按钮。 */
    fun styleDialog(dialog: AlertDialog): AlertDialog {
        val context = dialog.context
        dialog.window?.apply {
            setBackgroundDrawable(roundedBg(bgCard, 16, context, border, 1))
            setDimAmount(if (isDark) 0.74f else 0.52f)
        }
        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) {
            dialog.findViewById<TextView>(titleId)?.apply {
                setTextColor(textPrimary)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
            }
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(textSecondary)
            textSize = 14f
            setLineSpacing(dp(context, 3).toFloat(), 1.25f)
        }
        dialog.listView?.let { listView ->
            listView.cacheColorHint = Color.TRANSPARENT
            listView.divider = ColorDrawable(dividerColor)
            listView.dividerHeight = dp(context, 1).coerceAtLeast(1)
            val original = listView.adapter
            if (original != null) {
                val base = if (original is ThemedDialogListAdapter) original.getWrappedAdapter() else original
                val checked = listView.checkedItemPositions?.clone()
                listView.adapter = ThemedDialogListAdapter(base, textPrimary)
                if (checked != null) {
                    for (i in 0 until checked.size()) {
                        if (checked.valueAt(i)) listView.setItemChecked(checked.keyAt(i), true)
                    }
                }
            }
            for (i in 0 until listView.childCount) {
                applyDialogListTextColor(listView.getChildAt(i), textPrimary)
            }
        }
        fun panel(name: String): View? {
            val id = context.resources.getIdentifier(name, "id", "android")
            return if (id == 0) null else dialog.findViewById(id)
        }
        panel("parentPanel")?.apply {
            background = roundedBg(bgCard, 16, context, border, 1)
            for (part in listOf("topPanel", "contentPanel", "customPanel", "buttonPanel")) {
                panel(part)?.background = null
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = coralGradientBg(10, context)
            setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8))
        }
        listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { which ->
            dialog.getButton(which)?.apply {
                isAllCaps = false
                setTextColor(textSecondary)
                background = roundedBg(bgSurface, 10, context, border, 1)
                setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            }
        }
        return dialog
    }

    fun showDialog(builder: AlertDialog.Builder): AlertDialog =
        builder.create().also {
            it.show()
            styleDialog(it)
        }

    fun glassPill(
        context: Context,
        label: String,
        fillColor: Int = 0x6612151E,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = roundedBg(fillColor, 18, context, 0x28FFFFFF)
        val h = dp(context, 11)
        val v = dp(context, 6)
        setPadding(h, v, h, v)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { onClick() }
    }

    fun chip(
        context: Context,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        textSize = 13f
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        gravity = Gravity.CENTER
        setTextColor(if (selected) Color.WHITE else textSecondary)
        val baseBg = if (selected) coralGradientBg(18, context) else roundedBg(bgSurface, 18, context, border)
        background = ripple(context, baseBg, 18, lightMask = selected)
        val h = dp(context, 14)
        val v = dp(context, 8)
        setPadding(h, v, h, v)
        minimumHeight = dp(context, 36)
        isSingleLine = true
        setOnClickListener { onClick() }
    }

    fun divider(context: Context): View = View(context).apply {
        setBackgroundColor(dividerColor)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, 1).coerceAtLeast(1),
        )
    }
}

/**
 * 内存有界图片异步加载器：支持同 URL 请求合并、按尺寸缓存与取消订阅。
 */
internal class MobileImageLoader(http: OkHttpClient, context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "hg-mobile-img").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
    // 仅后台首次请求创建磁盘缓存，遵循 HTTP 缓存头。
    private val client by lazy {
        http.newBuilder().cache(okhttp3.Cache(java.io.File(context.cacheDir, "covers"), 64L shl 20)).build()
    }
    private data class Key(val url: String, val width: Int, val height: Int)
    private class Target(val key: Key, view: ImageView) {
        val ref = WeakReference(view)
    }
    private val cache = object : LruCache<Key, Bitmap>((Runtime.getRuntime().maxMemory() / 12)
        .coerceIn(4L shl 20, 32L shl 20).toInt()) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    // 主线程管理订阅，工作线程仅接收尺寸快照。同一原图同时服务头像、海报与背景。
    private val flights = mutableMapOf<String, Flight>()
    private inner class Flight(val url: String) : Runnable {
        val targets = mutableListOf<Target>()
        @Volatile var sizes = emptySet<Key>()
        @Volatile var call: okhttp3.Call? = null
        @Volatile var cancelled = false
        override fun run() {
            if (cancelled) return
            val bytes = runCatching {
                val request = client.newCall(Request.Builder().url(url).build())
                call = request
                if (cancelled) return
                request.execute().use { response ->
                    val body = response.body ?: return@use null
                    val limit = 4L shl 20
                    if (!response.isSuccessful || body.contentLength() > limit || body.source().request(limit + 1)) null
                    else body.bytes()
                }
            }.getOrNull()
            val decoded = mutableMapOf<Key, Bitmap?>()
            if (bytes != null) {
                for (key in sizes) {
                    if (cancelled) return
                    decoded[key] = runCatching { decode(bytes, key) }.getOrNull()
                }
            }
            main.post {
                if (flights[url] !== this) return@post
                flights.remove(url)
                decoded.forEach { (key, bmp) -> if (bmp != null) cache.put(key, bmp) }
                for (target in targets) {
                    val view = target.ref.get() ?: continue
                    if (view.tag !== target) continue
                    val key = target.key
                    val bmp = decoded[key]
                    if (bmp != null) view.setImageBitmap(bmp)
                    else {
                        view.tag = null
                        if (bytes != null && key !in decoded) load(view, url, key.width, key.height)
                    }
                }
            }
        }
    }

    fun load(view: ImageView, url: String, targetWidth: Int = 420, targetHeight: Int = 560) {
        val key = Key(url, targetWidth.coerceIn(1, 2048), targetHeight.coerceIn(1, 2048))
        if ((view.tag as? Target)?.key == key) return
        clear(view)
        if (!url.startsWith("https://") || worker.isShutdown) return
        val target = Target(key, view)
        view.tag = target
        cache.get(key)?.let { view.setImageBitmap(it); return }
        val flight = flights.getOrPut(url) { Flight(url) }
        flight.targets += target
        flight.sizes = flight.sizes + key
        if (flight.targets.size == 1) {
            try {
                worker.execute(flight)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                flights.remove(url)
                view.tag = null
            }
        }
    }

    fun clear(view: ImageView) {
        val old = view.tag as? Target
        view.tag = null
        view.setImageDrawable(null)
        if (old == null) return
        val flight = flights[old.key.url] ?: return
        flight.targets.removeAll { it === old || it.ref.get() == null }
        flight.sizes = flight.targets.mapTo(hashSetOf()) { it.key }
        if (flight.targets.isEmpty()) {
            flights.remove(flight.url)
            flight.cancelled = true
            worker.remove(flight)
            flight.call?.cancel()
        }
    }

    private fun decode(bytes: ByteArray, key: Key): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > 2048 || h / sample > 2048 || (w / sample).toLong() * (h / sample) > 2_000_000 ||
            (w / sample / 2 >= key.width && h / sample / 2 >= key.height)) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }

    fun trim() = cache.evictAll()

    fun shutdown() {
        flights.values.forEach { it.cancelled = true; it.call?.cancel() }
        flights.clear()
        worker.shutdownNow()
        main.removeCallbacksAndMessages(null)
        trim()
    }
}

/** 复刻哔哩哔哩安卓端双列圆角视频卡：白底/暗底圆角卡片 + 顶部高清封面 + 底部渐变集数角标 + 清晰两行标题与分类行。 */
internal class MobilePoster(context: Context) : LinearLayout(context) {
    val cover = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    val title = TextView(context)
    val meta = TextView(context)
    val badge = TextView(context)
    val tags = TextView(context)
    private val frame = FrameLayout(context)
    private val cardBody = LinearLayout(context).apply { orientation = VERTICAL }
    private fun dp(n: Int) = MobileStyle.dp(context, n)

    init {
        orientation = VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        cardBody.background = MobileStyle.roundedBg(MobileStyle.bgCard, 10, context, MobileStyle.border, 1)
        cardBody.clipToOutline = true
        if (!MobileStyle.isDark) cardBody.elevation = dp(2).toFloat()

        frame.setBackgroundColor(MobileStyle.bgSurface)
        frame.addView(cover, FrameLayout.LayoutParams(-1, -1))
        frame.addView(View(context).apply {
            background = MobileStyle.gradientBg(Color.TRANSPARENT, 0xCC0A0C12.toInt())
        }, FrameLayout.LayoutParams(-1, dp(38), Gravity.BOTTOM))
        meta.setPadding(dp(8), 0, dp(8), dp(6))
        meta.setTextColor(Color.WHITE)
        meta.textSize = 12f
        meta.maxLines = 1
        meta.ellipsize = TextUtils.TruncateAt.END
        badge.background = MobileStyle.roundedBg(MobileStyle.accentStart, 6, context)
        badge.setPadding(dp(6), dp(2), dp(6), dp(2))
        badge.setTextColor(Color.WHITE)
        badge.textSize = 11f
        badge.typeface = Typeface.DEFAULT_BOLD
        badge.maxLines = 1
        frame.addView(meta, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        frame.addView(
            badge,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(6), dp(6), 0, 0)
            },
        )
        cardBody.addView(frame, LayoutParams(-1, dp(160)))

        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        title.textSize = 14f
        title.maxLines = 2
        title.minLines = 2
        title.setLineSpacing(dp(2).toFloat(), 1f)
        title.setTextColor(MobileStyle.textPrimary)
        title.typeface = Typeface.DEFAULT_BOLD
        title.ellipsize = TextUtils.TruncateAt.END

        tags.textSize = 12f
        tags.maxLines = 1
        tags.setTextColor(MobileStyle.textMuted)
        tags.ellipsize = TextUtils.TruncateAt.END
        tags.setPadding(0, dp(4), 0, 0)

        info.addView(title)
        info.addView(tags)
        cardBody.addView(info, LayoutParams(-1, -2))
        addView(cardBody, LayoutParams(-1, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        if (width > 0) frame.layoutParams.height = (width * 1.18f).toInt()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(runtime: MobileRuntime, series: Series, top: String?, bottom: String?) {
        title.text = series.title
        meta.text = bottom.orEmpty().ifBlank { series.badge.ifBlank { "热门短剧" } }
        badge.text = top
        badge.visibility = if (top.isNullOrBlank()) GONE else VISIBLE
        tags.text = series.tags
        tags.visibility = if (series.tags.isBlank()) GONE else VISIBLE
        runtime.images.load(cover, series.cover, 420, 520)
    }
}

/** 横向详情卡共用固定结构，绑定时重置所有可选标签与操作。 */
internal class MobileMediaCard(context: Context) : LinearLayout(context) {
    val cover = ImageView(context)
    val title = TextView(context)
    val chip = TextView(context)
    val detail = TextView(context)
    val primary = MobileStyle.button(context, "", true) {}
    val secondary = MobileStyle.button(context, "") {}
    private val actions = LinearLayout(context)
    private fun dp(n: Int) = MobileStyle.dp(context, n)

    init {
        gravity = Gravity.CENTER_VERTICAL
        background = MobileStyle.roundedBg(MobileStyle.bgCard, 12, context, MobileStyle.border)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        cover.scaleType = ImageView.ScaleType.CENTER_CROP
        cover.background = MobileStyle.roundedBg(MobileStyle.bgSurface, 8, context)
        cover.clipToOutline = true
        addView(cover, LayoutParams(dp(78), dp(104)).apply { marginEnd = dp(12) })
        val info = LinearLayout(context).apply { orientation = VERTICAL }
        addView(info, LayoutParams(0, -2, 1f))
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(MobileStyle.textPrimary)
        title.textSize = 15f
        detail.setTextColor(MobileStyle.textSecondary)
        detail.textSize = 12f
        chip.textSize = 12f
        for (label in listOf(title, chip, detail)) {
            label.maxLines = if (label === chip) 1 else 2
            label.ellipsize = TextUtils.TruncateAt.END
            info.addView(label)
        }
        for (button in listOf(primary, secondary)) {
            button.textSize = 12f
            button.setPadding(dp(10), dp(5), dp(10), dp(5))
            actions.addView(button, LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        info.addView(actions, LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    fun bind(runtime: MobileRuntime, series: Series, subtitle: String, status: String,
             first: String?, second: String? = null, color: Int = MobileStyle.accent) {
        runtime.images.load(cover, series.cover, 240, 320)
        title.text = series.title
        detail.text = subtitle
        detail.visibility = if (subtitle.isBlank()) GONE else VISIBLE
        chip.text = status
        chip.setTextColor(color)
        chip.visibility = if (status.isBlank()) GONE else VISIBLE
        primary.text = first
        secondary.text = second
        primary.visibility = if (first == null) GONE else VISIBLE
        secondary.visibility = if (second == null) GONE else VISIBLE
        actions.visibility = if (first == null && second == null) GONE else VISIBLE
    }
}
