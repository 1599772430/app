package com.zeroclear.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

data class OverlayModel(
    val options: List<BoardOption>,
    val targets: List<BoardTarget>,
    val plan: PlanResult,
    val computing: Boolean,
    val capturing: Boolean,
    val paused: Boolean,
    val manualOverride: Boolean,
    val completedCount: Int,
    val scanStatus: String
) {
    companion object {
        fun from(s: AppUiState): OverlayModel = OverlayModel(
            options = s.options,
            targets = s.targets,
            plan = s.plan,
            computing = s.computing,
            capturing = s.capturing,
            paused = s.paused,
            manualOverride = s.manualOverride,
            completedCount = s.completedArchive.size,
            scanStatus = s.scanStatus
        )
    }
}

/**
 * Interactive, draggable guidance window. It is intentionally NOT touch-through:
 * its buttons consume clicks while every pixel outside the panel still reaches the
 * game underneath.
 */
class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private var panelView: OverlayPanelView? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collapsed = false
    private var dragInitialX = 0
    private var dragInitialY = 0
    private var added = false
    private var panelScale = 0.86f
    private var sizeIndex = 0
    private var collectorJob: Job? = null
    private val panelScales = floatArrayOf(0.86f, 1.0f, 1.14f)

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (!Settings.canDrawOverlays(this)) {
            ZeroClearStore.setOverlayRunning(false)
            stopSelf()
            return
        }
        addPanel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!added) {
            if (!Settings.canDrawOverlays(this)) {
                ZeroClearStore.setOverlayRunning(false)
                stopSelf()
                return START_NOT_STICKY
            }
            addPanel()
        }
        if (intent?.action == ACTION_SHOW) setCollapsed(false)
        return START_STICKY
    }

    private fun addPanel(): Boolean {
        collectorJob?.cancel()
        if (added) {
            try {
                windowManager.removeView(panelView)
            } catch (_: Throwable) {
            }
            added = false
        }
        val view = OverlayPanelView(scaledContext(panelScale))
        view.setCollapsed(collapsed)
        view.onDragStart = {
            params?.let {
                dragInitialX = it.x
                dragInitialY = it.y
            }
        }
        view.onDrag = { dx, dy -> moveBy(dx, dy) }
        view.onDragEnd = { updateBounds() }
        view.onResize = { cyclePanelSize() }
        view.onCollapseToggle = { setCollapsed(!collapsed) }
        view.onClose = { stopSelf() }
        view.onCompleteStep = { ZeroClearStore.completeCurrentStep() }
        view.onPauseToggle = {
            if (!ZeroClearStore.state.value.capturing) {
                openApp("home", startCapture = true)
            } else {
                val action = if (ZeroClearStore.state.value.paused) CaptureService.ACTION_RESUME else CaptureService.ACTION_PAUSE
                CaptureService.sendAction(this, action)
            }
        }
        view.onScanNow = {
            if (!ZeroClearStore.state.value.capturing) {
                openApp("home", startCapture = true)
            } else {
                CaptureService.requestScan()
            }
        }
        view.onOpenEditor = {
            openApp("recognition", startCapture = false, reopenOverlay = true)
            stopSelf()
        }

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val p = WindowManager.LayoutParams(
            expandedWidth(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Gravity.CENTER_HORIZONTAL avoids vendor (MIUI) asymmetric offsets
            // that appear when an overlay is positioned from the left edge.
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            // Keep the default compact panel inside the top area (which contains
            // ignored small target balls/timer), leaving the giant target and the
            // bottom tile grid visible underneath on the calibrated 20:9 layout.
            y = dp(12)
        }
        params = p
        panelView = view
        return try {
            windowManager.addView(view, p)
            added = true
            ZeroClearStore.setOverlayRunning(true)
            view.render(OverlayModel.from(ZeroClearStore.state.value))
            view.post { updateBounds() }
            collectorJob = scope.launch {
                ZeroClearStore.state
                    .map { OverlayModel.from(it) }
                    .distinctUntilChanged()
                    .collect { model ->
                        panelView?.render(model)
                        panelView?.post {
                            updateBounds()
                            keepInsideScreen()
                        }
                    }
            }
            true
        } catch (t: Throwable) {
            Log.w("ZeroClear", "Overlay add failed", t)
            ZeroClearStore.setOverlayRunning(false)
            panelView = null
            stopSelf()
            false
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    private fun expandedWidth(): Int {
        val (w, _) = screenSize()
        val base = minOf(w - dp(24), dp(372)).coerceAtLeast(dp(280))
        return minOf((base * panelScale).roundToInt(), w - dp(12))
    }

    /**
     * A density-adjusted context scales padding, glyph size and touch targets
     * together, so resizing is a real layout resize rather than a clipped bitmap.
     */
    private fun scaledContext(scale: Float): Context {
        val configuration = Configuration(resources.configuration)
        configuration.densityDpi = (configuration.densityDpi * scale).roundToInt().coerceAtLeast(120)
        return createConfigurationContext(configuration)
    }

    private fun cyclePanelSize() {
        sizeIndex = (sizeIndex + 1) % panelScales.size
        panelScale = panelScales[sizeIndex]
        if (!added) {
            panelView = null
            return
        }
        // addPanel reuses the current collapsed/open intent; resizing starts from
        // the centered position so it never jumps partially off-screen.
        addPanel()
    }

    private fun setCollapsed(value: Boolean) {
        collapsed = value
        panelView?.setCollapsed(value)
        val p = params ?: return
        p.width = if (value) WindowManager.LayoutParams.WRAP_CONTENT else expandedWidth()
        // Re-center when expanding/collapsing; dragging is relative from here.
        p.x = 0
        params = p
        try {
            windowManager.updateViewLayout(panelView, p)
        } catch (_: Throwable) {
        }
        panelView?.post {
            keepInsideScreen()
            updateBounds()
        }
    }

    private fun moveBy(dx: Float, dy: Float) {
        val p = params ?: return
        val view = panelView ?: return
        val (w, h) = screenSize()
        val halfRange = ((w - view.width).coerceAtLeast(0) / 2)
        p.x = (dragInitialX + dx.toInt()).coerceIn(-halfRange, halfRange)
        p.y = (dragInitialY + dy.toInt()).coerceIn(dp(24), (h - view.height - dp(24)).coerceAtLeast(dp(24)))
        params = p
        try {
            windowManager.updateViewLayout(view, p)
            updateBounds()
        } catch (_: Throwable) {
        }
    }

    private fun keepInsideScreen() {
        val p = params ?: return
        val view = panelView ?: return
        val (w, h) = screenSize()
        val halfRange = ((w - view.width).coerceAtLeast(0) / 2)
        val maxY = (h - view.height - dp(24)).coerceAtLeast(dp(24))
        val nx = p.x.coerceIn(-halfRange, halfRange)
        val ny = p.y.coerceIn(dp(24), maxY)
        if (nx != p.x || ny != p.y) {
            p.x = nx
            p.y = ny
            params = p
            try {
                windowManager.updateViewLayout(view, p)
            } catch (_: Throwable) {
            }
        }
    }

    private fun updateBounds() {
        val view = panelView ?: return
        if (!added || view.width <= 0 || view.height <= 0) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        currentBounds = Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    private fun openApp(page: String, startCapture: Boolean, reopenOverlay: Boolean = false) {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(MainActivity.EXTRA_PAGE, page)
            putExtra(MainActivity.EXTRA_START_CAPTURE, startCapture)
            putExtra(MainActivity.EXTRA_REOPEN_OVERLAY, reopenOverlay)
        }
        try {
            startActivity(i)
        } catch (t: Throwable) {
            Log.w("ZeroClear", "Unable to open editor from overlay", t)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        panelView?.post {
            keepInsideScreen()
            if (!collapsed) setCollapsed(false)
            updateBounds()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        if (added) {
            try {
                windowManager.removeView(panelView)
            } catch (_: Throwable) {
            }
        }
        added = false
        panelView = null
        currentBounds = null
        ZeroClearStore.setOverlayRunning(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_SHOW = "com.zeroclear.app.action.SHOW_OVERLAY"

        @Volatile
        private var currentBounds: Rect? = null

        fun windowBounds(): Rect? = currentBounds?.let { Rect(it) }
    }
}

/**
 * Programmatic view for the floating panel. Header/drag regions are separated from
 * buttons so clicking a control never starts a drag by accident.
 */
class OverlayPanelView(context: Context) : LinearLayout(context) {
    var onDragStart: (() -> Unit)? = null
    var onDrag: ((Float, Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null
    var onResize: (() -> Unit)? = null
    var onCollapseToggle: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onCompleteStep: (() -> Unit)? = null
    var onPauseToggle: (() -> Unit)? = null
    var onScanNow: (() -> Unit)? = null
    var onOpenEditor: (() -> Unit)? = null

    private val collapsedBar: LinearLayout
    private val expanded: LinearLayout
    private val collapsedText: TextView
    private val targetHolder: LinearLayout
    private val progressText: TextView
    private val statusLine: TextView
    private val operateLabel: TextView
    private val useContainer: LinearLayout
    private val resultText: TextView
    private val completeButton: TextView
    private val hintText: TextView
    private val pauseButton: TextView
    private val scanButton: TextView
    private val planToggle: TextView
    private val modifyButton: TextView
    private val planContainer: LinearLayout
    private val remainingContainer: FlowLayout
    private val footerText: TextView

    private var showPlan = false
    private var lastModel: OverlayModel? = null

    init {
        orientation = VERTICAL
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        background = context.rounded(0xF20B1424.toInt(), 20f, 0xFF355E86.toInt(), 1f)
        elevation = context.dp(10).toFloat()
        clipToOutline = true

        collapsedBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val collapsedDrag = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), context.dp(6), context.dp(8), context.dp(6))
        }
        collapsedDrag.addView(dotView(context))
        collapsedText = context.textView("ZeroClear", 14f, Zc.TEXT, bold = true).apply {
            setPadding(context.dp(8), 0, 0, 0)
        }
        collapsedDrag.addView(collapsedText)
        attachDrag(collapsedDrag)
        collapsedBar.addView(collapsedDrag, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val expand = smallIconButton("▸")
        expand.contentDescription = "展开悬浮指导面板"
        expand.setOnClickListener { onCollapseToggle?.invoke() }
        collapsedBar.addView(expand)
        val collapsedResize = smallIconButton("↔")
        collapsedResize.contentDescription = "切换悬浮窗大小"
        collapsedResize.setOnClickListener { onResize?.invoke() }
        collapsedBar.addView(collapsedResize)
        addView(collapsedBar)

        expanded = LinearLayout(context).apply { orientation = VERTICAL }
        addView(expanded)

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dragArea = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(2), context.dp(4), context.dp(2), context.dp(6))
        }
        dragArea.addView(dotView(context))
        dragArea.addView(context.textView("ZeroClear", 16f, Zc.TEXT, bold = true).apply {
            setPadding(context.dp(8), 0, context.dp(7), 0)
            letterSpacing = 0.03f
        })
        dragArea.addView(context.textView("直观指导", 11f, Zc.CYAN).apply {
            setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
            background = context.rounded(0xFF102B3A.toInt(), 8f)
        })
        attachDrag(dragArea)
        header.addView(dragArea, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val resize = smallIconButton("↔")
        resize.contentDescription = "切换悬浮窗大小"
        resize.setOnClickListener { onResize?.invoke() }
        header.addView(resize)
        val collapse = smallIconButton("▾")
        collapse.contentDescription = "收起悬浮指导面板"
        collapse.setOnClickListener { onCollapseToggle?.invoke() }
        header.addView(collapse)
        val close = smallIconButton("×", danger = true)
        close.contentDescription = "隐藏悬浮指导面板"
        close.setOnClickListener { onClose?.invoke() }
        header.addView(close)
        expanded.addView(header)

        val targetRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(4), 0, context.dp(4))
        }
        targetHolder = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        targetRow.addView(targetHolder)
        val progressColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(14), 0, 0, 0)
        }
        progressColumn.addView(context.textView("待处理", 11f, Zc.MUTED))
        progressText = context.textView("0 · 已完成 0", 15f, Zc.TEXT, bold = true)
        progressColumn.addView(progressText)
        targetRow.addView(progressColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        expanded.addView(targetRow)

        statusLine = context.textView("等待识别", 12f, Zc.MUTED).apply {
            setPadding(0, context.dp(2), 0, context.dp(8))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        expanded.addView(statusLine)

        val stepCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = context.rounded(0xFF0C1829.toInt(), 14f, 0xFF203753.toInt(), 1f)
        }
        operateLabel = context.textView("操作步骤", 11f, Zc.MUTED, bold = true)
        stepCard.addView(operateLabel)
        useContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, context.dp(6), 0, 0)
        }
        stepCard.addView(useContainer)
        resultText = context.textView("结果：0", 14f, Zc.GREEN, bold = true).apply {
            setPadding(0, context.dp(8), 0, 0)
        }
        stepCard.addView(resultText)
        expanded.addView(stepCard)

        completeButton = overlayButton("完成这一步", primary = true).apply {
            setOnClickListener { onCompleteStep?.invoke() }
        }
        expanded.addView(completeButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })

        hintText = context.textView(
            "在游戏里按方案点击数字牌；画面变化后会自动识别并重新规划。",
            11f,
            Zc.MUTED
        ).apply {
            setPadding(context.dp(2), context.dp(6), context.dp(2), context.dp(8))
        }

        val controls = LinearLayout(context).apply { orientation = HORIZONTAL }
        pauseButton = overlayButton("暂停识别").apply { setOnClickListener { onPauseToggle?.invoke() } }
        scanButton = overlayButton("立即识别").apply { setOnClickListener { onScanNow?.invoke() } }
        controls.addView(pauseButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = context.dp(4)
        })
        controls.addView(scanButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = context.dp(4)
        })
        expanded.addView(controls)

        val utility = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(8), 0, 0)
        }
        planToggle = context.textView("查看完整计划 ▾", 13f, Zc.CYAN, bold = true).apply {
            setPadding(context.dp(2), context.dp(7), context.dp(6), context.dp(7))
            setOnClickListener {
                showPlan = !showPlan
                planContainer.visibility = if (showPlan) VISIBLE else GONE
                planToggle.text = if (showPlan) "收起完整计划 ▴" else "查看完整计划 ▾"
                rebuildPlan()
            }
        }
        utility.addView(planToggle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        modifyButton = context.textView("核对/修改", 13f, Zc.TEXT, bold = true).apply {
            setPadding(context.dp(10), context.dp(7), context.dp(10), context.dp(7))
            background = context.rounded(Zc.CARD_ALT, 9f, Zc.BORDER, 1f)
            setOnClickListener { onOpenEditor?.invoke() }
        }
        utility.addView(modifyButton)
        expanded.addView(utility)

        planContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(4))
            visibility = GONE
        }
        expanded.addView(planContainer)

        remainingContainer = FlowLayout(context).apply {
            horizontalSpacing = context.dp(6)
            verticalSpacing = context.dp(6)
        }

        footerText = context.textView("", 11f, Zc.MUTED).apply {
            setPadding(0, context.dp(8), 0, 0)
            maxLines = 2
        }
        expanded.addView(footerText)
    }

    fun setCollapsed(collapsed: Boolean) {
        collapsedBar.visibility = if (collapsed) VISIBLE else GONE
        expanded.visibility = if (collapsed) GONE else VISIBLE
    }

    fun render(model: OverlayModel) {
        lastModel = model
        val step = model.plan.steps.firstOrNull()
        val targetValue = step?.targetValue ?: model.targets.firstOrNull()?.value

        targetHolder.removeAllViews()
        if (targetValue != null) {
            targetHolder.addView(context.valueChip(targetValue, large = true))
        } else {
            targetHolder.addView(context.textView("—", 30f, Zc.MUTED, bold = true).apply {
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                background = context.rounded(Zc.CARD_ALT, 16f)
            })
        }
        progressText.text = "待处理 ${model.targets.size} · 已完成 ${model.completedCount}"
        collapsedText.text = when {
            targetValue != null -> "ZeroClear · ${signed(targetValue)}"
            model.completedCount > 0 -> "ZeroClear · 已完成"
            else -> "ZeroClear · 待识别"
        }

        statusLine.text = when {
            model.manualOverride -> "手动数据生效中 · 自动识别暂不覆盖"
            model.computing -> "正在全局规划…"
            !model.capturing -> "识别未启动 · 点「开始识别」授权录屏"
            model.paused -> "识别已暂停 · 点「恢复识别」继续"
            else -> model.scanStatus
        }

        useContainer.removeAllViews()
        if (step != null) {
            operateLabel.text = "本步使用"
            resultText.visibility = VISIBLE
            step.uses.forEach { use ->
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, context.dp(3), 0, context.dp(3))
                }
                row.addView(context.valueChip(use.value))
                row.addView(context.textView("×${use.count}", 14f, Zc.TEXT, bold = true).apply {
                    setPadding(context.dp(8), 0, 0, 0)
                })
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                useContainer.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            completeButton.isEnabled = true
            completeButton.alpha = 1f
        } else {
            operateLabel.text = "当前步骤"
            resultText.visibility = GONE
            useContainer.addView(context.textView(noStepMessage(model), 13f, Zc.MUTED).apply {
                setPadding(0, context.dp(3), 0, context.dp(3))
            })
            completeButton.isEnabled = false
            completeButton.alpha = 0.45f
        }

        pauseButton.text = when {
            !model.capturing -> "开始识别"
            model.paused -> "恢复识别"
            else -> "暂停识别"
        }
        scanButton.text = if (model.capturing) "立即识别" else "打开 ZeroClear"

        planContainer.visibility = if (showPlan) VISIBLE else GONE
        planToggle.text = if (showPlan) "收起完整计划 ▴" else "查看完整计划 ▾"
        if (showPlan) rebuildPlan()

        val footer = when {
            model.computing -> "正在搜索全局方案…"
            model.plan.truncated -> "达到搜索上限，结果可能不是穷尽最优"
            else -> ""
        }
        footerText.text = footer
        footerText.visibility = if (footer.isEmpty()) GONE else VISIBLE
    }

    private fun noStepMessage(model: OverlayModel): String = when {
        model.targets.isEmpty() && model.completedCount > 0 -> "本步已完成，等待游戏出现下一个目标"
        model.targets.isEmpty() -> "等待识别当前大号目标与底部数字牌"
        model.plan.uncovered.isNotEmpty() -> "现有数字牌无法凑出零，请核对牌面"
        model.computing -> "正在重新规划…"
        else -> "暂无可用步骤"
    }

    private fun rebuildPlan() {
        val model = lastModel ?: return
        planContainer.removeAllViews()
        if (model.plan.steps.isEmpty() && model.plan.uncovered.isEmpty() && model.completedCount == 0) {
            planContainer.addView(context.textView("暂无完整计划", 12f, Zc.MUTED).apply {
                setPadding(0, context.dp(5), 0, context.dp(5))
            })
            return
        }
        model.plan.steps.take(8).forEachIndexed { index, step ->
            val expression = step.uses.joinToString(" + ") { "${signed(it.value)}×${it.count}" }
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(4), 0, context.dp(4))
            }
            row.addView(context.textView(
                "${index + 1}. 目标 ${signed(step.targetValue)} ← $expression = 0",
                12f,
                Zc.TEXT
            ), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(context.textView(
                if (index == 0) "当前" else "待处理",
                10f,
                if (index == 0) Zc.CYAN else Zc.MUTED,
                bold = true
            ))
            planContainer.addView(row)
        }
        if (model.plan.steps.size > 8) {
            planContainer.addView(context.textView("… 另有 ${model.plan.steps.size - 8} 个步骤，请在 App 内查看", 11f, Zc.MUTED))
        }
        model.plan.uncovered.take(8).forEach { target ->
            planContainer.addView(context.textView("目标 ${signed(target.targetValue)}：数字牌无法凑出零 · 待处理", 12f, Zc.AMBER))
        }
        planContainer.addView(context.textView("已完成 ${model.completedCount} 个目标", 11f, Zc.GREEN, bold = true).apply {
            setPadding(0, context.dp(5), 0, 0)
        })
    }

    private fun optionChip(option: BoardOption): TextView {
        val color = if (option.value < 0) Zc.NEG_DEEP else 0xFF1E55B8.toInt()
        return context.textView(signed(option.value), 12f, Color.WHITE, bold = true).apply {
            setPadding(context.dp(9), context.dp(5), context.dp(9), context.dp(5))
            background = context.rounded(color, 9f)
        }
    }

    private fun dotView(ctx: Context): View = View(ctx).apply {
        background = ctx.rounded(Zc.CYAN, 10f)
        layoutParams = LinearLayout.LayoutParams(ctx.dp(9), ctx.dp(9))
    }

    private fun smallIconButton(label: String, danger: Boolean = false): TextView =
        context.textView(label, 18f, if (danger) Zc.DANGER else Zc.MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            minWidth = context.dp(34)
            minHeight = context.dp(34)
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(6))
            background = context.rounded(if (danger) 0xFF2A1520.toInt() else Zc.CARD_ALT, 10f)
        }

    private fun overlayButton(label: String, primary: Boolean = false): TextView =
        context.textView(label, 14f, if (primary) 0xFF03111C.toInt() else Zc.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(10), context.dp(11), context.dp(10), context.dp(11))
            background = context.rounded(if (primary) Zc.CYAN else Zc.CARD_ALT, 12f, if (primary) Color.TRANSPARENT else Zc.BORDER, 1f)
            isClickable = true
            isFocusable = true
        }

    private fun attachDrag(view: View) {
        var startX = 0f
        var startY = 0f
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    onDragStart?.invoke()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    onDrag?.invoke(event.rawX - startX, event.rawY - startY)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onDragEnd?.invoke()
                    true
                }
                else -> false
            }
        }
    }
}
