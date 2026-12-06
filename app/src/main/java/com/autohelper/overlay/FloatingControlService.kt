package com.autohelper.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

class FloatingControlService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val ACTION_STOP = "com.autohelper.overlay.STOP"

        private const val CHANNEL_ID = "autohelper_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var running = false
    }

    private lateinit var wm: WindowManager
    private var overlayView: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var btnPlay: ImageButton
    private lateinit var txtStatus: TextView

    private var projection: MediaProjection? = null
    private var capture: ScreenCaptureManager? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var active = false
    private var shuttingDown = false
    @Volatile private var lastConfidence = 0f
    @Volatile private var lastClickAt = 0L
    private var lastStatusUpdate = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        startAsForeground()

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (code != Activity.RESULT_OK || data == null || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            null
        }
        if (proj == null) {
            Toast.makeText(this, "Não foi possível iniciar a captura de tela", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        // Android 14+: o callback precisa ser registrado antes de criar o VirtualDisplay
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { shutdown() }
            }
        }, mainHandler)
        projection = proj

        capture = ScreenCaptureManager(
            applicationContext,
            proj,
            onTarget = { x, y, conf -> handleTarget(x, y, conf) },
            onConfidence = { conf -> handleConfidence(conf) }
        )

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showOverlay()
        running = true
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------ foreground

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AutoHelper Overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AutoHelper Overlay")
            .setContentText("Menu flutuante ativo")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // --------------------------------------------------------------- overlay

    private fun showOverlay() {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_control, null)
        btnPlay = view.findViewById(R.id.btnPlayPause)
        txtStatus = view.findViewById(R.id.txtStatus)
        val btnClose = view.findViewById<ImageButton>(R.id.btnClose)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 200
        }

        btnPlay.setOnClickListener { togglePlay() }
        btnClose.setOnClickListener { shutdown() }
        makeDraggable(view)

        wm.addView(view, layoutParams)
        overlayView = view
        updateStatusUi()
    }

    private fun makeDraggable(view: View) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layoutParams.x
                    startY = layoutParams.y
                    touchX = e.rawX
                    touchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    layoutParams.x = startX + (e.rawX - touchX).toInt()
                    layoutParams.y = startY + (e.rawY - touchY).toInt()
                    try {
                        wm.updateViewLayout(view, layoutParams)
                    } catch (ex: Exception) {
                    }
                    true
                }
                else -> false
            }
        }
    }

    // --------------------------------------------------------------- controle

    private fun togglePlay() {
        if (!active) {
            val acc = AutoClickAccessibilityService.instance
            if (acc == null) {
                Toast.makeText(this, "Ative o serviço de acessibilidade do AutoHelper primeiro", Toast.LENGTH_LONG).show()
                return
            }
            active = true
            lastConfidence = 0f
            capture?.start()
            acc.startAntiAfk()
        } else {
            active = false
            capture?.stop()
            AutoClickAccessibilityService.instance?.stopAntiAfk()
        }
        btnPlay.setImageResource(
            if (active) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        updateStatusUi()
    }

    private fun updateStatusUi() {
        val t = if (!active) {
            "Pausado"
        } else {
            val recentClick = SystemClock.elapsedRealtime() - lastClickAt < 1500
            when {
                recentClick -> "Clicou!"
                lastConfidence > 0f -> "Ativo · ${(lastConfidence * 100).roundToInt()}%"
                else -> "Ativo"
            }
        }
        txtStatus.text = t
        txtStatus.setTextColor(if (active) 0xFF69F0AE.toInt() else 0xFFFFFFFF.toInt())
    }

    // Chamados pela thread de captura
    private fun handleTarget(x: Float, y: Float, conf: Float) {
        AutoClickAccessibilityService.instance?.tap(x, y, AutoClickAccessibilityService.TAP_DURATION_MS)
        lastClickAt = SystemClock.elapsedRealtime()
        lastConfidence = conf
        mainHandler.post { if (!shuttingDown) updateStatusUi() }
    }

    private fun handleConfidence(conf: Float) {
        lastConfidence = conf
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusUpdate > 400) {
            lastStatusUpdate = now
            mainHandler.post { if (!shuttingDown && overlayView != null) updateStatusUi() }
        }
    }

    // ---------------------------------------------------------------- limpeza

    private fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        active = false
        AutoClickAccessibilityService.instance?.stopAntiAfk()
        capture?.release()
        capture = null
        try {
            projection?.stop()
        } catch (e: Exception) {
        }
        projection = null
        overlayView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        overlayView = null
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        running = false
        super.onDestroy()
    }
}
