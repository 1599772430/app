package com.zeroclear.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the MediaProjection, converts captured buffers to bitmaps and feeds stable
 * OCR frames into [ZeroClearStore]. It stays foreground while the user is in the game.
 */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val busy = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var started = false
    private var lastProcessedAt = 0L
    @Volatile
    private var forceScanRequested = false
    private var latestBitmap: Bitmap? = null
    private var lastFrameBitmap: Bitmap? = null
    private var fullScreenWidth = 0
    private var fullScreenHeight = 0

    private val pendingProcess = Runnable { processLatest() }
    private val confirmationScan = Runnable {
        if (started && !ZeroClearStore.state.value.paused && !busy.get()) {
            forceScanRequested = true
            processLatest()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else 0
                )
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (resultCode != Activity.RESULT_OK || data == null) {
                    ZeroClearStore.setCaptureError("未取得屏幕录制授权，请回到 ZeroClear 重新开始")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startProjection(resultCode, data)
            }
            ACTION_PAUSE -> {
                if (!started) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ZeroClearStore.setCapturePaused(true)
                // Free the queued frame immediately; the most recent OCR input
                // (lastFrameBitmap) is kept for one-tap resume on a static screen.
                latestBitmap?.recycle()
                latestBitmap = null
                handler.removeCallbacks(pendingProcess)
                handler.removeCallbacks(confirmationScan)
                notificationManager().notify(NOTIFICATION_ID, buildNotification())
            }
            ACTION_RESUME -> {
                if (!started) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ZeroClearStore.setCapturePaused(false)
                notificationManager().notify(NOTIFICATION_ID, buildNotification())
                requestScan()
            }
            ACTION_SCAN -> {
                if (started) requestScan()
            }
            ACTION_STOP -> {
                started = false
                ZeroClearStore.setCaptureStopped("屏幕识别已停止")
                stopSelf()
            }
            else -> {
                if (!started) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        started = false
        releaseProjectionResources()
        latestBitmap?.recycle()
        latestBitmap = null
        busy.set(false)
        forceScanRequested = false
        lastProcessedAt = 0L
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val newProjection = manager.getMediaProjection(resultCode, data)
            if (newProjection == null) {
                fail("屏幕录制授权无效，请回到 ZeroClear 重新授权")
                return
            }
            projection = newProjection
            newProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (started) {
                        started = false
                        ZeroClearStore.setCaptureStopped("屏幕录制已结束")
                        stopSelf()
                    }
                }
            }, handler)
            if (!createVirtualDisplay()) return
            started = true
            ZeroClearStore.setCaptureStarted()
            handler.postDelayed({ requestScan() }, 350L)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to start projection", t)
            fail("无法启动屏幕捕获，请回到 ZeroClear 重新授权")
        }
    }

    private fun createVirtualDisplay(): Boolean {
        val width: Int
        val height: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(WindowManager::class.java)
            val bounds = wm.maximumWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            width = resources.displayMetrics.widthPixels
            @Suppress("DEPRECATION")
            height = resources.displayMetrics.heightPixels
        }
        fullScreenWidth = width
        fullScreenHeight = height
        if (width <= 0 || height <= 0) return false
        // Mirror into a 75% resolution surface. The board parser works in
        // normalized coordinates, so this cuts bitmap/memory/OCR cost by ~44%
        // without changing what the user sees or where the overlay sits.
        val captureWidth = (width * CAPTURE_SCALE).roundToInt().coerceAtLeast(1)
        val captureHeight = (height * CAPTURE_SCALE).roundToInt().coerceAtLeast(1)
        val density = (resources.displayMetrics.densityDpi * CAPTURE_SCALE).roundToInt()
        val newReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        newReader.setOnImageAvailableListener({ source -> onImageAvailable(source) }, handler)
        val newDisplay = projection?.createVirtualDisplay(
            "ZeroClearCapture",
            captureWidth,
            captureHeight,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            newReader.surface,
            null,
            handler
        )
        if (newDisplay == null) {
            newReader.close()
            return false
        }
        reader = newReader
        display = newDisplay
        return true
    }

    private fun onImageAvailable(source: ImageReader) {
        if (!started || ZeroClearStore.state.value.paused || ZeroClearStore.isOwnAppForeground()) {
            source.acquireLatestImage()?.close()
            return
        }
        val image = source.acquireLatestImage() ?: return
        val bitmap = try {
            imageToBitmap(image)
        } finally {
            image.close()
        } ?: return

        latestBitmap?.recycle()
        latestBitmap = bitmap
        if (busy.get()) {
            // Keep only the newest frame while ML Kit is busy. It will be processed
            // as soon as the current OCR completes, so a tap during OCR is not lost.
            return
        }
        val now = System.currentTimeMillis()
        val interval = scanInterval()
        if (forceScanRequested || now - lastProcessedAt >= interval) {
            processLatest()
        } else {
            schedulePending(now)
        }
    }

    private fun schedulePending(now: Long) {
        handler.removeCallbacks(pendingProcess)
        handler.removeCallbacks(confirmationScan)
        val interval = scanInterval()
        val delay = (interval - (now - lastProcessedAt)).coerceAtLeast(0L)
        handler.postDelayed(pendingProcess, delay)
    }

    /**
     * Processes the newest unconsumed bitmap. On an explicit "scan now" / resume with
     * a static game screen, the last frame is reused because MediaProjection may not
     * deliver a new buffer until the screen content changes.
     */
    private fun processLatest() {
        if (!started || ZeroClearStore.state.value.paused || ZeroClearStore.isOwnAppForeground() || busy.get()) return
        val now = System.currentTimeMillis()
        val interval = scanInterval()
        val next: Bitmap = latestBitmap ?: if (forceScanRequested) {
            lastFrameBitmap ?: return
        } else {
            return
        }
        if (!forceScanRequested && now - lastProcessedAt < interval) {
            schedulePending(now)
            return
        }
        handler.removeCallbacks(pendingProcess)
        handler.removeCallbacks(confirmationScan)
        if (next !== lastFrameBitmap) {
            lastFrameBitmap?.let { if (!it.isRecycled) it.recycle() }
            lastFrameBitmap = next
        }
        if (latestBitmap === next) latestBitmap = null

        forceScanRequested = false
        lastProcessedAt = now
        busy.set(true)
        runOcr(next)
    }

    /**
     * Once a board is stable there is no need to pay for full OCR every second:
     * relax the polling interval while still reacting quickly to a forced scan or a
     * changed screen candidate.
     */
    private fun scanInterval(): Long {
        val s = ZeroClearStore.state.value
        val stable = s.boardSource == "auto" && s.scanStatus.startsWith("正在实时识别")
        return if (stable) maxOf(s.settings.scanIntervalMs, 1_600L) else s.settings.scanIntervalMs
    }

    private fun runOcr(bitmap: Bitmap) {
        val overlayBounds = overlayBoundsForCapture(bitmap)
        val sheet = BoardOcrEngine.build(
            bitmap,
            ZeroClearStore.state.value.settings,
            overlayBounds
        )
        if (sheet == null) {
            runLegacyOcr(bitmap)
            return
        }
        val rowResults = arrayOfNulls<com.google.mlkit.vision.text.Text>(sheet.rows.size)

        fun recycleRows() {
            sheet.rows.forEach { row -> if (!row.isRecycled) row.recycle() }
        }

        fun processRow(row: Int) {
            if (!started || ZeroClearStore.state.value.paused || ZeroClearStore.isOwnAppForeground()) {
                recycleRows()
                finishOcr()
                return
            }
            if (row >= sheet.rows.size) {
                val results = rowResults.filterNotNull()
                val frame = BoardOcrEngine.parse(sheet, results)
                publishFrame(bitmap, frame, sheet.summary)
                recycleRows()
                finishOcr()
                return
            }
            try {
                val input = InputImage.fromBitmap(sheet.rows[row], 0)
                recognizer.process(input)
                    .addOnSuccessListener { result ->
                        rowResults[row] = result
                        processRow(row + 1)
                    }
                    .addOnFailureListener { error ->
                        ZeroClearStore.onRecognitionFailure(error.message ?: "ML Kit 识别失败")
                        recycleRows()
                        finishOcr()
                    }
            } catch (t: Throwable) {
                ZeroClearStore.onRecognitionFailure(t.message ?: "ML Kit 启动失败")
                recycleRows()
                finishOcr()
            }
        }
        processRow(0)
    }

    private fun runLegacyOcr(bitmap: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val frame = ScreenNumberParser.parse(
                    bitmap,
                    result,
                    ZeroClearStore.state.value.settings,
                    overlayBoundsForCapture(bitmap)
                )
                publishFrame(bitmap, frame, "legacy")
            }
            .addOnFailureListener { error ->
                ZeroClearStore.onRecognitionFailure(error.message ?: "ML Kit 识别失败")
            }
            .addOnCompleteListener { finishOcr() }
    }

    private fun publishFrame(
        bitmap: Bitmap,
        frame: ScreenNumberParser.RecognitionFrame,
        sheetSummary: String
    ) {
        Log.d(
            TAG,
            "OCR targets=${frame.targets.joinToString { "${if (it.negative) "-" else "+"}${it.value}" }} " +
                "options=${frame.options.joinToString { "${if (it.negative) "-" else "+"}${it.value}" }} " +
                "warnings=${frame.warnings.joinToString(";")}"
        )
        Log.d(
            TAG,
            "frame=${bitmap.width}x${bitmap.height} sheet=$sheetSummary"
        )
        ZeroClearStore.submitRecognition(frame)
    }

    private fun overlayBoundsForCapture(bitmap: Bitmap): Rect? {
        val bounds = OverlayService.windowBounds() ?: return null
        if (fullScreenWidth <= 0 || fullScreenHeight <= 0) return bounds
        val scaleX = bitmap.width.toFloat() / fullScreenWidth.toFloat()
        val scaleY = bitmap.height.toFloat() / fullScreenHeight.toFloat()
        return Rect(
            (bounds.left * scaleX).roundToInt(),
            (bounds.top * scaleY).roundToInt(),
            (bounds.right * scaleX).roundToInt(),
            (bounds.bottom * scaleY).roundToInt()
        )
    }

    private fun finishOcr() {
        busy.set(false)
        if (!started || ZeroClearStore.state.value.paused) return
        if (forceScanRequested) {
            processLatest()
        } else if (latestBitmap != null) {
            schedulePending(System.currentTimeMillis())
        } else {
            // A static screen (or a paused game) may not deliver another
            // MediaProjection buffer. Re-read the last frame once when the
            // store is still waiting for its stability confirmation.
            val s = ZeroClearStore.state.value
            if (s.scanStatus.contains("确认中")) {
                handler.removeCallbacks(confirmationScan)
                handler.postDelayed(confirmationScan, s.settings.scanIntervalMs)
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
            if (paddedWidth == image.width) {
                padded
            } else {
                val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                padded.recycle()
                cropped
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Bitmap conversion failed", t)
            null
        }
    }

    private fun fail(message: String) {
        started = false
        ZeroClearStore.setCaptureError(message)
        releaseProjectionResources()
        stopSelf()
    }

    private fun releaseProjectionResources() {
        handler.removeCallbacks(pendingProcess)
        handler.removeCallbacks(confirmationScan)
        display?.release()
        display = null
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!started || projection == null) return
        display?.release()
        display = null
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        latestBitmap?.recycle()
        latestBitmap = null
        if (createVirtualDisplay()) {
            lastProcessedAt = 0L
            requestScan()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(pendingProcess)
        handler.removeCallbacks(confirmationScan)
        if (started) {
            started = false
            ZeroClearStore.setCaptureStopped("屏幕识别已停止")
        }
        releaseProjectionResources()
        lastFrameBitmap?.let { if (!it.isRecycled) it.recycle() }
        lastFrameBitmap = null
        latestBitmap?.recycle()
        latestBitmap = null
        recognizer.close()
        instance = null
        super.onDestroy()
    }

    private fun notificationManager(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "实时屏幕识别",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "在游戏上方持续识别当前目标并指导消零"
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            40,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val paused = ZeroClearStore.state.value.paused
        val toggleAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val toggle = PendingIntent.getService(
            this,
            41,
            Intent(this, CaptureService::class.java).setAction(toggleAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            42,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIcon = if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_zero)
            .setContentTitle(if (paused) "ZeroClear · 识别已暂停" else "ZeroClear · 实时指导中")
            .setContentText("屏幕只在本机识别；在悬浮窗查看并操作当前步骤")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, toggleIcon),
                    if (paused) "恢复识别" else "暂停识别",
                    toggle
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "停止",
                    stopPi
                ).build()
            )
            .build()
    }

    private fun requestScanInternal() {
        if (!started) return
        forceScanRequested = true
        handler.post { processLatest() }
    }

    companion object {
        private const val TAG = "ZeroClear"
        const val ACTION_START = "com.zeroclear.app.action.START_CAPTURE"
        const val ACTION_PAUSE = "com.zeroclear.app.action.PAUSE_CAPTURE"
        const val ACTION_RESUME = "com.zeroclear.app.action.RESUME_CAPTURE"
        const val ACTION_SCAN = "com.zeroclear.app.action.SCAN_NOW"
        const val ACTION_STOP = "com.zeroclear.app.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "capture_data"
        private const val CAPTURE_SCALE = 0.75f
        private const val CHANNEL_ID = "zeroclear_capture_v1"
        private const val NOTIFICATION_ID = 7

        @Volatile
        private var instance: CaptureService? = null

        fun requestScan() {
            instance?.requestScanInternal()
        }

        fun sendAction(context: android.content.Context, action: String) {
            try {
                context.startService(Intent(context, CaptureService::class.java).setAction(action))
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to send capture action $action", t)
            }
        }
    }
}
