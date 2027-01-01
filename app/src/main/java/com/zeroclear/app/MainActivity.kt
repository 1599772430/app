package com.zeroclear.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private lateinit var headerStatus: TextView
    private lateinit var contentHost: FrameLayout
    private lateinit var homePage: ScrollView
    private lateinit var recognitionPage: ScrollView
    private lateinit var planPage: ScrollView
    private lateinit var historyPage: ScrollView
    private val navItems = mutableListOf<NavItem>()
    private var currentPage = PAGE_HOME

    // Home
    private lateinit var homeStatusTitle: TextView
    private lateinit var homeStatusDetail: TextView
    private lateinit var homePrimary: TextView
    private lateinit var homeStopButton: TextView
    private lateinit var homeHideOverlayButton: TextView
    private lateinit var homeManualButton: TextView
    private lateinit var homeTargetHolder: LinearLayout
    private lateinit var homeTargetSummary: TextView
    private lateinit var homeOverlaySummary: TextView
    private lateinit var homeSettingsSummary: TextView
    private lateinit var homeStep1Status: TextView
    private lateinit var homeStep2Status: TextView
    private lateinit var homeStep3Status: TextView
    private var homeTargetSignature: String? = null

    // Recognition
    private lateinit var recStatus: TextView
    private lateinit var recLastScan: TextView
    private lateinit var recManualState: TextView
    private lateinit var recTargetFlow: FlowLayout
    private lateinit var recNegativeFlow: FlowLayout
    private lateinit var recPositiveFlow: FlowLayout
    private lateinit var negativeOptionsField: EditText
    private lateinit var positiveOptionsField: EditText
    private lateinit var negativeTargetsField: EditText
    private lateinit var positiveTargetsField: EditText
    private val manualFields = mutableListOf<EditText>()
    private var isPopulatingFields = false
    private var fieldsDirty = false
    private var lastFieldBoardSignature: String? = null
    private var recPreviewSignature: String? = null

    // Plan
    private lateinit var planStatusTitle: TextView
    private lateinit var planStatusDetail: TextView
    private lateinit var planProgress: ProgressBar
    private lateinit var planProgressText: TextView
    private lateinit var planStats: TextView
    private lateinit var planRecalcButton: TextView
    private lateinit var planScanButton: TextView
    private lateinit var planDynamic: LinearLayout
    private var planRenderSignature: String? = null

    // History
    private lateinit var historyContainer: LinearLayout
    private lateinit var historyClearButton: TextView
    private var historySignature: String? = null

    private var pendingStartAfterOverlay = false
    private var reopenOverlayOnLeave = false

    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        maybeContinuePendingStart()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestProjectionConsent()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "未授权屏幕录制，无法读取游戏画面", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val service = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, result.resultCode)
            putExtra(CaptureService.EXTRA_DATA, data)
        }
        try {
            ContextCompat.startForegroundService(this, service)
            ensureOverlayService()
            Toast.makeText(this, "识别已启动，悬浮指导窗会持续显示", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "启动录屏服务失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        buildUi()
        attachManualFieldWatchers()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ZeroClearStore.state.collect { render(it) }
            }
        }
        handleIntentExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        maybeContinuePendingStart()
    }

    override fun onStart() {
        super.onStart()
        ZeroClearStore.setOwnAppForeground(true)
    }

    override fun onStop() {
        ZeroClearStore.setOwnAppForeground(false)
        if (ZeroClearStore.state.value.capturing && !ZeroClearStore.state.value.paused) {
            CaptureService.requestScan()
        }
        if (reopenOverlayOnLeave) {
            reopenOverlayOnLeave = false
            if (ZeroClearStore.state.value.capturing && Settings.canDrawOverlays(this)) {
                ensureOverlayService()
            }
        }
        super.onStop()
    }

    private fun handleIntentExtras(intent: Intent?) {
        if (intent == null) return
        val page = intent.getStringExtra(EXTRA_PAGE)
        if (page != null && page in ALL_PAGES) selectPage(page)
        if (intent.getBooleanExtra(EXTRA_START_CAPTURE, false)) {
            intent.removeExtra(EXTRA_START_CAPTURE)
            root.post { requestStartFlow() }
        }
        if (intent.getBooleanExtra(EXTRA_REOPEN_OVERLAY, false)) {
            intent.removeExtra(EXTRA_REOPEN_OVERLAY)
            reopenOverlayOnLeave = true
        }
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF091426.toInt(), Zc.BG, 0xFF050811.toInt())
            )
        }
        setContentView(root)
        root.addView(buildHeader(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        contentHost = FrameLayout(this)
        root.addView(contentHost, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        buildHomePage()
        buildRecognitionPage()
        buildPlanPage()
        buildHistoryPage()
        contentHost.addView(homePage, matchFrame())
        contentHost.addView(recognitionPage, matchFrame())
        contentHost.addView(planPage, matchFrame())
        contentHost.addView(historyPage, matchFrame())

        root.addView(View(this).apply { setBackgroundColor(Zc.BORDER) }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1
        ))
        root.addView(buildBottomNav(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        selectPage(PAGE_HOME)
    }

    private fun matchFrame(): FrameLayout.LayoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
    )

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val logo = textView("Ø", 22f, 0xFF03111C.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Zc.CYAN, 13f)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        header.addView(logo)
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titles.addView(textView("ZeroClear", 22f, Zc.TEXT, bold = true).apply { letterSpacing = 0.04f })
        titles.addView(textView("消零助手 · 只看当前大目标", 11f, Zc.MUTED).apply {
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headerStatus = statusPill("待机", Zc.MUTED)
        header.addView(headerStatus)
        return header
    }

    private fun buildBottomNav(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = rounded(0xF20A1322.toInt(), 0f)
        }
        val pages = listOf(
            PAGE_HOME to "首页",
            PAGE_RECOGNITION to "识别",
            PAGE_PLAN to "方案",
            PAGE_HISTORY to "历史"
        )
        pages.forEach { (page, label) ->
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, dp(3))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectPage(page) }
            }
            val indicator = View(this).apply {
                background = rounded(Zc.CYAN, 2f)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(3))
            }
            container.addView(indicator)
            val text = textView(label, 12f, Zc.MUTED, bold = true).apply {
                setPadding(0, dp(6), 0, dp(2))
            }
            container.addView(text)
            container.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            bar.addView(container)
            navItems += NavItem(page, container, text, indicator)
        }
        return bar
    }

    private fun selectPage(page: String) {
        currentPage = page
        homePage.visibility = if (page == PAGE_HOME) View.VISIBLE else View.GONE
        recognitionPage.visibility = if (page == PAGE_RECOGNITION) View.VISIBLE else View.GONE
        planPage.visibility = if (page == PAGE_PLAN) View.VISIBLE else View.GONE
        historyPage.visibility = if (page == PAGE_HISTORY) View.VISIBLE else View.GONE
        navItems.forEach { item ->
            val selected = item.page == page
            item.label.setTextColor(if (selected) Zc.CYAN else Zc.MUTED)
            item.label.setTypeface(Typeface.create("sans-serif", if (selected) Typeface.BOLD else Typeface.NORMAL))
            item.indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            item.container.background = if (selected) rounded(0x221A6A88, 12f) else null
        }
        if (page == PAGE_RECOGNITION) {
            syncFieldsIfNeeded(ZeroClearStore.state.value)
        }
        contentHost.requestLayout()
    }

    // ---------------------------------------------------------------------
    // Home
    // ---------------------------------------------------------------------

    private fun buildHomePage() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(28))
        }
        scroll.addView(col)
        homePage = scroll

        val hero = card(18).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF14263D.toInt(), 0xFF0E192A.toInt(), 0xFF111B2D.toInt())
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0xFF2A4C6A.toInt())
            }
        }
        hero.addView(SectionTitle(this, "实时指导"))
        homeStatusTitle = textView("准备就绪", 25f, Zc.TEXT, bold = true)
        hero.addRow(homeStatusTitle, dp(7), dp(5))
        homeStatusDetail = textView("", 13f, Zc.MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        hero.addRow(homeStatusDetail, 0, dp(12))

        val targetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(12))
            background = rounded(0xFF0B1729.toInt(), 14f, 0xFF203957.toInt(), 1f)
        }
        targetRow.setPadding(dp(12), dp(10), dp(12), dp(10))
        targetRow.addView(textView("当前目标", 12f, Zc.MUTED, bold = true))
        homeTargetHolder = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        targetRow.addView(homeTargetHolder, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(10) })
        homeTargetSummary = textView("", 12f, Zc.MUTED).apply {
            gravity = Gravity.END
            setPadding(dp(8), 0, 0, 0)
        }
        targetRow.addView(homeTargetSummary, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        hero.addRow(targetRow, 0, dp(12))

        homePrimary = actionButton("一键开始实时指导", primary = true).apply {
            setOnClickListener { requestStartFlow() }
        }
        hero.addRow(homePrimary, 0, dp(8))

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        homeStopButton = actionButton("停止识别", danger = true).apply {
            setOnClickListener { stopCapture() }
        }
        homeHideOverlayButton = actionButton("隐藏悬浮窗").apply {
            setOnClickListener { stopOverlay() }
        }
        actionRow.addView(homeStopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(4)
        })
        actionRow.addView(homeHideOverlayButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })
        hero.addRow(actionRow, 0, dp(8))

        homeManualButton = actionButton("手动输入 / 修正识别数据").apply {
            setOnClickListener { selectPage(PAGE_RECOGNITION) }
        }
        hero.addRow(homeManualButton, 0, 0)
        col.addRow(hero, 0, dp(14))

        val flow = card(16)
        flow.addView(SectionTitle(this, "三步开始"))
        flow.addView(textView("识别只在本机运行。进入游戏后，悬浮窗仍可拖动、暂停和切换步骤。", 12f, Zc.MUTED).apply {
            setPadding(0, dp(6), 0, dp(2))
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        homeStep1Status = addFlowStep(
            flow, "1", "授权悬浮窗",
            "允许显示在游戏上层，悬浮窗才能真正出现并接收按钮点击"
        )
        homeStep2Status = addFlowStep(
            flow, "2", "授权屏幕录制",
            "系统会要求确认一次录屏；之后切到游戏仍会由前台服务持续识别"
        )
        homeStep3Status = addFlowStep(
            flow, "3", "打开游戏并操作悬浮窗",
            "悬浮窗会锁定中间大号当前目标，列出应点击的数字牌，并在画面变化后重算"
        )
        col.addRow(flow, 0, dp(14))

        val overlayCard = card(16)
        overlayCard.addView(SectionTitle(this, "当前悬浮窗"))
        homeOverlaySummary = textView("", 13f, Zc.TEXT, bold = true).apply {
            setPadding(0, dp(7), 0, dp(3))
        }
        overlayCard.addView(homeOverlaySummary)
        overlayCard.addView(textView(
            "悬浮窗可拖动、点「↔」切换小/中/大三种尺寸、收起、暂停/恢复识别、立即识别、完成一步、查看完整计划和打开核对页；只有悬浮窗自身区域拦截触摸，其余位置仍可正常点击游戏。",
            12f, Zc.MUTED
        ).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, 0, 0, dp(2))
        })
        col.addRow(overlayCard, 0, dp(14))

        val settingsCard = card(16)
        settingsCard.addView(SectionTitle(this, "识别区域与节奏"))
        homeSettingsSummary = textView("", 12f, Zc.MUTED).apply {
            setPadding(0, dp(7), 0, dp(8))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        settingsCard.addView(homeSettingsSummary)
        val settingsButton = actionButton("调整识别区域").apply {
            setOnClickListener { showSettingsDialog() }
        }
        settingsCard.addRow(settingsButton, 0, 0)
        col.addRow(settingsCard, 0, dp(14))

        val privacy = textView(
            "自动模式已针对这张游戏画面校准：只读中间的大号当前目标和底部的 2×4 数字牌，" +
                "忽略上方待消小球、倒计时与说明文字；画面不会保存或上传，全程没有联网。\n\n" +
                "悬浮窗是操作指导面板，不会替你点击游戏。点「完成这一步」会立即进入下一步规划；实际在游戏里点击后，画面变化也会自动更新方案。",
            12f, Zc.MUTED
        ).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), 0, dp(4), 0)
        }
        col.addRow(privacy, 0, 0)
    }

    private fun addFlowStep(parent: LinearLayout, number: String, title: String, detail: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = textView(number, 13f, Zc.CYAN, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(0xFF10283B.toInt(), 11f, 0xFF2D5C78.toInt(), 1f)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }
        row.addView(badge)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        column.addView(textView(title, 14f, Zc.TEXT, bold = true))
        column.addView(textView(detail, 11f, Zc.MUTED).apply {
            setPadding(0, dp(3), 0, 0)
            setLineSpacing(dp(1).toFloat(), 1f)
        })
        row.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val status = statusPill("待完成", Zc.MUTED)
        row.addView(status)
        parent.addRow(row, dp(11), 0)
        return status
    }

    // ---------------------------------------------------------------------
    // Recognition / manual entry
    // ---------------------------------------------------------------------

    private fun buildRecognitionPage() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(28))
        }
        scroll.addView(col)
        recognitionPage = scroll

        val live = card(16)
        live.addView(SectionTitle(this, "实时识别"))
        recStatus = textView("等待开始", 15f, Zc.TEXT, bold = true).apply {
            setPadding(0, dp(7), 0, dp(3))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        live.addView(recStatus)
        recLastScan = textView("尚未处理画面", 11f, Zc.MUTED)
        live.addView(recLastScan)

        val targetLabel = textView("当前目标（中间最大数字）", 12f, Zc.MUTED, bold = true).apply {
            setPadding(0, dp(12), 0, dp(6))
        }
        live.addView(targetLabel)
        recTargetFlow = FlowLayout(this).apply {
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
        }
        live.addView(recTargetFlow)

        val negLabel = textView("负数可用 · 紫红色牌", 12f, Zc.NEG, bold = true).apply {
            setPadding(0, dp(12), 0, dp(6))
        }
        live.addView(negLabel)
        recNegativeFlow = FlowLayout(this).apply {
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
        }
        live.addView(recNegativeFlow)

        val posLabel = textView("正数可用 · 蓝色牌", 12f, Zc.CYAN, bold = true).apply {
            setPadding(0, dp(12), 0, dp(6))
        }
        live.addView(posLabel)
        recPositiveFlow = FlowLayout(this).apply {
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
        }
        live.addView(recPositiveFlow)
        col.addRow(live, 0, dp(14))

        val manual = card(16)
        manual.addView(SectionTitle(this, "手动输入与修正"))
        manual.addView(textView(
            "自动识别出错时在这里修改。应用修改后会转为手动数据，后续识别帧不会覆盖你的输入；点「恢复自动识别」才会重新同步游戏画面。",
            12f, Zc.MUTED
        ).apply {
            setPadding(0, dp(6), 0, dp(5))
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        recManualState = textView("自动识别同步中", 11f, Zc.GREEN, bold = true).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rounded(0x1A42E6A4, 16f, 0x6642E6A4, 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        manual.addWrapped(recManualState, dp(4), dp(4))

        negativeOptionsField = addManualField(
            manual,
            "负数可用项（只填数字大小，程序自动记为负数）",
            "可粘贴多个数字，用空格、换行或逗号分隔；不要填写示例，直接输入当前数据"
        )
        positiveOptionsField = addManualField(
            manual,
            "正数可用项",
            "可粘贴多个数字，用空格、换行或逗号分隔"
        )
        negativeTargetsField = addManualField(
            manual,
            "负数目标（只填数字大小，程序自动记为负数）",
            "可粘贴多个待消零目标，用空格、换行或逗号分隔"
        )
        positiveTargetsField = addManualField(
            manual,
            "正数目标",
            "可粘贴多个待消零目标，用空格、换行或逗号分隔"
        )
        val apply = actionButton("应用修改并重新规划", primary = true).apply {
            setOnClickListener { applyManualFields() }
        }
        manual.addRow(apply, dp(10), dp(6))

        val secondaryRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val resume = actionButton("恢复自动识别").apply {
            setOnClickListener {
                hideKeyboard()
                fieldsDirty = false
                lastFieldBoardSignature = ZeroClearStore.state.value.boardSignature()
                ZeroClearStore.resumeAutomaticRecognition()
                Toast.makeText(this@MainActivity, "已恢复自动识别；下一帧会重新核对游戏画面", Toast.LENGTH_SHORT).show()
            }
        }
        val clear = actionButton("清空全部", danger = true).apply {
            setOnClickListener { clearAllInputs() }
        }
        secondaryRow.addView(resume, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(4)
        })
        secondaryRow.addView(clear, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })
        manual.addRow(secondaryRow, 0, 0)
        col.addRow(manual, 0, dp(14))

        val tips = card(16)
        tips.addView(SectionTitle(this, "自动识别规则"))
        tips.addView(textView(
            "• 当前目标：只取目标带内最大的数字，忽略上方小球队列与倒计时。\n" +
                "• 数字牌：底部网格的大号数字是牌面；右下角小号使用次数已忽略，不需要读取或计算。\n" +
                "• 正负判断：看牌面实际颜色。紫红/红色为负数，蓝色为正数，不依赖 OCR 猜负号。\n" +
                "• 防抖：同一组目标和数字牌连续出现到“稳定帧数”后才会替换当前数据。\n" +
                "• 悬浮窗自身会从识别结果中排除，避免把自己的文字当成游戏数字。",
            12f, Zc.MUTED
        ).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })
        col.addRow(tips, 0, 0)
    }

    private fun addManualField(parent: LinearLayout, label: String, hint: String): EditText {
        val labelView = textView(label, 12f, Zc.MUTED, bold = true).apply {
            setPadding(0, dp(11), 0, dp(5))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        parent.addRow(labelView, 0, 0)
        val field = editBox(hint)
        parent.addRow(field, 0, dp(1))
        manualFields += field
        return field
    }

    private fun attachManualFieldWatchers() {
        manualFields.forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!isPopulatingFields) fieldsDirty = true
                }
            })
        }
    }

    private fun applyManualFields() {
        hideKeyboard()
        val parsed = BoardParser.buildBoard(
            negativeOptionsField.text.toString(),
            positiveOptionsField.text.toString(),
            negativeTargetsField.text.toString(),
            positiveTargetsField.text.toString()
        )
        if (parsed.options.isEmpty() && parsed.targets.isEmpty()) {
            Toast.makeText(this, "没有可应用的数据：请填写至少一个可用数字或目标", Toast.LENGTH_LONG).show()
            return
        }
        ZeroClearStore.applyManualBoard(parsed)
        fieldsDirty = false
        populateFieldsFrom(parsed.options, parsed.targets)
        Toast.makeText(
            this,
            parsed.warning ?: "已应用手动数据并开始全局规划",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun clearAllInputs() {
        hideKeyboard()
        fieldsDirty = false
        isPopulatingFields = true
        manualFields.forEach { it.setText("") }
        isPopulatingFields = false
        ZeroClearStore.clearAllInputs()
        lastFieldBoardSignature = ZeroClearStore.state.value.boardSignature()
        Toast.makeText(this, "已清空全部输入与方案", Toast.LENGTH_SHORT).show()
    }

    private fun syncFieldsIfNeeded(state: AppUiState) {
        val signature = state.boardSignature()
        if (signature == lastFieldBoardSignature) return
        if (fieldsDirty || manualFields.any { it.isFocused }) return
        populateFieldsFrom(state.options, state.targets)
    }

    private fun populateFieldsFrom(options: List<BoardOption>, targets: List<BoardTarget>) {
        isPopulatingFields = true
        negativeOptionsField.setText(BoardParser.negativeOptionsText(options))
        positiveOptionsField.setText(BoardParser.positiveOptionsText(options))
        negativeTargetsField.setText(BoardParser.negativeTargetsText(targets))
        positiveTargetsField.setText(BoardParser.positiveTargetsText(targets))
        isPopulatingFields = false
        lastFieldBoardSignature = ZeroClearStore.state.value.boardSignature()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(root.windowToken, 0)
        currentFocus?.clearFocus()
    }

    // ---------------------------------------------------------------------
    // Plan
    // ---------------------------------------------------------------------

    private fun buildPlanPage() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(28))
        }
        scroll.addView(col)
        planPage = scroll

        val summary = card(16)
        summary.addView(SectionTitle(this, "全局消零方案"))
        planStatusTitle = textView("等待识别或输入", 22f, Zc.TEXT, bold = true).apply {
            setPadding(0, dp(7), 0, dp(4))
        }
        summary.addView(planStatusTitle)
        planStatusDetail = textView("", 12f, Zc.MUTED).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        summary.addView(planStatusDetail)

        planProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Zc.CYAN)
            progressBackgroundTintList = ColorStateList.valueOf(Zc.BORDER)
            minimumHeight = dp(8)
        }
        summary.addRow(planProgress, dp(11), dp(2))
        planProgressText = textView("", 11f, Zc.MUTED)
        summary.addRow(planProgressText, dp(4), dp(8))

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        planRecalcButton = actionButton("重新计算").apply {
            setOnClickListener {
                ZeroClearStore.recalculateCurrent()
                Toast.makeText(this@MainActivity, "已按当前可用数字牌和目标重新规划", Toast.LENGTH_SHORT).show()
            }
        }
        planScanButton = actionButton("立即识别").apply {
            setOnClickListener {
                if (ZeroClearStore.state.value.capturing) {
                    CaptureService.requestScan()
                    Toast.makeText(this@MainActivity, "已请求立即识别当前画面", Toast.LENGTH_SHORT).show()
                } else {
                    requestStartFlow()
                }
            }
        }
        actionRow.addView(planRecalcButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(4)
        })
        actionRow.addView(planScanButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })
        summary.addRow(actionRow, 0, dp(8))
        planStats = textView("", 11f, Zc.MUTED).apply {
            setPadding(0, dp(2), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        summary.addView(planStats)
        col.addRow(summary, 0, dp(14))

        planDynamic = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addRow(planDynamic, 0, 0)

        col.addRow(textView(
            "规划引擎会同时考虑所有目标：优先全部清零，其次最大化可清零目标数，" +
                "再选择点击次数更少的组合。右下角的小号使用次数已按你的要求忽略，红蓝数字都可以参与同一个等式。\n\n" +
                "自动模式一次只识别当前大号目标，因此这里通常只有一步；完成或画面切换到下一个目标后会自动重算。手动输入多个目标时，会进行完整的全局联合规划。",
            12f, Zc.MUTED
        ).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(14), dp(4), 0)
        })
    }

    private fun planStatusLabel(status: PlanStatus): String = when (status) {
        PlanStatus.WAITING -> "等待识别或输入"
        PlanStatus.FULL -> "全部目标均可清零"
        PlanStatus.PARTIAL -> "最佳部分方案"
        PlanStatus.NONE -> "当前数字牌无法清零"
        PlanStatus.ALL_DONE -> "所有目标已清零"
    }

    // ---------------------------------------------------------------------
    // History
    // ---------------------------------------------------------------------

    private fun buildHistoryPage() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(28))
        }
        scroll.addView(col)
        historyPage = scroll

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(10))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(textView("历史记录", 24f, Zc.TEXT, bold = true))
        titles.addView(textView("自动保存每次规划快照，最多保留 30 条", 12f, Zc.MUTED).apply {
            setPadding(0, dp(4), 0, 0)
        })
        top.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        historyClearButton = actionButton("清空历史", danger = true).apply {
            textSize = 12f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { confirmClearHistory() }
        }
        top.addView(historyClearButton)
        col.addRow(top, 0, dp(4))

        historyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addRow(historyContainer, 0, 0)
    }

    private fun confirmClearHistory() {
        if (ZeroClearStore.state.value.history.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空历史记录？")
            .setMessage("只会删除历史快照，不会改变当前识别数据、方案或悬浮窗。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                ZeroClearStore.clearHistory()
                Toast.makeText(this, "历史记录已清空", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    private fun render(state: AppUiState) {
        val overlayAllowed = Settings.canDrawOverlays(this)
        renderHeader(state, overlayAllowed)
        renderHome(state, overlayAllowed)
        renderRecognition(state)
        renderPlan(state)
        renderHistory(state)
        renderNavBadge(state)
    }

    private fun renderHeader(state: AppUiState, overlayAllowed: Boolean) {
        val (label, color) = when {
            state.capturing && state.paused -> "已暂停" to Zc.AMBER
            state.capturing && state.overlayRunning -> "实时指导中" to Zc.GREEN
            state.capturing -> "识别中" to Zc.CYAN
            state.manualOverride -> "手动模式" to Zc.AMBER
            else -> "待机" to Zc.MUTED
        }
        setPill(headerStatus, label, color)
    }

    private fun renderNavBadge(state: AppUiState) {
        // The selected page is represented by the cyan indicator; update label only.
        navItems.forEach { item ->
            val selected = item.page == currentPage
            item.label.setTextColor(if (selected) Zc.CYAN else Zc.MUTED)
            item.indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun renderHome(state: AppUiState, overlayAllowed: Boolean) {
        val statusTitle: String
        val statusDetail: String
        val primaryLabel: String
        when {
            !overlayAllowed -> {
                statusTitle = "先授权悬浮窗"
                statusDetail = "ZeroClear 需要“显示在其他应用上层”权限。授权后返回即可继续，随后再允许一次屏幕录制。"
                primaryLabel = "授权悬浮窗并开始"
            }
            state.capturing && state.paused -> {
                statusTitle = "识别已暂停"
                statusDetail = "录屏服务仍在后台，悬浮窗也可以继续操作。点下面按钮恢复读取游戏画面。"
                primaryLabel = "恢复识别"
            }
            state.capturing && state.overlayRunning -> {
                statusTitle = "实时指导进行中"
                statusDetail = if (state.manualOverride) {
                    "悬浮窗正在显示手动数据；背景识别暂不覆盖。可在识别页恢复自动识别。"
                } else {
                    "悬浮窗会显示当前大号目标与需要点击的数字牌。现在切到游戏即可，画面变化后会自动重算。"
                }
                primaryLabel = "重新显示悬浮指导窗"
            }
            state.capturing -> {
                statusTitle = "录屏运行中，悬浮窗未开启"
                statusDetail = "屏幕正在读取，但没有可操作的悬浮面板。点击下方按钮显示悬浮窗。"
                primaryLabel = "显示悬浮指导窗"
            }
            else -> {
                statusTitle = "准备就绪"
                statusDetail = "点击下方按钮开始。首次会依次需要悬浮窗权限和系统录屏授权，然后就可以切到游戏查看悬浮指导。"
                primaryLabel = "一键开始实时指导"
            }
        }
        homeStatusTitle.text = statusTitle
        homeStatusDetail.text = statusDetail
        homePrimary.text = primaryLabel
        homeStopButton.visibility = if (state.capturing) View.VISIBLE else View.GONE
        homeHideOverlayButton.visibility = if (state.overlayRunning) View.VISIBLE else View.GONE
        homeOverlaySummary.text = when {
            state.overlayRunning && state.paused -> "运行中 · 已暂停识别"
            state.overlayRunning -> "运行中 · 可拖动 / 收起 / 操作步骤"
            overlayAllowed -> "已授权，但当前未显示"
            else -> "未授权"
        }
        homeOverlaySummary.setTextColor(if (state.overlayRunning) Zc.GREEN else if (overlayAllowed) Zc.AMBER else Zc.DANGER)
        homeSettingsSummary.text = state.settings.summary() +
            "\n自动模式只锁定中间大号当前目标；底部数字牌按 2×4 布局处理。"
        setPill(homeStep1Status, if (overlayAllowed) "已完成" else "待完成", if (overlayAllowed) Zc.GREEN else Zc.MUTED)
        setPill(homeStep2Status, if (state.capturing) "已连接" else "待完成", if (state.capturing) Zc.GREEN else Zc.MUTED)
        val step3 = state.capturing && state.overlayRunning
        setPill(homeStep3Status, if (step3) "可操作" else "待完成", if (step3) Zc.GREEN else Zc.MUTED)

        val targetSig = state.targets.joinToString { "${it.id}:${it.value}" } + "|" +
            state.plan.steps.firstOrNull()?.targetValue + "|" + state.completedArchive.size + "|" +
            state.plan.steps.size + "|" + state.computing
        if (targetSig != homeTargetSignature) {
            homeTargetSignature = targetSig
            homeTargetHolder.removeAllViews()
            val target = state.plan.steps.firstOrNull()?.targetValue ?: state.targets.firstOrNull()?.value
            if (target != null) {
                homeTargetHolder.addView(valueChip(target, large = true))
            } else if (state.completedArchive.isNotEmpty() && state.targets.isEmpty()) {
                homeTargetHolder.addView(textView("✓", 22f, Zc.GREEN, bold = true).apply {
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    background = rounded(0xFF102E29.toInt(), 13f, 0xFF2A6A5C.toInt(), 1f)
                })
            } else {
                homeTargetHolder.addView(textView("—", 24f, Zc.MUTED, bold = true).apply {
                    setPadding(dp(12), dp(2), dp(12), dp(2))
                })
            }
            homeTargetSummary.text = when {
                state.computing -> "正在规划…"
                state.plan.steps.isNotEmpty() -> "可清零 ${state.plan.steps.size}/${state.targets.size}\n已完成 ${state.completedArchive.size}"
                state.targets.isNotEmpty() -> "待处理 ${state.targets.size}\n已完成 ${state.completedArchive.size}"
                state.completedArchive.isNotEmpty() -> "已完成 ${state.completedArchive.size} 个\n等待下一目标"
                else -> "等待识别"
            }
        }
    }

    private fun renderRecognition(state: AppUiState) {
        recStatus.text = state.scanStatus
        recLastScan.text = if (state.lastScanAt > 0L) {
            "上次处理 ${formatTime(state.lastScanAt, "HH:mm:ss")} · ${state.settings.summary()}"
        } else {
            "尚未处理画面 · ${state.settings.summary()}"
        }
        if (state.manualOverride) {
            recManualState.text = "手动修正生效中 · 自动识别暂不覆盖"
            recManualState.setTextColor(Zc.AMBER)
            recManualState.background = rounded(0x22FFC857, 16f, 0x66FFC857, 1f)
        } else {
            recManualState.text = if (state.capturing) "自动识别同步中" else "自动识别已启用，等待录屏"
            recManualState.setTextColor(Zc.GREEN)
            recManualState.background = rounded(0x1A42E6A4, 16f, 0x6642E6A4, 1f)
        }
        val previewSig = state.targets.joinToString { "${it.id}:${it.value}" } + "|" +
            state.options.joinToString { "${it.id}:${it.value}" } + "|" + state.plan.steps.firstOrNull()?.targetValue
        if (previewSig != recPreviewSignature) {
            recPreviewSignature = previewSig
            renderRecognitionPreview(state)
        }
        syncFieldsIfNeeded(state)
    }

    private fun renderRecognitionPreview(state: AppUiState) {
        recTargetFlow.removeAllViews()
        if (state.targets.isEmpty()) {
            recTargetFlow.addView(textView("尚未识别到当前目标", 13f, Zc.MUTED).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
            })
        } else {
            state.targets.forEach { target ->
                recTargetFlow.addView(valueChip(target.value, large = true))
            }
        }
        recNegativeFlow.removeAllViews()
        recPositiveFlow.removeAllViews()
        state.options.forEach { option ->
            val chip = optionPreviewChip(option)
            if (option.value < 0) recNegativeFlow.addView(chip) else recPositiveFlow.addView(chip)
        }
        if (recNegativeFlow.childCount == 0) {
            recNegativeFlow.addView(textView("暂无负数牌", 13f, Zc.MUTED).apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })
        }
        if (recPositiveFlow.childCount == 0) {
            recPositiveFlow.addView(textView("暂无正数牌", 13f, Zc.MUTED).apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })
        }
    }

    private fun optionPreviewChip(option: BoardOption): TextView {
        val active = option.remaining > 0
        val color = if (!active) 0xFF233048.toInt() else if (option.value < 0) Zc.NEG else Zc.BLUE
        return textView(signed(option.value), 17f, if (active) Color.WHITE else Zc.MUTED, bold = true).apply {
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = rounded(color, 13f)
        }
    }

    private fun renderPlan(state: AppUiState) {
        val pending = state.targets.size
        val covered = state.plan.steps.size
        val archived = state.completedArchive.size
        planStatusTitle.text = when {
            state.computing -> "正在全局规划…"
            state.plan.status == PlanStatus.WAITING && state.targets.isNotEmpty() -> "等待全局计算"
            else -> planStatusLabel(state.plan.status)
        }
        planStatusDetail.text = buildString {
            append("待清零 $pending 个 · 当前方案可清零 $covered 个 · 本会话已完成 $archived 个")
            if (state.plan.uncovered.isNotEmpty()) append("\n有 ${state.plan.uncovered.size} 个目标用现有数字牌无法凑出零")
            if (state.manualOverride) append("\n当前为手动数据，自动识别暂不覆盖")
        }
        val progressValue = when {
            state.computing -> 0
            state.plan.status == PlanStatus.ALL_DONE -> 100
            pending > 0 -> (covered * 100 / pending).coerceIn(0, 100)
            else -> 0
        }
        planProgress.progress = progressValue
        planProgressText.text = "当前方案覆盖 $covered/$pending 个待处理目标"
        planScanButton.text = if (state.capturing) "立即识别" else "开始识别"
        planStats.text = when {
            state.computing -> "正在联合搜索所有目标与数字牌组合…"
            state.plan.nodes > 0 -> buildString {
                append("搜索 ${state.plan.nodes} 个节点 · ${state.plan.elapsedMs}ms")
                if (state.plan.truncated) append(" · 达到搜索上限，结果可能不是穷尽最优")
            }
            else -> "填写或识别目标后开始规划"
        }
        val renderSig = state.boardSignature() + "|" + state.plan.toString() + "|" + state.computing +
            "|" + state.manualOverride + "|" + state.capturing + "|" + state.completedArchive.size
        if (renderSig != planRenderSignature) {
            planRenderSignature = renderSig
            rebuildPlanDynamic(state)
        }
    }

    private fun rebuildPlanDynamic(state: AppUiState) {
        planDynamic.removeAllViews()
        val step = state.plan.steps.firstOrNull()

        val currentCard = card(16)
        currentCard.addView(SectionTitle(this, "当前步骤"))
        if (step != null) {
            val targetRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(5))
            }
            targetRow.addView(textView("目标", 14f, Zc.MUTED))
            val chip = valueChip(step.targetValue, large = true)
            targetRow.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) })
            currentCard.addRow(targetRow, 0, dp(4))
            step.uses.forEachIndexed { index, use ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                row.addView(textView(if (index == 0) "使用" else "加上", 12f, Zc.MUTED).apply {
                    minWidth = dp(34)
                })
                row.addView(valueChip(use.value))
                row.addView(textView("×${use.count}", 14f, Zc.TEXT, bold = true).apply {
                    setPadding(dp(8), 0, 0, 0)
                })
                currentCard.addRow(row, 0, 0)
            }
            currentCard.addRow(textView("结果：0", 17f, Zc.GREEN, bold = true), dp(8), dp(2))
            val complete = actionButton("完成这一步", primary = true).apply {
                setOnClickListener {
                    if (ZeroClearStore.completeCurrentStep()) {
                        Toast.makeText(this@MainActivity, "已把本步记为完成并重新规划", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            currentCard.addRow(complete, dp(8), dp(4))
            currentCard.addView(textView(
                if (state.boardSource == "auto") "在游戏里按上面提示点击；即使不点这里，画面变化后也会自动更新。点这里会把本步记为完成并等待游戏更新画面。"
                else "点这里会把该目标记为已完成，并重新规划剩余目标。",
                11f, Zc.MUTED
            ).apply { setLineSpacing(dp(2).toFloat(), 1f) })
        } else {
            val message = when {
                state.computing -> "正在搜索最佳方案…"
                state.targets.isEmpty() && state.completedArchive.isNotEmpty() -> "本步已完成，等待游戏出现下一个目标；识别到后会自动规划。"
                state.targets.isEmpty() -> "还没有待处理目标。开始实时识别，或到「识别」页手动输入数据。"
                state.plan.uncovered.isNotEmpty() -> "当前数字牌无法凑出零。可以核对牌面，或在「识别」页手动修正。"
                else -> "暂时没有可执行步骤。"
            }
            currentCard.addRow(textView(message, 14f, if (state.plan.uncovered.isNotEmpty()) Zc.AMBER else Zc.MUTED).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(8), 0, dp(4))
            })
            if (!state.capturing) {
                val start = actionButton("开始实时识别", primary = true).apply { setOnClickListener { requestStartFlow() } }
                currentCard.addRow(start, dp(8), dp(2))
            }
        }
        addCard(planDynamic, currentCard, 0)

        val fullCard = card(16)
        fullCard.addView(SectionTitle(this, "完整计划"))
        if (state.plan.steps.isEmpty() && state.plan.uncovered.isEmpty() && state.completedArchive.isEmpty()) {
            fullCard.addRow(textView("暂无计划。识别或输入数据后会在这里显示每一步。", 13f, Zc.MUTED).apply {
                setPadding(0, dp(8), 0, dp(3))
            })
        }
        state.plan.steps.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(6))
                background = if (index == 0) rounded(0xFF10253A.toInt(), 12f, 0xFF27516D.toInt(), 1f) else null
            }
            if (index == 0) row.setPadding(dp(10), dp(9), dp(10), dp(6))
            val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val targetRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            targetRow.addView(textView("步骤 ${index + 1} · 目标", 12f, Zc.MUTED))
            targetRow.addView(valueChip(item.targetValue), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(7) })
            copy.addView(targetRow)
            val expression = item.uses.joinToString(" + ") { "${signed(it.value)}×${it.count}" }
            copy.addView(textView("$expression = 0", 13f, Zc.TEXT).apply {
                setPadding(0, dp(5), 0, 0)
            })
            row.addView(copy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val pill = statusPill(if (index == 0) "当前" else "待处理", if (index == 0) Zc.CYAN else Zc.MUTED)
            row.addView(pill)
            fullCard.addRow(row, dp(3), 0)
        }
        state.plan.uncovered.forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(3))
            }
            val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            copy.addView(textView("未安排目标 ${signed(item.targetValue)}", 13f, Zc.AMBER, bold = true))
            copy.addView(textView("现有可用数字牌内无法凑出零", 11f, Zc.MUTED).apply { setPadding(0, dp(3), 0, 0) })
            row.addView(copy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(statusPill("待处理", Zc.AMBER))
            fullCard.addRow(row, 0, 0)
        }
        if (state.completedArchive.isNotEmpty()) {
            fullCard.addRow(View(this).apply { setBackgroundColor(Zc.BORDER) }, dp(10), dp(4))
            fullCard.addRow(textView("已完成目标", 12f, Zc.GREEN, bold = true), dp(2), dp(2))
            state.completedArchive.takeLast(12).forEach { done ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(2))
                }
                row.addView(textView("✓", 16f, Zc.GREEN, bold = true).apply { minWidth = dp(24) })
                row.addView(valueChip(done.targetValue))
                row.addView(textView("目标已完成", 12f, Zc.MUTED).apply {
                    setPadding(dp(9), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(statusPill("已完成", Zc.GREEN))
                fullCard.addRow(row, 0, 0)
            }
        }
        addCard(planDynamic, fullCard, 14)
    }

    private fun renderHistory(state: AppUiState) {
        val signature = state.history.joinToString("|") { it.id }
        if (signature == historySignature) return
        historySignature = signature
        historyContainer.removeAllViews()
        historyClearButton.isEnabled = state.history.isNotEmpty()
        historyClearButton.alpha = if (state.history.isNotEmpty()) 1f else 0.45f
        if (state.history.isEmpty()) {
            val empty = card(16)
            empty.addView(textView("还没有历史记录", 17f, Zc.TEXT, bold = true))
            empty.addView(textView("开始实时识别或应用手动数据后，每次规划结果都会保存在这里，方便回看用了哪些牌。", 13f, Zc.MUTED).apply {
                setPadding(0, dp(7), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            addCard(historyContainer, empty, 0)
            return
        }
        state.history.forEachIndexed { index, record ->
            val card = card(15)
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(statusPill(record.source.ifBlank { "规划" }, Zc.CYAN))
            top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            top.addView(textView(formatTime(record.createdAt, "MM-dd HH:mm:ss"), 11f, Zc.MUTED))
            card.addRow(top, 0, dp(6))
            card.addRow(textView(planStatusLabel(record.result.status), 17f, Zc.TEXT, bold = true))
            card.addRow(textView(
                "本快照：目标 ${record.targets.size} 个 · 可清零 ${record.result.steps.size} 个 · 累计完成 ${record.completedCount} 个",
                12f, Zc.MUTED
            ).apply { setPadding(0, dp(5), 0, dp(2)) })
            record.result.steps.forEachIndexed { stepIndex, step ->
                val expression = step.uses.joinToString(" + ") { "${signed(it.value)}×${it.count}" }
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(1))
                }
                line.addView(textView("${stepIndex + 1}. 目标 ${signed(step.targetValue)} ← $expression = 0", 13f, Zc.TEXT), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                card.addRow(line)
            }
            record.result.uncovered.forEach { target ->
                card.addRow(textView("未安排目标 ${signed(target.targetValue)} · 现有数字牌无法凑出零", 12f, Zc.AMBER), dp(6), 0)
            }
            if (record.result.steps.isEmpty() && record.result.uncovered.isEmpty()) {
                card.addRow(textView(
                    if (record.result.status == PlanStatus.ALL_DONE) "本轮目标已清零" else "等待目标 / 可用数字",
                    12f, Zc.MUTED
                ), dp(6), 0)
            }
            addCard(historyContainer, card, if (index == 0) 0 else 12)
        }
    }

    private fun addCard(parent: LinearLayout, child: View, topDp: Int) {
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(topDp)
        parent.addView(child, lp)
    }

    private fun setPill(view: TextView, label: String, color: Int) {
        view.text = label
        view.setTextColor(color)
        view.background = rounded((color and 0x00FFFFFF) or 0x25000000, 20f, (color and 0x00FFFFFF) or 0x66000000, 1f)
    }

    private fun formatTime(timestamp: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))

    // ---------------------------------------------------------------------
    // Permission / service flow
    // ---------------------------------------------------------------------

    private fun requestStartFlow() {
        if (!Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlay = true
            Toast.makeText(this, "请先允许 ZeroClear 显示在其他应用上层，返回后会自动继续", Toast.LENGTH_LONG).show()
            try {
                overlaySettingsLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (t: Throwable) {
                Toast.makeText(this, "无法打开悬浮窗权限页：${t.message}", Toast.LENGTH_LONG).show()
            }
            return
        }

        val state = ZeroClearStore.state.value
        if (state.capturing) {
            if (state.paused) {
                CaptureService.sendAction(this, CaptureService.ACTION_RESUME)
                Toast.makeText(this, "正在恢复识别", Toast.LENGTH_SHORT).show()
            } else {
                ensureOverlayService()
            }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestProjectionConsent()
        }
    }

    private fun maybeContinuePendingStart() {
        if (pendingStartAfterOverlay && Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlay = false
            root.post { requestStartFlow() }
        }
    }

    private fun requestProjectionConsent() {
        if (!Settings.canDrawOverlays(this)) {
            requestStartFlow()
            return
        }
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            Toast.makeText(this, "无法请求屏幕录制：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensureOverlayService() {
        if (!Settings.canDrawOverlays(this)) return
        try {
            val intent = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_SHOW)
            startService(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "悬浮窗启动失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopCapture() {
        try {
            stopService(Intent(this, CaptureService::class.java))
            Toast.makeText(this, "屏幕识别已停止；悬浮窗仍可查看上次结果", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "停止失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopOverlay() {
        try {
            stopService(Intent(this, OverlayService::class.java))
            Toast.makeText(this, "悬浮窗已隐藏，可再次一键显示", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "隐藏失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------------
    // Settings dialog
    // ---------------------------------------------------------------------

    private fun showSettingsDialog() {
        val settings = ZeroClearStore.state.value.settings
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        fun dialogField(label: String, value: String, numeric: Boolean): EditText {
            content.addView(textView(label, 12f, Zc.MUTED, bold = true).apply {
                setPadding(0, dp(10), 0, dp(5))
            })
            val field = editBox("", 1).apply {
                setText(value)
                setSelection(text.length)
                inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
            content.addRow(field)
            return field
        }

        fun numberText(value: Float): String =
            if (value == value.toInt().toFloat()) value.toInt().toString() else String.format(Locale.US, "%.1f", value)

        val targetTop = dialogField("当前目标区域顶部（占屏幕高度 %，范围 30–65）", numberText(settings.targetBandTop * 100), false)
        val targetBottom = dialogField("当前目标区域底部（% ，范围 50–80）", numberText(settings.targetBandBottom * 100), false)
        val optionTop = dialogField("底部数字牌区域顶部（% ，范围 55–85）", numberText(settings.optionBandTop * 100), false)
        val stable = dialogField("确认稳定帧数（1–5；越大越稳但切换稍慢）", settings.stableFrames.toString(), true)
        val interval = dialogField("扫描间隔（毫秒，500–3000）", settings.scanIntervalMs.toString(), true)
        content.addView(textView(
            "默认值已按当前游戏画面校准：目标带 52%–70%，数字牌从 70% 开始。只有游戏布局或分辨率变化导致识别区域不再吻合时才需要调整。",
            11f, Zc.MUTED
        ).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(12), 0, dp(4))
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("识别区域与节奏")
            .setView(content)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val top = targetTop.text.toString().toFloatOrNull()
                val bottom = targetBottom.text.toString().toFloatOrNull()
                val option = optionTop.text.toString().toFloatOrNull()
                val frames = stable.text.toString().toIntOrNull()
                val ms = interval.text.toString().toLongOrNull()
                val error = when {
                    top == null || bottom == null || option == null -> "区域比例必须是数字"
                    frames == null -> "稳定帧数必须是 1–5 的整数"
                    ms == null -> "扫描间隔必须是 500–3000 的整数"
                    top !in 30f..65f || bottom !in 50f..80f || option !in 55f..85f -> "区域比例超出允许范围"
                    top >= bottom || bottom > option -> "区域必须满足：目标顶部 < 目标底部 ≤ 数字牌顶部"
                    frames !in 1..5 -> "稳定帧数必须是 1–5"
                    ms !in 500L..3000L -> "扫描间隔必须是 500–3000 毫秒"
                    else -> null
                }
                if (error != null) {
                    Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                ZeroClearStore.updateSettings(
                    RecognitionSettings(
                        targetBandTop = top!! / 100f,
                        targetBandBottom = bottom!! / 100f,
                        optionBandTop = option!! / 100f,
                        stableFrames = frames!!,
                        scanIntervalMs = ms!!
                    )
                )
                Toast.makeText(this, "识别设置已保存，下一帧开始生效", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private data class NavItem(
        val page: String,
        val container: LinearLayout,
        val label: TextView,
        val indicator: View
    )

    companion object {
        const val EXTRA_PAGE = "open_page"
        const val EXTRA_START_CAPTURE = "start_capture"
        const val EXTRA_REOPEN_OVERLAY = "reopen_overlay_on_leave"
        const val PAGE_HOME = "home"
        const val PAGE_RECOGNITION = "recognition"
        const val PAGE_PLAN = "plan"
        const val PAGE_HISTORY = "history"
        private val ALL_PAGES = setOf(PAGE_HOME, PAGE_RECOGNITION, PAGE_PLAN, PAGE_HISTORY)
    }
}
