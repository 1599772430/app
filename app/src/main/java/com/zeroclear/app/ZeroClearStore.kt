package com.zeroclear.app

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Single source of truth shared by the activity, capture service and floating panel.
 * Board edits are persisted; capture state is intentionally runtime-only because a
 * MediaProjection consent token cannot be reused after process death.
 */
object ZeroClearStore {
    private const val PREFS = "zeroclear_v1"
    private const val KEY_BOARD = "board"
    private const val KEY_HISTORY = "history"
    private const val KEY_SETTINGS = "settings"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()
    private val revision = AtomicLong(0)

    private lateinit var prefs: SharedPreferences
    @Volatile
    private var initialized = false

    private var pendingSignature: String? = null
    private var pendingHits = 0
    private var lastAutoAppliedSignature: String? = null
    private var autoBoardActive = false
    private var suppressSignature: String? = null
    private var ignoreRecognitionUntil = 0L
    private var lastHistorySignature: String? = null
    @Volatile
    private var ownAppInForeground = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            load()
            initialized = true
            if (_state.value.options.isNotEmpty() || _state.value.targets.isNotEmpty()) {
                scheduleReplan(source = "恢复上次数据", recordHistory = false)
            }
        }
    }

    fun updateSettings(settings: RecognitionSettings) {
        if (!initialized) return
        val clean = settings.copy(
            targetBandTop = settings.targetBandTop.coerceIn(0.30f, 0.65f),
            targetBandBottom = settings.targetBandBottom.coerceIn(0.50f, 0.80f),
            optionBandTop = settings.optionBandTop.coerceIn(0.55f, 0.85f),
            stableFrames = settings.stableFrames.coerceIn(1, 5),
            scanIntervalMs = settings.scanIntervalMs.coerceIn(500L, 3000L)
        )
        _state.value = _state.value.copy(settings = clean)
        pendingSignature = null
        pendingHits = 0
        persist(_state.value)
    }

    fun setCaptureStarted() {
        if (!initialized) return
        _state.value = _state.value.copy(
            capturing = true,
            paused = false,
            scanStatus = "录屏已连接，正在读取游戏画面…"
        )
    }

    fun setCaptureStopped(message: String = "屏幕识别已停止") {
        if (!initialized) return
        _state.value = _state.value.copy(capturing = false, paused = false, scanStatus = message)
        pendingSignature = null
        pendingHits = 0
        autoBoardActive = false
        lastAutoAppliedSignature = null
        suppressSignature = null
    }

    fun setCapturePaused(paused: Boolean) {
        if (!initialized) return
        val s = _state.value
        _state.value = s.copy(
            paused = paused,
            scanStatus = if (paused) "识别已暂停；悬浮窗仍可操作" else "正在恢复识别…"
        )
        if (!paused) {
            pendingSignature = null
            pendingHits = 0
            autoBoardActive = false
            lastAutoAppliedSignature = null
        }
    }

    fun setCaptureError(message: String) {
        if (!initialized) return
        _state.value = _state.value.copy(capturing = false, paused = false, scanStatus = message)
        pendingSignature = null
        pendingHits = 0
    }

    fun setOverlayRunning(running: Boolean) {
        if (!initialized) return
        _state.value = _state.value.copy(overlayRunning = running)
    }

    /**
     * No useful OCR happens while ZeroClear's own activity is on screen. Skipping
     * those frames saves CPU/battery and avoids reading our own UI numbers.
     */
    fun setOwnAppForeground(foreground: Boolean) {
        ownAppInForeground = foreground
    }

    fun isOwnAppForeground(): Boolean = ownAppInForeground

    fun applyManualBoard(parsed: BoardParser.ParsedBoard) {
        if (!initialized) return
        val s = _state.value
        pendingSignature = null
        pendingHits = 0
        autoBoardActive = false
        lastAutoAppliedSignature = null
        suppressSignature = null
        _state.value = s.copy(
            options = parsed.options,
            targets = parsed.targets,
            manualOverride = true,
            boardSource = "manual",
            scanStatus = "已采用手动数据，自动识别暂不覆盖",
            computing = true
        )
        scheduleReplan(source = "手动输入", recordHistory = true)
    }

    fun resumeAutomaticRecognition() {
        if (!initialized) return
        pendingSignature = null
        pendingHits = 0
        autoBoardActive = false
        lastAutoAppliedSignature = null
        suppressSignature = null
        _state.value = _state.value.copy(
            manualOverride = false,
            scanStatus = if (_state.value.capturing) "已恢复自动识别，等待画面确认…" else "已恢复自动识别；开始录屏后自动读取"
        )
    }

    fun clearAllInputs() {
        if (!initialized) return
        revision.incrementAndGet()
        pendingSignature = null
        pendingHits = 0
        autoBoardActive = false
        lastAutoAppliedSignature = null
        suppressSignature = null
        lastHistorySignature = null
        val s = _state.value
        _state.value = s.copy(
            options = emptyList(),
            targets = emptyList(),
            plan = PlanResult(PlanStatus.WAITING),
            computing = false,
            manualOverride = true,
            boardSource = "manual",
            completedArchive = emptyList(),
            scanStatus = "已清空输入；自动识别暂不覆盖"
        )
        persist(_state.value)
    }

    fun recalculateCurrent() {
        if (!initialized) return
        scheduleReplan(source = "手动重算", recordHistory = true)
    }

    fun clearHistory() {
        if (!initialized) return
        lastHistorySignature = null
        _state.value = _state.value.copy(history = emptyList())
        persist(_state.value)
    }

    /**
     * Completes the first planned target: deducts every tile it uses, removes that
     * target from the board, moves it to the completed archive and replans the rest.
     */
    fun completeCurrentStep(): Boolean {
        if (!initialized) return false
        val s = _state.value
        val step = s.plan.steps.firstOrNull() ?: return false
        val now = System.currentTimeMillis()
        val remaining = s.options.associate { it.id to it.remaining }.toMutableMap()
        for (use in step.uses) {
            var need = use.count
            val matching = s.options
                .filter { it.value == use.value }
                .sortedByDescending { remaining[it.id] ?: 0 }
            for (option in matching) {
                if (need <= 0) break
                val have = remaining[option.id] ?: continue
                val take = minOf(have, need)
                if (take > 0) {
                    remaining[option.id] = have - take
                    need -= take
                }
            }
            if (need > 0) return false
        }
        val newOptions = s.options.map { it.copy(remaining = remaining[it.id] ?: it.remaining) }
        val newTargets = s.targets.filter { it.id != step.targetId }
        val completed = CompletedTarget(
            id = "done-${now}-${step.targetId}",
            targetId = step.targetId,
            targetValue = step.targetValue,
            clearedAt = now
        )
        val wasAuto = s.boardSource == "auto"
        _state.value = s.copy(
            options = newOptions,
            targets = newTargets,
            completedArchive = (s.completedArchive + completed).takeLast(100),
            computing = true,
            scanStatus = if (wasAuto) "步骤已应用，等待游戏画面更新…" else s.scanStatus,
            lastScanAt = now,
            plan = s.plan.copy(status = PlanStatus.WAITING, steps = emptyList(), uncovered = emptyList())
        )
        if (wasAuto) {
            suppressSignature = s.boardSignature()
            ignoreRecognitionUntil = now + 2_500L
            pendingSignature = null
            pendingHits = 0
            autoBoardActive = false
            lastAutoAppliedSignature = null
        }
        scheduleReplan(source = "步骤完成", recordHistory = true)
        return true
    }

    /**
     * Called from the capture service with one OCR frame. A candidate is only accepted
     * after the configured number of identical frames, which prevents transient OCR
     * misses from wiping the board or resetting manual corrections.
     */
    fun submitRecognition(frame: ScreenNumberParser.RecognitionFrame, now: Long = System.currentTimeMillis()) {
        if (!initialized) return
        val s = _state.value
        if (s.manualOverride || !s.capturing || s.paused) return
        if (now < ignoreRecognitionUntil) return

        if (frame.targets.isEmpty() || frame.options.size != BoardOcrEngine.EXPECTED_OPTIONS) {
            val message = when {
                frame.targets.isEmpty() -> "未锁定当前大号目标，保持上次结果并等待画面稳定"
                frame.options.size < BoardOcrEngine.EXPECTED_OPTIONS ->
                    "底部数字牌仅识别到 ${frame.options.size}/${BoardOcrEngine.EXPECTED_OPTIONS} 个，保持上次结果并继续确认"
                else -> "底部数字牌数量异常，保持上次结果并继续确认"
            }
            _state.value = s.copy(scanStatus = message, lastScanAt = now)
            return
        }

        val (candidateOptions, candidateTargets) = resolveCandidate(frame, s)
        if (candidateOptions.isEmpty() || candidateTargets.isEmpty()) return
        val candidate = s.copy(options = candidateOptions, targets = candidateTargets)
        val signature = candidate.boardSignature()
        val targetLabel = candidateTargets.joinToString(" / ") { signed(it.value) }

        // After pressing "完成这一步" the old frame can remain on screen briefly. It
        // is ignored until the game actually shows a different board.
        if (suppressSignature != null && signature == suppressSignature) {
            _state.value = s.copy(
                scanStatus = "等待游戏画面更新…（完成本步后旧画面不会回滚方案）",
                lastScanAt = now
            )
            return
        }

        if (signature == pendingSignature) {
            pendingHits++
        } else {
            pendingSignature = signature
            pendingHits = 1
        }
        val needed = s.settings.stableFrames.coerceIn(1, 5)
        if (pendingHits < needed) {
            _state.value = s.copy(
                scanStatus = "已发现当前目标 $targetLabel 与 ${candidateOptions.size} 个数字牌，确认中 ${pendingHits}/$needed",
                lastScanAt = now
            )
            return
        }

        if (signature == lastAutoAppliedSignature && autoBoardActive) {
            _state.value = s.copy(
                scanStatus = "正在实时识别 · 当前目标 $targetLabel",
                lastScanAt = now
            )
            return
        }

        suppressSignature = null
        autoBoardActive = true
        lastAutoAppliedSignature = signature
        _state.value = s.copy(
            options = candidateOptions,
            targets = candidateTargets,
            manualOverride = false,
            boardSource = "auto",
            computing = true,
            scanStatus = "已锁定当前目标 $targetLabel，正在规划…",
            lastScanAt = now
        )
        scheduleReplan(source = "自动识别", recordHistory = true)
    }

    fun onRecognitionFailure(message: String, now: Long = System.currentTimeMillis()) {
        if (!initialized) return
        _state.value = _state.value.copy(
            scanStatus = "OCR 临时失败，将自动重试：${message.take(80)}",
            lastScanAt = now
        )
    }

    private fun resolveCandidate(
        frame: ScreenNumberParser.RecognitionFrame,
        s: AppUiState
    ): Pair<List<BoardOption>, List<BoardTarget>> {
        val options = frame.options.mapIndexed { index, item ->
            BoardOption("auto-o-$index", item.value, GlobalSolver.UNLIMITED)
        }
        val targets = frame.targets.mapIndexed { index, item ->
            BoardTarget("auto-t-$index", if (item.negative) -item.value else item.value)
        }
        return options to targets
    }

    private fun scheduleReplan(source: String, recordHistory: Boolean) {
        val snapshot = _state.value
        val myRevision = revision.incrementAndGet()
        _state.value = snapshot.copy(computing = true)
        scope.launch {
            val raw = try {
                GlobalSolver.solve(snapshot.options, snapshot.targets)
            } catch (t: Throwable) {
                val failed = PlanResult(
                    status = PlanStatus.NONE,
                    uncovered = snapshot.targets.map { UncoveredTarget(it.id, it.value) },
                    truncated = true
                )
                if (revision.get() == myRevision) {
                    _state.value = _state.value.copy(plan = failed, computing = false)
                    persist(_state.value)
                }
                return@launch
            }
            if (revision.get() != myRevision) return@launch

            val plan = decoratePlan(snapshot, raw)
            var next = _state.value.copy(plan = plan, computing = false)
            if (recordHistory && plan.status != PlanStatus.WAITING) {
                next = recordHistoryIfNew(next, source, plan)
            }
            _state.value = next
            persist(next)
        }
    }

    private fun decoratePlan(snapshot: AppUiState, raw: GlobalSolver.RawResult): PlanResult {
        if (snapshot.targets.isEmpty()) {
            val archived = snapshot.options.isNotEmpty() &&
                snapshot.completedArchive.isNotEmpty() &&
                snapshot.boardSource in setOf("auto", "manual")
            return PlanResult(status = if (archived) PlanStatus.ALL_DONE else PlanStatus.WAITING)
        }
        val projected = snapshot.options
            .groupBy { it.value }
            .mapValues { (_, list) -> list.sumOf { it.remaining.coerceAtLeast(0) } }
            .toMutableMap()
        val steps = raw.steps.map { rawStep ->
            val uses = rawStep.uses.map { use ->
                val before = projected[use.value] ?: 0
                val after = (before - use.count).coerceAtLeast(0)
                projected[use.value] = after
                PlannedUse(use.value, use.count, before, after)
            }
            PlanStep(rawStep.targetId, rawStep.targetValue, uses)
        }
        return PlanResult(
            status = raw.status,
            steps = steps,
            uncovered = raw.uncovered,
            nodes = raw.nodes,
            truncated = raw.truncated,
            elapsedMs = raw.elapsedMs
        )
    }

    private fun recordHistoryIfNew(s: AppUiState, source: String, plan: PlanResult): AppUiState {
        val signature = s.boardSignature() + "|" + planSignature(plan) + "|${s.completedArchive.size}"
        if (signature == lastHistorySignature) return s
        lastHistorySignature = signature
        val record = HistoryRecord(
            id = UUID.randomUUID().toString(),
            createdAt = System.currentTimeMillis(),
            source = source,
            options = s.options,
            targets = s.targets,
            result = plan,
            completedCount = s.completedArchive.size,
            signature = signature
        )
        return s.copy(history = (listOf(record) + s.history).take(30))
    }

    private fun planSignature(plan: PlanResult): String = buildString {
        append(plan.status.name).append(';')
        plan.steps.forEach { step ->
            append(step.targetId).append(':').append(step.targetValue)
            step.uses.forEach { append(',').append(it.value).append('x').append(it.count) }
            append(';')
        }
        plan.uncovered.forEach { append('U').append(it.targetId).append(':').append(it.targetValue).append(';') }
    }

    private fun load() {
        val defaults = AppUiState()
        var boardSource = "none"
        var manualOverride = false
        var options = emptyList<BoardOption>()
        var targets = emptyList<BoardTarget>()
        var archive = emptyList<CompletedTarget>()
        try {
            val boardRaw = prefs.getString(KEY_BOARD, null)
            if (!boardRaw.isNullOrBlank()) {
                val obj = JSONObject(boardRaw)
                boardSource = obj.optString("source", "none")
                manualOverride = obj.optBoolean("manualOverride", boardSource == "manual")
                options = parseOptions(obj.optJSONArray("options"))
                targets = parseTargets(obj.optJSONArray("targets"))
                archive = parseArchive(obj.optJSONArray("archive"))
            }
        } catch (_: Throwable) {
            boardSource = "none"
            manualOverride = false
            options = emptyList()
            targets = emptyList()
            archive = emptyList()
        }

        val settings = try {
            val raw = prefs.getString(KEY_SETTINGS, null)
            if (raw.isNullOrBlank()) defaults.settings else parseSettings(JSONObject(raw))
        } catch (_: Throwable) {
            defaults.settings
        }

        val history = try {
            parseHistory(prefs.getString(KEY_HISTORY, null))
        } catch (_: Throwable) {
            emptyList()
        }
        lastHistorySignature = history.firstOrNull()?.signature
        _state.value = defaults.copy(
            options = options,
            targets = targets,
            completedArchive = archive,
            history = history,
            settings = settings,
            boardSource = boardSource,
            manualOverride = manualOverride,
            scanStatus = if (options.isEmpty() && targets.isEmpty()) "等待授权并开始识别" else "已恢复上次数据，等待识别或重算"
        )
    }

    private fun persist(s: AppUiState) {
        if (!initialized) return
        try {
            val board = JSONObject()
                .put("source", s.boardSource)
                .put("manualOverride", s.manualOverride)
                .put("options", optionsToJson(s.options))
                .put("targets", targetsToJson(s.targets))
                .put("archive", archiveToJson(s.completedArchive))
            prefs.edit()
                .putString(KEY_BOARD, board.toString())
                .putString(KEY_HISTORY, historyToJson(s.history).toString())
                .putString(KEY_SETTINGS, settingsToJson(s.settings).toString())
                .apply()
        } catch (_: Throwable) {
            // Persistence failure must never break live guidance.
        }
    }

    private fun settingsToJson(s: RecognitionSettings): JSONObject = JSONObject()
        .put("targetBandTop", s.targetBandTop.toDouble())
        .put("targetBandBottom", s.targetBandBottom.toDouble())
        .put("optionBandTop", s.optionBandTop.toDouble())
        .put("stableFrames", s.stableFrames)
        .put("scanIntervalMs", s.scanIntervalMs)

    private fun parseSettings(o: JSONObject): RecognitionSettings {
        val defaults = RecognitionSettings()
        return RecognitionSettings(
            targetBandTop = o.optDouble("targetBandTop", defaults.targetBandTop.toDouble()).toFloat(),
            targetBandBottom = o.optDouble("targetBandBottom", defaults.targetBandBottom.toDouble()).toFloat(),
            optionBandTop = o.optDouble("optionBandTop", defaults.optionBandTop.toDouble()).toFloat(),
            stableFrames = o.optInt("stableFrames", defaults.stableFrames),
            scanIntervalMs = o.optLong("scanIntervalMs", defaults.scanIntervalMs)
        )
    }

    private fun optionsToJson(list: List<BoardOption>): JSONArray = JSONArray().also { arr ->
        list.forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("value", item.value)
                    .put("remaining", item.remaining)
            )
        }
    }

    private fun parseOptions(arr: JSONArray?): List<BoardOption> {
        if (arr == null) return emptyList()
        val out = ArrayList<BoardOption>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += BoardOption(
                id = o.optString("id", "o-$i"),
                value = o.optInt("value"),
                remaining = o.optInt("remaining", 1).coerceIn(0, 999)
            )
        }
        return out
    }

    private fun targetsToJson(list: List<BoardTarget>): JSONArray = JSONArray().also { arr ->
        list.forEach { item ->
            arr.put(JSONObject().put("id", item.id).put("value", item.value))
        }
    }

    private fun parseTargets(arr: JSONArray?): List<BoardTarget> {
        if (arr == null) return emptyList()
        val out = ArrayList<BoardTarget>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += BoardTarget(o.optString("id", "t-$i"), o.optInt("value"))
        }
        return out
    }

    private fun archiveToJson(list: List<CompletedTarget>): JSONArray = JSONArray().also { arr ->
        list.takeLast(100).forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("targetId", item.targetId)
                    .put("targetValue", item.targetValue)
                    .put("clearedAt", item.clearedAt)
            )
        }
    }

    private fun parseArchive(arr: JSONArray?): List<CompletedTarget> {
        if (arr == null) return emptyList()
        val out = ArrayList<CompletedTarget>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += CompletedTarget(
                id = o.optString("id", "done-$i"),
                targetId = o.optString("targetId"),
                targetValue = o.optInt("targetValue"),
                clearedAt = o.optLong("clearedAt")
            )
        }
        return out
    }

    private fun historyToJson(list: List<HistoryRecord>): JSONArray = JSONArray().also { arr ->
        list.forEach { record ->
            val result = JSONObject()
                .put("status", record.result.status.name)
                .put("nodes", record.result.nodes)
                .put("truncated", record.result.truncated)
                .put("elapsedMs", record.result.elapsedMs)
                .put("steps", JSONArray().also { steps ->
                    record.result.steps.forEach { step ->
                        steps.put(
                            JSONObject()
                                .put("targetId", step.targetId)
                                .put("targetValue", step.targetValue)
                                .put("uses", JSONArray().also { uses ->
                                    step.uses.forEach { use ->
                                        uses.put(
                                            JSONObject()
                                                .put("value", use.value)
                                                .put("count", use.count)
                                                .put("remainingBefore", use.remainingBefore)
                                                .put("remainingAfter", use.remainingAfter)
                                        )
                                    }
                                })
                        )
                    }
                })
                .put("uncovered", JSONArray().also { uncovered ->
                    record.result.uncovered.forEach { item ->
                        uncovered.put(JSONObject().put("targetId", item.targetId).put("targetValue", item.targetValue))
                    }
                })
            arr.put(
                JSONObject()
                    .put("id", record.id)
                    .put("createdAt", record.createdAt)
                    .put("source", record.source)
                    .put("options", optionsToJson(record.options))
                    .put("targets", targetsToJson(record.targets))
                    .put("result", result)
                    .put("completedCount", record.completedCount)
                    .put("signature", record.signature)
            )
        }
    }

    private fun parseHistory(raw: String?): List<HistoryRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = JSONArray(raw)
        val out = ArrayList<HistoryRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val r = o.optJSONObject("result") ?: continue
            val status = try {
                PlanStatus.valueOf(r.optString("status", "WAITING"))
            } catch (_: Throwable) {
                PlanStatus.WAITING
            }
            val steps = mutableListOf<PlanStep>()
            val stepsArr = r.optJSONArray("steps")
            if (stepsArr != null) {
                for (si in 0 until stepsArr.length()) {
                    val so = stepsArr.optJSONObject(si) ?: continue
                    val uses = mutableListOf<PlannedUse>()
                    val usesArr = so.optJSONArray("uses")
                    if (usesArr != null) {
                        for (ui in 0 until usesArr.length()) {
                            val uo = usesArr.optJSONObject(ui) ?: continue
                            uses += PlannedUse(
                                value = uo.optInt("value"),
                                count = uo.optInt("count"),
                                remainingBefore = uo.optInt("remainingBefore"),
                                remainingAfter = uo.optInt("remainingAfter")
                            )
                        }
                    }
                    steps += PlanStep(so.optString("targetId"), so.optInt("targetValue"), uses)
                }
            }
            val uncovered = mutableListOf<UncoveredTarget>()
            val uncoveredArr = r.optJSONArray("uncovered")
            if (uncoveredArr != null) {
                for (ui in 0 until uncoveredArr.length()) {
                    val uo = uncoveredArr.optJSONObject(ui) ?: continue
                    uncovered += UncoveredTarget(uo.optString("targetId"), uo.optInt("targetValue"))
                }
            }
            out += HistoryRecord(
                id = o.optString("id", "history-$i"),
                createdAt = o.optLong("createdAt"),
                source = o.optString("source"),
                options = parseOptions(o.optJSONArray("options")),
                targets = parseTargets(o.optJSONArray("targets")),
                result = PlanResult(
                    status = status,
                    steps = steps,
                    uncovered = uncovered,
                    nodes = r.optInt("nodes"),
                    truncated = r.optBoolean("truncated"),
                    elapsedMs = r.optLong("elapsedMs")
                ),
                completedCount = o.optInt("completedCount"),
                signature = o.optString("signature")
            )
        }
        return out
    }
}
