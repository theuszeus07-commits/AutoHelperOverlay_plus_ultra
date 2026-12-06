package com.autohelper.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlin.random.Random

class AutoClickAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AutoClickService"

        @Volatile
        var instance: AutoClickAccessibilityService? = null

        const val TAP_DURATION_MS = 50L
        const val AFK_MIN_MS = 8 * 60 * 1000L
        const val AFK_MAX_MS = 14 * 60 * 1000L

        // Coordenada neutra do Anti-AFK (canto inferior esquerdo, em fração da tela)
        const val AFK_X_FRACTION = 0.04f
        const val AFK_Y_FRACTION = 0.88f
    }

    private val handler = Handler(Looper.getMainLooper())
    private var afkRunning = false

    private val afkRunnable = object : Runnable {
        override fun run() {
            if (!afkRunning) return
            val dm = resources.displayMetrics
            tap(dm.widthPixels * AFK_X_FRACTION, dm.heightPixels * AFK_Y_FRACTION, TAP_DURATION_MS)
            scheduleNextAfk()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Serviço de acessibilidade conectado")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Não precisamos ler eventos; o serviço só executa toques.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopAntiAfk()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAntiAfk()
        instance = null
        super.onDestroy()
    }

    /** Toque rápido em (x, y) em pixels reais da tela. */
    fun tap(x: Float, y: Float, durationMs: Long = TAP_DURATION_MS) {
        handler.post {
            try {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
                Log.e(TAG, "Falha ao enviar toque", e)
            }
        }
    }

    fun startAntiAfk() {
        handler.post {
            afkRunning = true
            handler.removeCallbacks(afkRunnable)
            scheduleNextAfk()
        }
    }

    fun stopAntiAfk() {
        handler.post {
            afkRunning = false
            handler.removeCallbacks(afkRunnable)
        }
    }

    private fun scheduleNextAfk() {
        val delay = Random.nextLong(AFK_MIN_MS, AFK_MAX_MS + 1)
        Log.i(TAG, "Próximo toque Anti-AFK em ${delay / 1000}s")
        handler.postDelayed(afkRunnable, delay)
    }
}
