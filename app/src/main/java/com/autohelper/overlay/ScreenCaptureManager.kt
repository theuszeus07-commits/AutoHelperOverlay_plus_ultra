package com.autohelper.overlay

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Detection(val cx: Double, val cy: Double, val confidence: Float)

/**
 * Captura a tela (MediaProjection + ImageReader) a cada 150 ms em ~720p e procura
 * o botão roxo "x2" (círculo roxo + mão amarela) ignorando o cenário de fundo.
 *
 * Detecção:
 *  1) máscara HSV roxa -> contornos -> candidatos circulares
 *  2) máscara HSV amarela dentro do candidato (a mão)
 *  3) Template Matching multi-escala com a imagem de referência (se existir)
 */
class ScreenCaptureManager(
    private val context: Context,
    private val projection: MediaProjection,
    private val onTarget: (x: Float, y: Float, confidence: Float) -> Unit,
    private val onConfidence: (confidence: Float) -> Unit
) {

    companion object {
        private const val TAG = "ScreenCapture"

        const val FRAME_INTERVAL_MS = 150L
        const val CAPTURE_SHORT_SIDE = 720
        const val COOLDOWN_MS = 1000L

        // HSV do OpenCV (H: 0..179). Medido no vídeo: roxo H~136, S~133, V~227
        private const val PURPLE_H_MIN = 122.0
        private const val PURPLE_H_MAX = 152.0
        private const val PURPLE_S_MIN = 50.0
        private const val PURPLE_V_MIN = 110.0

        // Mão amarela
        private const val YELLOW_H_MIN = 14.0
        private const val YELLOW_H_MAX = 38.0
        private const val YELLOW_S_MIN = 80.0
        private const val YELLOW_V_MIN = 160.0

        private val TEMPLATE_SIZES = intArrayOf(40, 44, 48, 52, 56)
        private const val CANDIDATE_SIZE = 64
    }

    private val thread = HandlerThread("AutoHelperCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var screenW = 0
    private var screenH = 0
    private var running = false
    private var released = false
    private var cooldownUntil = 0L

    private var rawMat: Mat? = null
    private var bytes = ByteArray(0)
    private var templates: List<Mat> = emptyList()
    private val openCvOk: Boolean = try {
        OpenCVLoader.initLocal()
    } catch (e: Throwable) {
        Log.e(TAG, "Falha ao iniciar OpenCV", e)
        false
    }

    // ---------------------------------------------------------------- controle

    fun start() {
        handler.post {
            if (released) return@post
            if (!openCvOk) {
                Log.e(TAG, "OpenCV indisponível")
                return@post
            }
            reloadTemplates()
            ensureDisplay(attach = true)
            cooldownUntil = 0L
            running = true
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
    }

    fun stop() {
        handler.post {
            running = false
            handler.removeCallbacks(tick)
            try {
                virtualDisplay?.surface = null
            } catch (e: Exception) {
                Log.w(TAG, "stop surface", e)
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        handler.post {
            running = false
            handler.removeCallbacks(tick)
            try { virtualDisplay?.release() } catch (e: Exception) { }
            virtualDisplay = null
            try { reader?.close() } catch (e: Exception) { }
            reader = null
            rawMat?.release()
            rawMat = null
            templates.forEach { it.release() }
            templates = emptyList()
        }
        thread.quitSafely()
    }

    // ----------------------------------------------------------------- display

    private fun ensureDisplay(attach: Boolean) {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val w = dm.widthPixels
        val h = dm.heightPixels

        val sameSize = reader != null && virtualDisplay != null && w == screenW && h == screenH
        if (sameSize) {
            if (attach) virtualDisplay?.surface = reader?.surface
            return
        }

        screenW = w
        screenH = h
        val scale = min(1f, CAPTURE_SHORT_SIDE.toFloat() / min(w, h).toFloat())
        val capW = max(2, (w * scale).roundToInt())
        val capH = max(2, (h * scale).roundToInt())

        val newReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "AutoHelperCapture",
                capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, null
            )
        } else {
            vd.resize(capW, capH, dm.densityDpi)
            vd.surface = newReader.surface
        }
        val old = reader
        reader = newReader
        try { old?.close() } catch (e: Exception) { }
        Log.i(TAG, "Captura: tela ${w}x$h -> frame ${capW}x$capH")
    }

    // -------------------------------------------------------------------- loop

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val t0 = SystemClock.elapsedRealtime()
            try {
                processFrame()
            } catch (e: Throwable) {
                Log.e(TAG, "Erro no frame", e)
            }
            val dt = SystemClock.elapsedRealtime() - t0
            if (running) handler.postDelayed(this, max(10L, FRAME_INTERVAL_MS - dt))
        }
    }

    private fun processFrame() {
        ensureDisplay(attach = false)
        val image = reader?.acquireLatestImage() ?: return
        try {
            if (SystemClock.elapsedRealtime() < cooldownUntil) return

            val plane = image.planes[0]
            val buf = plane.buffer
            val matW = plane.rowStride / plane.pixelStride
            val imgW = image.width
            val imgH = image.height

            var m = rawMat
            if (m == null || m.cols() != matW || m.rows() != imgH) {
                m?.release()
                m = Mat(imgH, matW, CvType.CV_8UC4)
                rawMat = m
            }
            val total = matW * imgH * 4
            if (bytes.size != total) bytes = ByteArray(total)
            val n = min(buf.remaining(), total)
            buf.get(bytes, 0, n)
            m.put(0, 0, bytes)

            val frame = Mat(m, Rect(0, 0, imgW, imgH))
            val best: Detection? = try {
                detect(frame)
            } finally {
                frame.release()
            }

            if (best == null) {
                onConfidence(0f)
                return
            }
            onConfidence(best.confidence)
            if (best.confidence >= Prefs.threshold(context)) {
                cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
                val realX = (best.cx * screenW / imgW).toFloat()
                val realY = (best.cy * screenH / imgH).toFloat()
                Log.i(TAG, "Alvo ${(best.confidence * 100).roundToInt()}% em ($realX, $realY)")
                onTarget(realX, realY, best.confidence)
            }
        } finally {
            image.close()
        }
    }

    // ---------------------------------------------------------------- template

    private fun reloadTemplates() {
        templates.forEach { it.release() }
        templates = emptyList()

        val bmp = try {
            val f = Prefs.templateFile(context)
            if (f.exists()) {
                BitmapFactory.decodeFile(f.path)
            } else {
                context.assets.open("template_x2.png").use { BitmapFactory.decodeStream(it) }
            }
        } catch (e: Exception) {
            null
        } ?: return

        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

        // recorte central (80%) para ignorar cantos / fundo / texto "x2"
        val ix = (gray.cols() * 0.10).toInt()
        val iy = (gray.rows() * 0.10).toInt()
        val roi = Mat(gray, Rect(ix, iy, gray.cols() - 2 * ix, gray.rows() - 2 * iy))

        val list = ArrayList<Mat>()
        for (s in TEMPLATE_SIZES) {
            val out = Mat()
            Imgproc.resize(roi, out, Size(s.toDouble(), s.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            list.add(out)
        }
        roi.release()
        gray.release()
        rgba.release()
        bmp.recycle()
        templates = list
        Log.i(TAG, "Template carregado (${list.size} escalas)")
    }

    // --------------------------------------------------------------- detecção

    private fun clamp01(v: Double): Double = min(1.0, max(0.0, v))

    private fun detect(frame: Mat): Detection? {
        val tmp = ArrayList<Mat>()
        val contours = ArrayList<MatOfPoint>()
        fun newMat(): Mat {
            val m = Mat()
            tmp.add(m)
            return m
        }
        fun sub(m: Mat, r: Rect): Mat {
            val s = Mat(m, r)
            tmp.add(s)
            return s
        }

        try {
            val fw = frame.cols()
            val fh = frame.rows()

            val rgb = newMat()
            Imgproc.cvtColor(frame, rgb, Imgproc.COLOR_RGBA2RGB)
            val hsv = newMat()
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

            val purple = newMat()
            Core.inRange(
                hsv,
                Scalar(PURPLE_H_MIN, PURPLE_S_MIN, PURPLE_V_MIN),
                Scalar(PURPLE_H_MAX, 255.0, 255.0),
                purple
            )
            val yellow = newMat()
            Core.inRange(
                hsv,
                Scalar(YELLOW_H_MIN, YELLOW_S_MIN, YELLOW_V_MIN),
                Scalar(YELLOW_H_MAX, 255.0, 255.0),
                yellow
            )

            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
            tmp.add(kernel)
            val closed = newMat()
            Imgproc.morphologyEx(purple, closed, Imgproc.MORPH_CLOSE, kernel)

            Imgproc.findContours(closed, contours, newMat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            if (contours.isEmpty()) return null

            val shortSide = min(fw, fh).toDouble()
            val minD = shortSide * 0.06
            val maxD = shortSide * 0.32

            val gray: Mat? = if (templates.isNotEmpty()) {
                val g = newMat()
                Imgproc.cvtColor(rgb, g, Imgproc.COLOR_RGB2GRAY)
                g
            } else null

            contours.sortByDescending { Imgproc.contourArea(it) }

            var best: Detection? = null
            var checked = 0
            for (c in contours) {
                if (checked >= 12) break
                val r = Imgproc.boundingRect(c)
                val w = r.width
                val h = r.height
                if (w < minD || w > maxD || h < minD || h > maxD) continue
                val aspect = w.toDouble() / h.toDouble()
                if (aspect < 0.70 || aspect > 1.40) continue
                val area = Imgproc.contourArea(c)
                val extent = area / (w.toDouble() * h.toDouble())
                if (extent < 0.50 || extent > 0.95) continue
                checked++

                // 1) forma
                val roundScore = clamp01(1.0 - abs(extent - 0.785) / 0.30)
                val aspectScore = clamp01(1.0 - abs(aspect - 1.0) / 0.35)

                // 2) preenchimento roxo dentro do círculo inscrito
                val purpleRoi = sub(purple, r)
                val circle = Mat.zeros(h, w, CvType.CV_8UC1)
                tmp.add(circle)
                Imgproc.circle(circle, Point(w / 2.0, h / 2.0), min(w, h) / 2, Scalar(255.0), -1)
                val inter = newMat()
                Core.bitwise_and(purpleRoi, circle, inter)
                val circleArea = Core.countNonZero(circle).toDouble()
                val fill = if (circleArea > 0) Core.countNonZero(inter) / circleArea else 0.0
                val purpleScore = clamp01((fill - 0.35) / 0.35)

                // 3) mão amarela na região central
                val cw = (w * 0.6).toInt()
                val ch = (h * 0.6).toInt()
                if (cw < 2 || ch < 2) continue
                val central = Rect(r.x + (w * 0.2).toInt(), r.y + (h * 0.2).toInt(), cw, ch)
                val yellowRoi = sub(yellow, central)
                val yRatio = Core.countNonZero(yellowRoi).toDouble() / (cw.toDouble() * ch.toDouble())
                val yellowScore = when {
                    yRatio < 0.03 -> 0.0
                    yRatio < 0.10 -> (yRatio - 0.03) / 0.07
                    yRatio <= 0.50 -> 1.0
                    else -> clamp01(1.0 - (yRatio - 0.50) / 0.30)
                }
                if (yellowScore < 0.3) continue

                val structure = 0.20 * roundScore + 0.15 * aspectScore + 0.35 * purpleScore + 0.30 * yellowScore

                // 4) Template Matching multi-escala (se houver template)
                var confidence = structure
                if (gray != null) {
                    val pad = (w * 0.10).toInt()
                    val x0 = max(0, r.x - pad)
                    val y0 = max(0, r.y - pad)
                    val x1 = min(fw, r.x + w + pad)
                    val y1 = min(fh, r.y + h + pad)
                    val candRoi = sub(gray, Rect(x0, y0, x1 - x0, y1 - y0))
                    val cand = newMat()
                    Imgproc.resize(
                        candRoi, cand,
                        Size(CANDIDATE_SIZE.toDouble(), CANDIDATE_SIZE.toDouble()),
                        0.0, 0.0, Imgproc.INTER_AREA
                    )
                    var corr = 0.0
                    for (t in templates) {
                        val res = newMat()
                        Imgproc.matchTemplate(cand, t, res, Imgproc.TM_CCOEFF_NORMED)
                        val mm = Core.minMaxLoc(res)
                        if (!mm.maxVal.isNaN()) corr = max(corr, mm.maxVal)
                    }
                    confidence = 0.65 * structure + 0.35 * max(0.0, corr)
                }

                if (best == null || confidence > best.confidence) {
                    best = Detection(r.x + w / 2.0, r.y + h / 2.0, confidence.toFloat())
                }
            }
            return best
        } finally {
            contours.forEach { it.release() }
            tmp.forEach { it.release() }
        }
    }
}
