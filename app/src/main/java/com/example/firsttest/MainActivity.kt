package com.example.firsttest

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.*
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Size
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.task.core.BaseOptions
import org.tensorflow.lite.task.vision.detector.ObjectDetector
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var viewFinder: PreviewView
    private lateinit var hudText: TextView
    private lateinit var overlay: DrawingOverlay
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    // TFLite detector (lazy init)
    private var objectDetector: ObjectDetector? = null

    // Temporal smoothing
    private val smoother = TemporalSmoother(windowMs = 1300L)

    // ROI fractions (relative to UPRIGHT frame)
    private val ROI_LEFT_F  = 0.12f
    private val ROI_RIGHT_F = 0.88f
    private val ROI_TOP_F   = 0.38f
    private val ROI_BOT_F   = 0.96f

    // TTS
    private var tts: TextToSpeech? = null
    private var lastAnnounced: String? = null
    private val speakEnabled = true
    private val speakCooldownMs = 2000L
    private var lastSpeakAt = 0L

    // --- MQTT ---
    private lateinit var mqtt: MqttHelper
    private var mqttUri: String = "tcp://192.168.4.2:1883"  // now mutable (editable in UI)
    private val MQTT_TOPIC ="restaurant/customers"

    // Simple editor UI elements
    private lateinit var uriPanel: LinearLayout
    private lateinit var edtMqttUri: EditText
    private lateinit var btnApplyUri: Button

    private val PREFS_NAME = "firsttest_prefs"
    private val KEY_MQTT_URI = "mqtt_uri"

    private fun loadSavedMqttUri(defaultUri: String): String {
        val p = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return p.getString(KEY_MQTT_URI, defaultUri) ?: defaultUri
    }
    private fun saveMqttUri(uri: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_MQTT_URI, uri)
            .apply()
    }
    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else hudText.text = "Camera permission denied"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        hudText    = findViewById(R.id.hudText)
        overlay    = findViewById(R.id.overlay)

        viewFinder.scaleType = PreviewView.ScaleType.FILL_CENTER

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }

        // Init TTS (UK voice)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                tts?.setSpeechRate(1.0f)
            }
        }
        mqttUri = loadSavedMqttUri(mqttUri) // use saved value if present

        // Init MQTT (using current mqttUri)
        mqtt = MqttHelper(mqttUri, MQTT_TOPIC)
        mqtt.connect()

        // Add the simple MQTT URL editor panel under the status
        addMqttUriEditorPanel()
    }

    /** Adds a small panel (label + text field + apply button) under the status line. */
    private fun addMqttUriEditorPanel() {
        uriPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            // Subtle translucent background for readability over camera preview
            setBackgroundColor(0xAA000000.toInt())
        }

        val lbl = TextView(this).apply {
            text = "MQTT broker URI"
            setTextColor(Color.WHITE)
        }
        edtMqttUri = EditText(this).apply {
            setText(mqttUri)
            setTextColor(Color.WHITE)
            setHintTextColor(0x88FFFFFF.toInt())
            setBackgroundColor(0x33000000)
        }



        btnApplyUri = Button(this).apply {
            text = "Apply"
            setOnClickListener {
                val newUri = edtMqttUri.text.toString().trim()
                if (newUri.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter a valid URI", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (newUri == mqttUri) {
                    Toast.makeText(this@MainActivity, "MQTT URI unchanged", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                try {
                    mqtt.close()
                } catch (_: Throwable) {}
                mqttUri = newUri
                saveMqttUri(newUri);
                mqtt = MqttHelper(mqttUri, MQTT_TOPIC)
                mqtt.connect()
                Toast.makeText(this@MainActivity, "Connecting to $mqttUri …", Toast.LENGTH_SHORT).show()
            }
        }

        uriPanel.addView(lbl)
        uriPanel.addView(edtMqttUri, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        uriPanel.addView(btnApplyUri)

        // Place at top; after hudText is laid out, push panel just below it
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            // Temporary margin; we’ll correct once hudText has a height
            topMargin = dp(8)
        }
        addContentView(uriPanel, lp)

        hudText.post {
            val params = uriPanel.layoutParams as FrameLayout.LayoutParams
            params.topMargin = hudText.bottom + dp(8)
            uriPanel.layoutParams = params
        }
    }

    private fun dp(v: Int): Int =
        (resources.displayMetrics.density * v).toInt()

    private fun publishStatus(nowMs: Long, status: String, people: Int, cupsSeen: Boolean, fpsText: String) {
        val payload = JSONObject()
            .put("ts", nowMs)
            .put("status", status)
            .put("people", people)
            .put("cups", cupsSeen)
            .put("fps", fpsText)
            .toString()
        mqtt.publish(payload)
    }

    private fun ensureDetector() {
        if (objectDetector != null) return

        fun createDetector(useGpu: Boolean): ObjectDetector {
            val baseBuilder = BaseOptions.builder().setNumThreads(4)
            if (useGpu) {
                try { baseBuilder.useGpu() } catch (_: Throwable) { /* ignore */ }
            }
            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(baseBuilder.build())
                .setMaxResults(25)
                .setScoreThreshold(0.30f)
                .build()
            return ObjectDetector.createFromFileAndOptions(
                this,
                "efficientdet-lite4.tflite",
                options
            )
        }

        objectDetector = try {
            createDetector(useGpu = true)
        } catch (_: Throwable) {
            createDetector(useGpu = false)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder()
                .setTargetRotation(viewFinder.display.rotation)
                .build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setTargetResolution(Size(1280, 720))
                .build()

            val fps = FpsCounter()
            analysis.setAnalyzer(cameraExecutor) { image ->
                ensureDetector()
                fps.tick()

                val now = SystemClock.elapsedRealtime()
                val result = detectOnUprightRoiWithBoxes(image)
                val people = result.people
                val cups = result.cups
                val relBoxes = result.relBoxes

                smoother.addSample(now, people, cups)
                val smoothedPeople = smoother.maxPeople(now)
                val cupsSeenRecently = smoother.cupsSeen(now)

                val status = when {
                    smoothedPeople > 0 && !cupsSeenRecently -> "Needs serving"
                    smoothedPeople > 0 &&  cupsSeenRecently -> "Already served"
                    smoothedPeople == 0 && cupsSeenRecently -> "Needs cleaning"
                    else                                    -> "Ready"
                }

                val vw = viewFinder.width.toFloat().coerceAtLeast(1f)
                val vh = viewFinder.height.toFloat().coerceAtLeast(1f)
                val roiRectOnView = RectF(
                    vw * ROI_LEFT_F,
                    vh * ROI_TOP_F,
                    vw * ROI_RIGHT_F,
                    vh * ROI_BOT_F
                )
                val visBoxes = relBoxes.map { rb ->
                    val l = roiRectOnView.left + rb.left * roiRectOnView.width()
                    val t = roiRectOnView.top  + rb.top  * roiRectOnView.height()
                    val r = roiRectOnView.left + rb.right * roiRectOnView.width()
                    val b = roiRectOnView.top  + rb.bottom* roiRectOnView.height()
                    BoxVis(RectF(l, t, r, b), rb.label, rb.score)
                }

                runOnUiThread {
                    hudText.text = buildString {
                        append("FPS=${fps.formatted()}  ")
                        append("people=$smoothedPeople  ")
                        append("cups=${if (cupsSeenRecently) "yes" else "no"}\n")
                        append("Status: $status")
                    }

                    overlay.setContent(roiRectOnView, visBoxes)

                    if (status != lastAnnounced && now - lastSpeakAt > speakCooldownMs) {
                        if (speakEnabled) {
                            val cupsText = if (cupsSeenRecently) "with cups" else "with no cups"
                            val say = "Status: $status. People $smoothedPeople, $cupsText."
                            tts?.speak(say, TextToSpeech.QUEUE_FLUSH, null, "status")
                        }
                        publishStatus(
                            nowMs = now,
                            status = status,
                            people = smoothedPeople,
                            cupsSeen = cupsSeenRecently,
                            fpsText = fps.formatted()
                        )
                        lastAnnounced = status
                        lastSpeakAt = now
                    }
                }

                image.close()
            }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                )
            } catch (e: Exception) {
                hudText.text = "Bind failed: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Detect + return counts and boxes normalized to ROI (0..1). */
    private fun detectOnUprightRoiWithBoxes(image: ImageProxy): DetectResult {
        val detector = objectDetector ?: return DetectResult(0, 0, emptyList())

        val bmp = imageProxyToBitmap(image)
        val deg = image.imageInfo.rotationDegrees.toFloat()
        val matrix = Matrix().apply { postRotate(deg) }
        val upright = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        val roi = cropRoi(upright, ROI_LEFT_F, ROI_TOP_F, ROI_RIGHT_F, ROI_BOT_F)

        val tensor = TensorImage.fromBitmap(roi)
        val results = detector.detect(tensor)

        var people = 0
        var cups = 0
        val cupLikes = setOf("cup")

        val relBoxes = ArrayList<RelBox>(results.size)
        val w = roi.width.toFloat()
        val h = roi.height.toFloat()

        for (det in results) {
            val cat = det.categories.maxByOrNull { it.score } ?: continue
            val raw = if (cat.displayName.isNullOrBlank()) cat.label else cat.displayName
            val label = raw.lowercase(Locale.ROOT)

            if (label == "person") people += 1
            if (label in cupLikes) cups += 1

            val bb = det.boundingBox ?: continue
            val l = (bb.left / w).coerceIn(0f, 1f)
            val t = (bb.top  / h).coerceIn(0f, 1f)
            val r = ((bb.right) / w).coerceIn(0f, 1f)
            val b = ((bb.bottom)/ h).coerceIn(0f, 1f)
            relBoxes.add(RelBox(l, t, r, b, label, cat.score))
        }

        return DetectResult(people, cups, relBoxes)
    }

    private fun cropRoi(src: Bitmap, leftF: Float, topF: Float, rightF: Float, botF: Float): Bitmap {
        val w = src.width
        val h = src.height
        val left = (w * leftF).toInt().coerceIn(0, w - 1)
        val right = (w * rightF).toInt().coerceIn(left + 1, w)
        val top = (h * topF).toInt().coerceIn(0, h - 1)
        val bot = (h * botF).toInt().coerceIn(top + 1, h)
        return Bitmap.createBitmap(src, left, top, right - left, bot - top)
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val width = image.width
        val height = image.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val buffer: ByteBuffer = image.planes[0].buffer
        buffer.rewind()
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        try { objectDetector?.close() } catch (_: Throwable) {}
        try { tts?.shutdown() } catch (_: Throwable) {}
        try { mqtt.close() } catch (_: Throwable) {}
    }
}

/** Data for overlay mapping */
data class RelBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val label: String, val score: Float)
data class BoxVis(val rect: RectF, val label: String, val score: Float)
data class DetectResult(val people: Int, val cups: Int, val relBoxes: List<RelBox>)

