package com.signaldesk.companion

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {

    companion object {
        const val CHANNEL_ID = "signaldesk_capture_channel"
        const val NOTIFICATION_ID = 4041

        const val ACTION_START = "com.signaldesk.companion.START"
        const val ACTION_PAUSE = "com.signaldesk.companion.PAUSE"
        const val ACTION_RESUME = "com.signaldesk.companion.RESUME"
        const val ACTION_STOP = "com.signaldesk.companion.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_COMPANION_TOKEN = "companion_token"

        const val BROADCAST_STATUS = "com.signaldesk.companion.STATUS_UPDATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_SENT_COUNT = "sent_count"
        const val EXTRA_MESSAGE = "message"

        private const val CAPTURE_INTERVAL_MS = 350L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var displayManager: DisplayManager? = null

    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDpi = 320
    private var currentRotation = -1
    private val isResizing = AtomicBoolean(false)

    private var serverUrl: String = ""
    private var pairingCode: String = ""
    private var sessionId: String = ""
    private var companionToken: String = ""
    private val isPaused = AtomicBoolean(false)
    private val isUploading = AtomicBoolean(false)
    private var sentCount = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && virtualDisplay != null && !isPaused.get()) {
                captureHandler?.post { syncRotationIfNeeded() }
            }
        }
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!isPaused.get()) {
                grabAndUploadFrame()
            }
            captureHandler?.postDelayed(this, CAPTURE_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (virtualDisplay != null && !isPaused.get()) {
            captureHandler?.post { syncRotationIfNeeded() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: ""
                pairingCode = intent.getStringExtra(EXTRA_PAIRING_CODE) ?: ""
                sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
                companionToken = intent.getStringExtra(EXTRA_COMPANION_TOKEN) ?: ""
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    broadcastState("stopped", "Screen capture permission nahi mili.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                isPaused.set(false)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    startForeground(
        NOTIFICATION_ID,
        buildNotification(paused = false),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    )
} else {
    startForeground(NOTIFICATION_ID, buildNotification(paused = false))
}
                startProjection(resultCode, resultData)
                broadcastState("sharing", "Screen sharing chalu hai (Portrait + Landscape auto-rotation ON).")
            }

            ACTION_PAUSE -> {
                isPaused.set(true)
                updateNotification(paused = true)
                broadcastState("paused", "Sharing PAUSED hai. Password/OTP/balance safe hai.")
                scope.launch {
                    if (serverUrl.isNotBlank() && pairingCode.isNotBlank()) {
                        ApiClient.updateState(serverUrl, pairingCode, "paused", sessionId, companionToken)
                    }
                }
            }

            ACTION_RESUME -> {
                isPaused.set(false)
                updateNotification(paused = false)
                captureHandler?.post { syncRotationIfNeeded() }
                broadcastState("sharing", "Sharing RESUME ho gayi hai.")
            }

            ACTION_STOP -> {
                val url = serverUrl
                val code = pairingCode
                val sid = sessionId
                val tok = companionToken
                scope.launch {
                    if (url.isNotBlank() && code.isNotBlank()) {
                        ApiClient.updateState(url, code, "stopped", sid, tok)
                    }
                }
                stopProjection()
                broadcastState("stopped", "Sharing band kar di gayi hai.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private data class CaptureMetrics(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val rotation: Int
    )

    private fun computeTargetCaptureMetrics(): CaptureMetrics {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        if (display != null) {
            display.getRealMetrics(metrics)
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }

        var rawW = metrics.widthPixels
        var rawH = metrics.heightPixels
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                rawW = bounds.width()
                rawH = bounds.height()
            }
        }

        val rotation = display?.rotation ?: Surface.ROTATION_0
        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        if (isLandscape && rawH > rawW) {
            val tmp = rawW
            rawW = rawH
            rawH = tmp
        } else if (!isLandscape && rawW > rawH) {
            val tmp = rawW
            rawW = rawH
            rawH = tmp
        }

        // Preserve full 1080p short-side resolution so BOTH portrait (1080x2400) and rotated landscape (2400x1080)
        // keep razor-sharp candle wicks, M1 labels, and price text without 648px blur!
        val minSide = minOf(rawW, rawH).coerceAtLeast(360)
        val scale = if (minSide > 1080) 1080f / minSide else 1f
        val w = ((rawW * scale).toInt() and 0x7FFFFFFE).coerceAtLeast(360)
        val h = ((rawH * scale).toInt() and 0x7FFFFFFE).coerceAtLeast(360)
        val dpi = (metrics.densityDpi * scale).toInt().coerceAtLeast(120)
        return CaptureMetrics(w, h, dpi, rotation)
    }

    private fun syncRotationIfNeeded(): Boolean {
        val vd = virtualDisplay ?: return false
        val target = computeTargetCaptureMetrics()
        if (target.width == currentWidth && target.height == currentHeight && target.rotation == currentRotation) {
            return false
        }
        if (!isResizing.compareAndSet(false, true)) return true

        try {
            val newReader = ImageReader.newInstance(target.width, target.height, PixelFormat.RGBA_8888, 2)
            val oldReader = imageReader
            vd.resize(target.width, target.height, target.dpi)
            vd.setSurface(newReader.surface)
            imageReader = newReader
            oldReader?.close()

            currentWidth = target.width
            currentHeight = target.height
            currentDpi = target.dpi
            currentRotation = target.rotation
            val orientLabel = if (target.width > target.height) "Landscape" else "Portrait"
            broadcastState("sharing", "Screen rotate hui ($orientLabel ${target.width}x${target.height}) — capture active.")
        } catch (_: Exception) {
            // Ignore transient surface swap error during rotation animation; next tick retries cleanly
        } finally {
            isResizing.set(false)
        }
        return true
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)

        val initial = computeTargetCaptureMetrics()
        currentWidth = initial.width
        currentHeight = initial.height
        currentDpi = initial.dpi
        currentRotation = initial.rotation

        captureThread = HandlerThread("SignalDeskCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopProjection()
                broadcastState("stopped", "System ne screen sharing band ki.")
                stopSelf()
            }
        }, captureHandler)


        imageReader = ImageReader.newInstance(initial.width, initial.height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SignalDeskReadOnlyFeed",
            initial.width,
            initial.height,
            initial.dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            captureHandler
        )


        displayManager?.registerDisplayListener(displayListener, captureHandler)
        captureHandler?.postDelayed(captureRunnable, 900L)
    }

    private fun grabAndUploadFrame() {
        if (isUploading.get() || isPaused.get() || isResizing.get()) return
        if (syncRotationIfNeeded()) {
            // Wait for the resized VirtualDisplay to produce a fresh rotated frame
            return
        }

        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val frameW = image.width
            val frameH = image.height
            val rawBitmap = Bitmap.createBitmap(
                frameW + rowPadding / pixelStride,
                frameH,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            val finalBitmap = if (rowPadding == 0) {
                rawBitmap
            } else {
                val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, frameW, frameH)
                rawBitmap.recycle()
                cropped
            }

            val baos = ByteArrayOutputStream()
            val mimeType: String
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                finalBitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 92, baos)
                mimeType = "image/webp"
            } else {
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                mimeType = "image/jpeg"
            }
            finalBitmap.recycle()

            val imageBytes = baos.toByteArray()
            isUploading.set(true)

            scope.launch {
                try {
                    val res = ApiClient.sendFrameRaw(
                        baseUrl = serverUrl,
                        pairingCode = pairingCode,
                        imageBytes = imageBytes,
                        mimeType = mimeType,
                        sharingState = "sharing",
                        sessionId = sessionId,
                        companionToken = companionToken
                    )
                    if (res.ok) {
                        sentCount += 1
                        broadcastState("sharing", "Frame #$sentCount bheja gaya (${frameW}x${frameH}).")
                    } else {
                        broadcastState("sharing", res.errorHinglish ?: "Frame upload error.")
                    }
                } finally {
                    isUploading.set(false)
                }
            }
        } catch (_: Exception) {
            isUploading.set(false)
        } finally {
            image.close()
        }
    }

    private fun stopProjection() {
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        captureHandler?.removeCallbacks(captureRunnable)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        currentWidth = 0
        currentHeight = 0
        currentRotation = -1
    }

    private fun broadcastState(state: String, message: String) {
        val i = Intent(BROADCAST_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_SENT_COUNT, sentCount)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(i)
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, ScreenCaptureService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(paused: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(if (paused) "SignalDesk — Sharing Paused" else "SignalDesk — Live Chart Feed ON")
            .setContentText(
                if (paused) "Frames ruke hue hain. Resume dabakar dobara chalu karein."
                else "Password/OTP/balance se pehle Pause karein. Koi trade place nahi hota."
            )
            .setOngoing(true)
            .setContentIntent(openAppIntent)

        if (paused) {
            builder.addAction(0, "Resume", servicePendingIntent(ACTION_RESUME, 102))
        } else {
            builder.addAction(0, "Pause Sharing", servicePendingIntent(ACTION_PAUSE, 101))
        }
        builder.addAction(0, "Stop", servicePendingIntent(ACTION_STOP, 103))

        return builder.build()
    }

    private fun updateNotification(paused: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(paused))
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SignalDesk Screen Sharing",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Read-only 1M chart frame sharing controls (Pause / Resume / Stop)."
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        stopProjection()
        scope.cancel()
        super.onDestroy()
    }
}
