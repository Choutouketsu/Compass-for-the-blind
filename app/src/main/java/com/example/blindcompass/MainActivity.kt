package com.example.blindcompass

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class ObstacleEstimate(
    val hasObstacle: Boolean,
    val zoneLabel: String,      // 如 "正前方"、"左前方"、"右前方"
    val distanceBucket: String  // 如 "约1米内"、"约1到2米"、"约2到3米"
)

class MainActivity : AppCompatActivity(), SensorEventListener, TextToSpeech.OnInitListener {

    private lateinit var sensorManager: SensorManager
    private var rotationVectorSensor: Sensor? = null
    private var magneticSensor: Sensor? = null
    private var gravitySensor: Sensor? = null
    private var accelSensor: Sensor? = null

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var pendingSpeech: String? = null

    private lateinit var cameraPreview: PreviewView
    private lateinit var tvModeBadge: TextView
    private lateinit var tvDirection: TextView
    private lateinit var tvDegree: TextView
    private lateinit var tvObstacle: TextView
    private lateinit var tvStatus: TextView

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // 八方位顺序：0° 为北，顺时针每 45° 一档
    private val directions8 = listOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")

    private var currentAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var isCalibrating = false
    private var calibrationStartTime = 0L
    private var calibrationCompletedAnnounced = false

    private var lastHeading: Float? = null
    private var lastSampleTime = 0L
    private var lastSpokenDirection: String? = null
    private var lastDirectionSpeakTime = 0L
    private var lastMagneticAlertTime = 0L

    // 姿态与相机状态
    private val gravityValues = FloatArray(3)
    private var isUprightMode = false
    private var pendingUprightTarget: Boolean? = null
    private var postureCandidateSince = 0L

    // 障碍物播报防抖与防循环状态
    private var lastObstacleSpeakTime = 0L
    private var lastObstacleSummary: String? = null
    private var latestObstacleText = "前方暂无明显障碍"
    private var isSpeakingObstacle = false
    private var candidateObstacleSummary: String? = null
    private var candidateObstacleSince = 0L