/** Rolling-window smoother */
private class TemporalSmoother(private val windowMs: Long) {
    private val peopleSamples = ArrayDeque<Pair<Long, Int>>()
    private val cupTimes = ArrayDeque<Long>()
    fun addSample(tMs: Long, people: Int, cups: Int) {
        peopleSamples.addLast(tMs to people)
        if (cups > 0) cupTimes.addLast(tMs)
        trimOld(tMs)
    }
    fun maxPeople(nowMs: Long): Int {
        trimOld(nowMs)
        var m = 0
        for ((_, p) in peopleSamples) m = max(m, p)
        return m
    }
    fun cupsSeen(nowMs: Long): Boolean {
        trimOld(nowMs); return cupTimes.isNotEmpty()
    }
    private fun trimOld(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (peopleSamples.isNotEmpty() && peopleSamples.first().first < cutoff) peopleSamples.removeFirst()
        while (cupTimes.isNotEmpty() && cupTimes.first() < cutoff) cupTimes.removeFirst()
    }
}

/** Simple FPS helper */
private class FpsCounter {
    private var last = System.nanoTime()
    private var frames = 0
    private var fps = 0.0
    fun tick() {
        frames++
        val now = System.nanoTime()
        val dt = (now - last) / 1e9
        if (dt >= 1.0) { fps = frames / dt; frames = 0; last = now }
    }
    fun formatted(): String = (fps * 10).roundToInt().div(10.0).toString()
}

/** Overlay view that draws ROI + detection boxes */
class DrawingOverlay(context: android.content.Context, attrs: android.util.AttributeSet?) :
    android.view.View(context, attrs) {

    private var roiRect: RectF? = null
    private var boxes: List<BoxVis> = emptyList()

    private val roiPaint = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(12f, 12f), 0f)
    }
    private val boxPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textSize = 36f
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    fun setContent(roi: RectF, newBoxes: List<BoxVis>) {
        roiRect = RectF(roi)
        boxes = newBoxes
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        roiRect?.let { canvas.drawRect(it, roiPaint) }
        for (b in boxes) {
            canvas.drawRect(b.rect, boxPaint)
            val label = "${b.label} ${(b.score * 100).toInt()}%"
            canvas.drawText(label, b.rect.left + 8f, b.rect.top - 8f, textPaint)
        }
    }
}
