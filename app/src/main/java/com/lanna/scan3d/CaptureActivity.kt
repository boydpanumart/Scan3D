package com.lanna.scan3d

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * หน้าถ่ายภาพแบบนำทาง
 * - โหมดเดินวนรอบ: ใช้เซนเซอร์ไจโรหาทิศ/มุมก้มของกล้อง แล้วถ่ายอัตโนมัติทุก 15° ใน 3 ระดับ
 * - โหมดแท่นหมุน: ตั้งมือถือนิ่ง วัตถุหมุนบนแท่น แล้วถ่ายตามช่วงเวลา
 */
@OptIn(ExperimentalCamera2Interop::class)
class CaptureActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        const val EXTRA_SESSION = "session"
    }

    private lateinit var previewView: PreviewView
    private lateinit var ringView: RingProgressView
    private lateinit var txtStatus: TextView
    private lateinit var txtCount: TextView
    private lateinit var btnStart: MaterialButton
    private lateinit var flash: View
    private lateinit var intervalRow: LinearLayout
    private lateinit var txtInterval: TextView

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null

    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private val rotMat = FloatArray(9)

    private lateinit var sessionDir: File
    private var captured = Array(ScanConfig.RINGS) { BooleanArray(ScanConfig.SEGMENTS) }
    private var shotCount = 0

    private var running = false
    private var busy = false
    private var lastShotAt = 0L
    private var turntable = false
    private var intervalMs = 2000L

    // สถานะเซนเซอร์
    private var azimuth = 0f
    private var elevation = 0f
    private var az0 = Float.NaN
    private var prevAz = Float.NaN
    private var prevEl = 0f
    private var prevTs = 0L
    private var speed = 0f

    private val handler = Handler(Looper.getMainLooper())
    private val turntableTick = object : Runnable {
        override fun run() {
            if (running && turntable) {
                if (!busy && speed < ScanConfig.MAX_SPEED_DEG_S) {
                    val ring = nearestRing(elevation)
                    val seg = captured[ring].indexOfFirst { !it }
                    if (seg >= 0) takePhoto(ring, seg)
                    else txtStatus.text = "ระดับ${ScanConfig.RING_NAMES[ring]}ครบแล้ว — ปรับความสูงกล้องไประดับถัดไป"
                }
                handler.postDelayed(this, intervalMs)
            }
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera() else {
                Toast.makeText(this, "ต้องอนุญาตกล้องก่อนใช้งาน", Toast.LENGTH_LONG).show(); finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_capture)

        previewView = findViewById(R.id.previewView)
        ringView = findViewById(R.id.ringView)
        txtStatus = findViewById(R.id.txtStatus)
        txtCount = findViewById(R.id.txtCount)
        btnStart = findViewById(R.id.btnStart)
        flash = findViewById(R.id.flash)
        intervalRow = findViewById(R.id.intervalRow)
        txtInterval = findViewById(R.id.txtInterval)

        // ชุดภาพใหม่ หรือสแกนต่อจากชุดเดิม
        val existing = intent.getStringExtra(EXTRA_SESSION)?.let { File(it) }
        if (existing != null && existing.isDirectory) {
            sessionDir = existing
            captured = ScanStore.restoreCaptured(existing)
            shotCount = ScanStore.photos(existing).size
        } else {
            sessionDir = ScanStore.newSession(this)
        }
        ringView.captured = captured
        updateCount()

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        // GAME_ROTATION_VECTOR ไม่ใช้เข็มทิศ จึงไม่โดนรบกวนจากโต๊ะเหล็ก/ลำโพง
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        btnStart.setOnClickListener { if (running) pause() else start() }
        findViewById<MaterialButton>(R.id.btnShutter).setOnClickListener { manualShot() }
        findViewById<MaterialButton>(R.id.btnDone).setOnClickListener { finishScan() }

        findViewById<MaterialButtonToggleGroup>(R.id.modeGroup)
            .addOnButtonCheckedListener { _, id, checked ->
                if (!checked) return@addOnButtonCheckedListener
                pause()
                turntable = id == R.id.btnModeTurntable
                intervalRow.visibility = if (turntable) View.VISIBLE else View.GONE
                txtStatus.text = if (turntable)
                    "ตั้งมือถือบนขาตั้ง เล็งวัตถุบนแท่นหมุน แล้วกด เริ่ม"
                else "เล็งวัตถุไว้กลางจอ แล้วกด เริ่ม"
            }
        findViewById<Slider>(R.id.sliderInterval).addOnChangeListener { _, v, _ ->
            intervalMs = (v * 1000).toLong()
            txtInterval.text = String.format(Locale.US, "ทุก %.1f วิ", v)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            ?: run { txtStatus.text = "เครื่องนี้ไม่มีเซนเซอร์หมุน ใช้ปุ่ม ถ่ายเอง แทน" }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        pause()
    }

    // ---------------- กล้อง ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

            val previewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = Preview.Builder().setResolutionSelector(previewSelector).build()
            preview.setSurfaceProvider(previewView.surfaceProvider)

            // ความละเอียดสูงสุดที่ CameraX ให้ได้ อัตราส่วน 4:3 (S25 Ultra ได้ราว 12 MP แบบ binning)
            val captureSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()
            val ic = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(captureSelector)
                .setJpegQuality(95)
                .build()
            imageCapture = ic

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, ic)
            } catch (e: Exception) {
                Toast.makeText(this, "เปิดกล้องไม่ได้: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** ล็อกค่าแสงและสมดุลแสงขาว ให้ทุกภาพสีเท่ากัน (สำคัญมากกับการสร้างพื้นผิว) */
    private fun lockExposure(lock: Boolean) {
        val cam = camera ?: return
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        if (lock) {
            val point = previewView.meteringPointFactory
                .createPoint(previewView.width / 2f, previewView.height / 2f)
            val action = FocusMeteringAction.Builder(
                point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).setAutoCancelDuration(2, java.util.concurrent.TimeUnit.SECONDS).build()
            cam.cameraControl.startFocusAndMetering(action).addListener({
                c2.setCaptureRequestOptions(
                    CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
                        .build()
                )
            }, ContextCompat.getMainExecutor(this))
        } else {
            c2.clearCaptureRequestOptions()
        }
    }

    private fun takePhoto(ring: Int, seg: Int) {
        val ic = imageCapture ?: return
        busy = true
        lastShotAt = SystemClock.elapsedRealtime()
        val name = if (ring >= 0)
            String.format(Locale.US, "r%d_s%02d_%03d.jpg", ring, seg, shotCount)
        else String.format(Locale.US, "m_%03d.jpg", shotCount)
        val file = File(sessionDir, name)

        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    busy = false
                    shotCount++
                    if (ring >= 0) captured[ring][seg] = true
                    ringView.invalidate()
                    updateCount()
                    flashEffect()
                    checkComplete()
                }

                override fun onError(e: ImageCaptureException) {
                    busy = false
                    txtStatus.text = "ถ่ายไม่สำเร็จ: ${e.message}"
                }
            })
    }

    // ---------------- เซนเซอร์ + ตรรกะถ่ายอัตโนมัติ ----------------

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotMat, event.values)
        // กล้องหลังชี้ไปทางแกน -Z ของเครื่อง → แปลงเป็นทิศในโลก (X=ตะวันออก, Y=เหนือ, Z=ขึ้น)
        val wx = -rotMat[2]
        val wy = -rotMat[5]
        val wz = -rotMat[8]
        azimuth = Math.toDegrees(atan2(wx, wy).toDouble()).toFloat()
        elevation = Math.toDegrees(asin(wz.coerceIn(-1f, 1f)).toDouble()).toFloat()

        // ความเร็วเชิงมุม (กรองแบบ exponential)
        val ts = event.timestamp
        if (!prevAz.isNaN() && prevTs != 0L) {
            val dt = (ts - prevTs) / 1e9f
            if (dt > 0f) {
                val dAz = wrap180(azimuth - prevAz)
                val dEl = elevation - prevEl
                val inst = sqrt(dAz * dAz + dEl * dEl) / dt
                speed = speed * 0.8f + inst * 0.2f
            }
        }
        prevAz = azimuth; prevEl = elevation; prevTs = ts

        if (!running) {
            ringView.setPosition(-1, -1)
            return
        }
        if (turntable) {
            val r = nearestRing(elevation)
            ringView.setPosition(r, captured[r].indexOfFirst { !it })
            if (speed > ScanConfig.MAX_SPEED_DEG_S) txtStatus.text = "มือถือต้องอยู่นิ่ง (ใช้ขาตั้ง)"
            return
        }
        walkAroundLogic()
    }

    private fun walkAroundLogic() {
        if (az0.isNaN()) az0 = azimuth
        val rel = ((azimuth - az0) % 360f + 360f) % 360f
        val seg = (rel / (360f / ScanConfig.SEGMENTS)).toInt().coerceIn(0, ScanConfig.SEGMENTS - 1)
        val ring = ringFor(elevation)

        if (ring < 0) {
            ringView.setPosition(-1, -1)
            val target = nextIncompleteRing()
            if (target >= 0) {
                val want = ScanConfig.RING_ELEVATION[target]
                txtStatus.text = if (elevation > want) "▼ ก้มกล้องลงอีก (ระดับ${ScanConfig.RING_NAMES[target]})"
                else "▲ ยกกล้องขึ้น/ก้มน้อยลง (ระดับ${ScanConfig.RING_NAMES[target]})"
            }
            return
        }
        ringView.setPosition(ring, seg)

        when {
            captured[ring][seg] -> txtStatus.text =
                if (captured[ring].all { it }) "ระดับ${ScanConfig.RING_NAMES[ring]}ครบแล้ว เปลี่ยนมุมก้ม"
                else "เดินวนต่อไปยังช่องสีเทา →"
            speed > ScanConfig.MAX_SPEED_DEG_S -> txtStatus.text = "ช้าลงอีกนิด…"
            !busy && SystemClock.elapsedRealtime() - lastShotAt > ScanConfig.MIN_INTERVAL_MS -> {
                txtStatus.text = "📸 ถ่าย"
                takePhoto(ring, seg)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun ringFor(el: Float): Int {
        var best = -1
        var bestDiff = Float.MAX_VALUE
        ScanConfig.RING_ELEVATION.forEachIndexed { i, target ->
            val d = abs(el - target)
            if (d <= ScanConfig.ELEVATION_TOL && d < bestDiff) { best = i; bestDiff = d }
        }
        return best
    }

    private fun nearestRing(el: Float): Int =
        ScanConfig.RING_ELEVATION.indices.minBy { abs(el - ScanConfig.RING_ELEVATION[it]) }

    private fun nextIncompleteRing(): Int = captured.indexOfFirst { row -> !row.all { it } }

    private fun wrap180(a: Float): Float {
        var x = a
        while (x > 180f) x -= 360f
        while (x < -180f) x += 360f
        return x
    }

    // ---------------- ควบคุม ----------------

    private fun start() {
        running = true
        az0 = Float.NaN   // ทิศตอนกดเริ่ม = ช่องแรก
        lockExposure(true)
        btnStart.text = "หยุดพัก"
        txtStatus.text = if (turntable) "กำลังถ่ายตามเวลา…" else "เดินวนรอบวัตถุช้า ๆ ระยะห่างคงที่"
        if (turntable) handler.postDelayed(turntableTick, 1500)
    }

    private fun pause() {
        if (!running) return
        running = false
        handler.removeCallbacks(turntableTick)
        lockExposure(false)
        btnStart.text = "เริ่มต่อ"
        txtStatus.text = "หยุดพัก — กด เริ่มต่อ (ทิศเริ่มต้นจะถูกตั้งใหม่)"
    }

    private fun manualShot() {
        if (busy) return
        val ring = ringFor(elevation)
        if (running && !turntable && ring >= 0 && !az0.isNaN()) {
            val rel = ((azimuth - az0) % 360f + 360f) % 360f
            val seg = (rel / (360f / ScanConfig.SEGMENTS)).toInt().coerceIn(0, ScanConfig.SEGMENTS - 1)
            takePhoto(ring, seg)
        } else takePhoto(-1, -1)
    }

    private fun checkComplete() {
        if (captured.all { row -> row.all { it } }) {
            pause()
            txtStatus.text = "✅ ครบทุกมุมแล้ว! กด เสร็จ"
        }
    }

    private fun finishScan() {
        pause()
        val n = ScanStore.photos(sessionDir).size
        if (n == 0) { sessionDir.deleteRecursively(); finish(); return }
        val msg = if (n < 30) "ได้ $n ภาพ — น้อยกว่า 30 ภาพอาจสร้างโมเดลไม่สำเร็จ" else "ได้ $n ภาพ พร้อมส่งออกไปประมวลผลบน PC"
        AlertDialog.Builder(this)
            .setTitle("บันทึกชุดภาพ")
            .setMessage("$msg\n\nส่งออกได้ที่หน้าแรก (แตะชื่อชุดภาพ)")
            .setPositiveButton("ตกลง") { _, _ -> finish() }
            .setNegativeButton("ถ่ายต่อ", null)
            .show()
    }

    private fun updateCount() {
        val done = captured.sumOf { row -> row.count { it } }
        val total = ScanConfig.RINGS * ScanConfig.SEGMENTS
        val perRing = captured.mapIndexed { i, row -> "${ScanConfig.RING_NAMES[i]} ${row.count { it }}" }
            .joinToString(" • ")
        txtCount.text = "$shotCount ภาพ  ($done/$total ช่อง)   $perRing"
    }

    private fun flashEffect() {
        flash.alpha = 0.6f
        flash.animate().alpha(0f).setDuration(150).start()
        val fb = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
        else HapticFeedbackConstants.KEYBOARD_TAP
        previewView.performHapticFeedback(fb)
    }
}