    private val requestCameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (isUprightMode) {
                    startCameraObstacleDetection()
                }
            } else {
                tvObstacle.text = "未授予相机权限，无法探测前方障碍"
                speak("未授予相机权限，无法进行前方障碍提示")
            }
        }

    private val handler = Handler(Looper.getMainLooper())
    private val calibrationCheckRunnable = object : Runnable {
        override fun run() {
            if (!isCalibrating) return
            val elapsed = System.currentTimeMillis() - calibrationStartTime
            if (!calibrationCompletedAnnounced &&
                currentAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_HIGH &&
                elapsed >= 6000L
            ) {
                calibrationCompletedAnnounced = true
                isCalibrating = false
                tvStatus.text = "校准完成，精度高"
                vibratePattern(longArrayOf(0, 140, 100, 140))
                speak("校准完成")
                lastSpokenDirection = null
            } else {
                handler.postDelayed(this, 300)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraPreview = findViewById(R.id.cameraPreview)
        tvModeBadge = findViewById(R.id.tvModeBadge)
        tvDirection = findViewById(R.id.tvDirection)
        tvDegree = findViewById(R.id.tvDegree)
        tvObstacle = findViewById(R.id.tvObstacle)
        tvStatus = findViewById(R.id.tvStatus)

        findViewById<Button>(R.id.btnSpeakNow).setOnClickListener {
            val deg = tvDegree.text.toString().removeSuffix("°").toIntOrNull() ?: 0
            val dir = getDirection8(deg.toFloat())
            val prefix = getLowAccuracyWeakPrefix()
            val extra = if (isUprightMode) "，${latestObstacleText}" else ""
            speak("$prefix$dir$extra")
        }

        findViewById<Button>(R.id.btnRecalibrate).setOnClickListener {
            startCalibration(isOpeningApp = false)
        }

        tts = TextToSpeech(this, this)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotationVectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        magneticSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (rotationVectorSensor == null && magneticSensor == null) {
            tvStatus.text = "此设备无指南针传感器"
            speak("此设备没有磁力传感器，无法使用指南针")
            return
        }

        startCalibration(isOpeningApp = true)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val langResult = tts?.setLanguage(Locale.CHINESE)
            isTtsReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
                langResult != TextToSpeech.LANG_NOT_SUPPORTED
            if (isTtsReady) {
                setupTtsListener()
                if (pendingSpeech != null) {
                    val msg = pendingSpeech!!
                    pendingSpeech = null
                    speak(msg)
                }
            }
        }
    }

    private fun setupTtsListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId?.startsWith("obs_") == true) {
                    runOnUiThread { isSpeakingObstacle = true }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId?.startsWith("obs_") == true) {
                    runOnUiThread { isSpeakingObstacle = false }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId?.startsWith("obs_") == true) {
                    runOnUiThread { isSpeakingObstacle = false }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        rotationVectorSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        magneticSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        gravitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        } ?: accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(calibrationCheckRunnable)
        sensorManager.unregisterListener(this)
        isSpeakingObstacle = false
        candidateObstacleSummary = null
        stopCameraObstacleDetection(updateUi = false)
    }

    override fun onDestroy() {
        handler.removeCallbacks(calibrationCheckRunnable)
        stopCameraObstacleDetection(updateUi = false)
        cameraExecutor.shutdown()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun startCalibration(isOpeningApp: Boolean) {
        isCalibrating = true
        calibrationCompletedAnnounced = false
        calibrationStartTime = System.currentTimeMillis()
        lastSpokenDirection = null

        tvStatus.text = "正在校准：请手持手机在空中画八字"
        vibrateOneShot(200)

        val prompt = if (isOpeningApp) {
            "指南针已打开，请手持手机画八字校准"
        } else {
            "开始校准，请手持手机画八字"
        }
        speak(prompt)

        handler.removeCallbacks(calibrationCheckRunnable)
        handler.postDelayed(calibrationCheckRunnable, 300)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        val now = System.currentTimeMillis()

        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                System.arraycopy(event.values, 0, gravityValues, 0, 3)
                evaluatePhonePosture(now)
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (gravitySensor == null) {
                    // 简单低通滤波提取重力分量
                    val alpha = 0.8f
                    gravityValues[0] = alpha * gravityValues[0] + (1 - alpha) * event.values[0]
                    gravityValues[1] = alpha * gravityValues[1] + (1 - alpha) * event.values[1]
                    gravityValues[2] = alpha * gravityValues[2] + (1 - alpha) * event.values[2]
                    evaluatePhonePosture(now)
                }
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                updateAccuracyStatus(event.accuracy, now)
            }

            Sensor.TYPE_ROTATION_VECTOR -> {
                if (magneticSensor == null) {
                    updateAccuracyStatus(event.accuracy, now)
                }

                val rawMatrix = FloatArray(9)
                val remappedMatrix = FloatArray(9)
                val orientationAngles = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rawMatrix, event.values)

                // 手机竖起查看前方时，重映射坐标轴使方位角更贴合竖持视角
                if (isUprightMode) {
                    SensorManager.remapCoordinateSystem(
                        rawMatrix,
                        SensorManager.AXIS_X,
                        SensorManager.AXIS_Z,
                        remappedMatrix
                    )
                    SensorManager.getOrientation(remappedMatrix, orientationAngles)
                } else {
                    SensorManager.getOrientation(rawMatrix, orientationAngles)
                }

                val azimuthDeg = normalizeAngle(Math.toDegrees(orientationAngles[0].toDouble()).toFloat())
                detectMagneticDisturbance(azimuthDeg, now)
                lastHeading = azimuthDeg
                lastSampleTime = now

                val roundedDeg = azimuthDeg.roundToInt() % 360
                val dirName = getDirection8(azimuthDeg)

                tvDegree.text = "${roundedDeg}°"
                tvDirection.text = dirName

                // 即使在竖起调摄像头模式下，转动时也持续提示对应正确的方向
                if (!isCalibrating) {
                    announceDirection(azimuthDeg, force = false)
                }
            }
        }
    }

    /**
     * 判断手机是否竖起（接近垂直立起）或放平/收起：
     * 竖屏立起时，重力主要沿 Y 轴方向（|gy| 较大，|gz| 较小）。
     */
    private fun evaluatePhonePosture(now: Long) {
        val gx = gravityValues[0]
        val gy = gravityValues[1]
        val gz = gravityValues[2]
        val norm = sqrt((gx * gx + gy * gy + gz * gz).toDouble())
        if (norm < 1.0) return

        // 竖起角：0° 表示手机平放屏幕朝上/朝下，90° 表示手机完全竖直立起
        val tiltFromHorizontalDeg = Math.toDegrees(atan2(abs(gy).toDouble(), abs(gz).toDouble()))
        val wantsUpright = tiltFromHorizontalDeg >= 62.0
        val wantsFlat = tiltFromHorizontalDeg <= 45.0

        val targetState: Boolean? = when {
            !isUprightMode && wantsUpright -> true
            isUprightMode && wantsFlat -> false
            else -> null
        }

        if (targetState == null) {
            pendingUprightTarget = null
            return
        }

        if (pendingUprightTarget != targetState) {
            pendingUprightTarget = targetState
            postureCandidateSince = now
            return
        }

        // 持续保持目标姿态 600ms 后才切换，防止走路摆臂误触发
        if (now - postureCandidateSince >= 600L) {
            pendingUprightTarget = null
            if (targetState && !isUprightMode) {
                enterUprightObstacleMode()
            } else if (!targetState && isUprightMode) {
                exitUprightObstacleMode()
            }
        }
    }

    private fun enterUprightObstacleMode() {
        isUprightMode = true
        lastObstacleSummary = null
        candidateObstacleSummary = null
        tvModeBadge.text = "竖起避障模式（转动仍报方向）"
        tvObstacle.text = "正在启动摄像头探测前方..."
        vibrateOneShot(120)
        speak("已竖起手机，开始查看前方障碍")

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCameraObstacleDetection()
        } else {
            speak("请授予相机权限以查看前方障碍")
            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun exitUprightObstacleMode() {
        isUprightMode = false
        isSpeakingObstacle = false
        candidateObstacleSummary = null
        stopCameraObstacleDetection(updateUi = true)
        vibrateOneShot(100)
        speak("已放平，关闭摄像头，恢复指南针模式")
        lastSpokenDirection = null
    }

    private fun startCameraObstacleDetection() {
        cameraPreview.visibility = android.view.View.VISIBLE
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(cameraPreview.surfaceProvider)
                }

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { analyzer ->
                        analyzer.setAnalyzer(cameraExecutor) { imageProxy ->
                            processFrameForObstacle(imageProxy)
                        }
                    }
                imageAnalysis = analysis

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            } catch (_: Exception) {
                tvObstacle.text = "摄像头启动失败"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraObstacleDetection(updateUi: Boolean) {
        try {
            imageAnalysis?.clearAnalyzer()
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        imageAnalysis = null
        cameraProvider = null
        latestObstacleText = "前方暂无明显障碍"

        if (updateUi) {
            cameraPreview.visibility = android.view.View.GONE
            tvModeBadge.text = "普通指南针模式"
            tvObstacle.text = "放平状态：相机已关闭"
        }
    }

    /**
     * 轻量单目粗略障碍与距离估算示例：
     * 分析画面下半部（近处地面/前方障碍带）与中下部区域的对比与纹理/亮度变化，
     * 给出“约1米内 / 约1到2米 / 约2到3米”的分段提示。
     * 注意：单目视觉估算存在误差，仅作粗略辅助，不可替代盲杖或导盲犬。
     */
    private fun processFrameForObstacle(imageProxy: ImageProxy) {
        try {
            if (!isUprightMode) return
            val yPlane = imageProxy.planes[0].buffer
            val width = imageProxy.width
            val height = imageProxy.height
            val rowStride = imageProxy.planes[0].rowStride

            // 采样中下区域（y: 45% ~ 92%）与底部近处区域（y: 72% ~ 92%）
            var nearSum = 0.0
            var nearCount = 0
            var leftSum = 0.0
            var midSum = 0.0
            var rightSum = 0.0
            var leftN = 0
            var midN = 0
            var rightN = 0

            val startY = (height * 0.45f).toInt()
            val endY = (height * 0.92f).toInt()
            val nearStartY = (height * 0.72f).toInt()

            var y = startY
            while (y < endY) {
                val rowOffset = y * rowStride
                var x = (width * 0.1f).toInt()
                val endX = (width * 0.9f).toInt()
                while (x < endX) {
                    val idx = rowOffset + x
                    if (idx >= 0 && idx < yPlane.limit()) {
                        val lum = (yPlane.get(idx).toInt() and 0xFF).toDouble()
                        if (y >= nearStartY) {
                            nearSum += lum
                            nearCount++
                        }
                        when {
                            x < width * 0.36f -> {
                                leftSum += lum
                                leftN++
                            }
                            x < width * 0.64f -> {
                                midSum += lum
                                midN++
                            }
                            else -> {
                                rightSum += lum
                                rightN++
                            }
                        }
                    }
                    x += 8
                }
                y += 8
            }

            if (nearCount == 0) return
            val avgNear = nearSum / nearCount
            val avgLeft = if (leftN > 0) leftSum / leftN else avgNear
            val avgMid = if (midN > 0) midSum / midN else avgNear
            val avgRight = if (rightN > 0) rightSum / rightN else avgNear

            // 画面下半部亮度偏暗或区域差异明显时，提示可能存在障碍物
            val minRegion = minOf(avgLeft, avgMid, avgRight)
            val hasSuspectedObstacle = avgNear < 75.0 || abs(avgMid - ((avgLeft + avgRight) / 2.0)) > 28.0

            val zoneLabel = when {
                minRegion == avgMid -> "正前方"
                minRegion == avgLeft -> "左前方"
                else -> "右前方"
            }

            val distanceBucket = when {
                avgNear < 48.0 -> "约1米内"
                avgNear < 65.0 -> "约1到2米"
                else -> "约2到3米"
            }

            val estimate = ObstacleEstimate(
                hasObstacle = hasSuspectedObstacle,
                zoneLabel = zoneLabel,
                distanceBucket = distanceBucket
            )

            runOnUiThread {
                if (!isUprightMode) return@runOnUiThread
                if (estimate.hasObstacle) {
                    latestObstacleText = "${estimate.zoneLabel}大致${estimate.distanceBucket}疑似障碍"
                    tvObstacle.text = "$latestObstacleText（仅供参考）"
                    maybeAnnounceObstacle(estimate)
                } else {
                    candidateObstacleSummary = null
                    latestObstacleText = "前方暂无明显障碍"
                    tvObstacle.text = "前方暂无明显障碍（仅供参考）"
                }
            }
        } finally {
            imageProxy.close()
        }
    }

    private fun maybeAnnounceObstacle(estimate: ObstacleEstimate) {
        if (isCalibrating || !isUprightMode) return
        val now = System.currentTimeMillis()
        val summary = "${estimate.zoneLabel}${estimate.distanceBucket}"

        // 连续稳定 500ms 才确认同一障碍状态，避免边缘阈值抖动
        if (summary != candidateObstacleSummary) {
            candidateObstacleSummary = summary
            candidateObstacleSince = now
            return
        }
        if (now - candidateObstacleSince < 500L) return

        // 障碍物语音正在朗读时，不重复排队或打断
        if (isSpeakingObstacle) return

        // 同一障碍至少间隔 5 秒，不同障碍至少间隔 3 秒
        val minInterval = if (summary == lastObstacleSummary) 5000L else 3000L
        if (now - lastObstacleSpeakTime < minInterval) return

        lastObstacleSummary = summary
        lastObstacleSpeakTime = now
        vibrateOneShot(90)
        speak(
            text = "${estimate.zoneLabel}，大致${estimate.distanceBucket}有疑似障碍，请注意",
            flushQueue = false,
            isObstacleAnnouncement = true
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        sensor ?: return
        if (sensor.type == Sensor.TYPE_MAGNETIC_FIELD || sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            updateAccuracyStatus(accuracy, System.currentTimeMillis())
        }
    }

    private fun updateAccuracyStatus(accuracy: Int, now: Long) {
        currentAccuracy = accuracy
        tvStatus.text = when (accuracy) {
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "传感器精度：高"
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "传感器精度：中等"
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "传感器精度：低（结果仅供参考）"
            else -> "传感器精度：不可靠，可能存在磁场干扰"
        }

        if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE && now - lastMagneticAlertTime > 8000L) {
            lastMagneticAlertTime = now
            vibratePattern(longArrayOf(0, 250, 120, 250))
            speak("警告，当前环境可能存在磁场干扰，请远离金属或电子设备")
        }
    }

    private fun detectMagneticDisturbance(newHeading: Float, now: Long) {
        val prev = lastHeading ?: return
        val dt = now - lastSampleTime
        if (dt in 1..250) {
            val diff = abs(angleDelta(prev, newHeading))
            if (diff > 55f && now - lastMagneticAlertTime > 8000L) {
                lastMagneticAlertTime = now
                vibratePattern(longArrayOf(0, 220, 100, 220))
                speak("检测到方位异常跳变，附近可能有磁场干扰")
            }
        }
    }

    private fun announceDirection(heading: Float, force: Boolean) {
        val dirName = getDirection8(heading)
        val now = System.currentTimeMillis()

        if (!force) {
            if (isSpeakingObstacle) return
            if (dirName == lastSpokenDirection) return
            if (now - lastDirectionSpeakTime < 1500L) return
        }

        lastSpokenDirection = dirName
        lastDirectionSpeakTime = now

        val prefix = getLowAccuracyWeakPrefix()
        speak("$prefix$dirName", flushQueue = force, isObstacleAnnouncement = false)
    }

    private fun getLowAccuracyWeakPrefix(): String {
        return when (currentAccuracy) {
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "精度较低，"
            SensorManager.SENSOR_STATUS_UNRELIABLE -> "精度不可靠，"
            else -> ""
        }
    }

    private fun getDirection8(deg: Float): String {
        val normalized = normalizeAngle(deg)
        val index = ((normalized + 22.5f) / 45f).toInt() % 8
        return directions8[index]
    }

    private fun normalizeAngle(deg: Float): Float {
        return ((deg % 360f) + 360f) % 360f
    }

    private fun angleDelta(from: Float, to: Float): Float {
        return ((to - from + 540f) % 360f) - 180f
    }

    private fun speak(
        text: String,
        flushQueue: Boolean = true,
        isObstacleAnnouncement: Boolean = false
    ) {
        if (!isTtsReady) {
            pendingSpeech = text
            return
        }
        val prefixId = if (isObstacleAnnouncement) "obs_" else "dir_"
        val mode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        if (isObstacleAnnouncement) {
            isSpeakingObstacle = true
        }
        tts?.speak(text, mode, null, "$prefixId${System.nanoTime()}")
    }

    private fun vibrateOneShot(millis: Long) {
        val vibrator = getVibrator() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(millis)
        }
    }

    private fun vibratePattern(pattern: LongArray) {
        val vibrator = getVibrator() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }
}
