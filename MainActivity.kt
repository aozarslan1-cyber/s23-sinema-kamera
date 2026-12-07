package com.s23.sinemakamera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

class MainActivity : Activity() {

    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var btnRec: Button
    private lateinit var btnBitDepth: Button
    private lateinit var btnPureSensor: Button
    private lateinit var btnFps: Button
    private lateinit var btnBitrate: Button
    private lateinit var btnAeLock: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val cameraExecutor = Executor { cmd -> cameraHandler?.post(cmd) }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    private var mediaRecorder: MediaRecorder? = null
    private var recordingPfd: ParcelFileDescriptor? = null
    private var currentVideoUri: Uri? = null

    private var isSurfaceReady = false
    private var isRecording = false
    private var supports10BitHlg = false
    private var use10BitHlg = true
    private var pureSensorMode = true
    private var isAeLocked = false
    private var targetFps = 24
    private var bitrateMbps = 150
    private var recordStartMs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsed = (System.currentTimeMillis() - recordStartMs) / 1000
            timerText.text = String.format(Locale.US, "● %02d:%02d", elapsed / 60, elapsed % 60)
            mainHandler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setupUi()
        hideSystemBars()
        checkAndRequestPermissions()
    }

    private fun setupUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val metrics = resources.displayMetrics
        val screenW = maxOf(metrics.widthPixels, metrics.heightPixels)
        val screenH = minOf(metrics.widthPixels, metrics.heightPixels)
        var viewW = (screenH * 16) / 9
        var viewH = screenH
        if (viewW > screenW) {
            viewW = screenW
            viewH = (screenW * 9) / 16
        }

        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(1920, 1080)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                if (w == 1920 && h == 1080) {
                    isSurfaceReady = true
                    if (hasPermissions() && cameraDevice == null) openCamera()
                }
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                isSurfaceReady = false
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(viewW, viewH, Gravity.CENTER))

        // Ust Bilgi Cubugu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 16, 32, 16)
            setBackgroundColor(Color.parseColor("#88000000"))
        }

        statusText = TextView(this).apply {
            text = "S23 SİNEMA MOTORU BAŞLATILIYOR..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }

        timerText = TextView(this).apply {
            text = "HAZIR"
            setTextColor(Color.parseColor("#4CAF50"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(32, 0, 0, 0)
        }

        topBar.addView(statusText)
        topBar.addView(timerText)
        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 16 }
        )

        // Sol Kontrol Paneli (Goruntu Kalitesi Ayarlari)
        val leftPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(16, 16, 16, 16)
        }

        btnBitDepth = createCinemaButton("10-BIT HLG") {
            if (isRecording) return@createCinemaButton
            if (!supports10BitHlg) {
                toast("Bu lenste 10-bit HLG desteklenmiyor")
                return@createCinemaButton
            }
            use10BitHlg = !use10BitHlg
            updateButtons()
            startPreviewSession()
        }

        btnPureSensor = createCinemaButton("SAF SENSÖR: AÇIK") {
            pureSensorMode = !pureSensorMode
            updateButtons()
            applyActiveSettings()
        }

        btnFps = createCinemaButton("4K 24 FPS") {
            if (isRecording) return@createCinemaButton
            targetFps = if (targetFps == 24) 30 else 24
            updateButtons()
            applyActiveSettings()
        }

        btnBitrate = createCinemaButton("150 Mbps") {
            if (isRecording) return@createCinemaButton
            bitrateMbps = when (bitrateMbps) {
                100 -> 150
                150 -> 200
                else -> 100
            }
            updateButtons()
        }

        leftPanel.addView(btnBitDepth)
        leftPanel.addView(btnPureSensor)
        leftPanel.addView(btnFps)
        leftPanel.addView(btnBitrate)

        root.addView(
            leftPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
        )

        // Sag Kontrol Paneli (Pozlama Kilidi & Kayit)
        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(16, 16, 24, 16)
        }

        btnAeLock = createCinemaButton("POZ KİLİDİ: KAPALI") {
            isAeLocked = !isAeLocked
            updateButtons()
            applyActiveSettings()
        }

        btnRec = Button(this).apply {
            text = "● KAYIT"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = pillDrawable("#D32F2F", "#FF5252")
            setPadding(36, 36, 36, 36)
            setOnClickListener {
                if (isRecording) stopRecording() else startRecording()
            }
        }

        val recParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 28 }

        rightPanel.addView(btnAeLock)
        rightPanel.addView(btnRec, recParams)

        root.addView(
            rightPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )

        setContentView(root)
        updateButtons()
    }

    private fun createCinemaButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = pillDrawable("#AA1E1E1E", "#55FFFFFF")
            setPadding(24, 16, 24, 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
            setOnClickListener { onClick() }
        }
    }

    private fun pillDrawable(fillHex: String, strokeHex: String): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f
            setColor(Color.parseColor(fillHex))
            setStroke(2, Color.parseColor(strokeHex))
        }
    }

    private fun updateButtons() {
        val active10Bit = supports10BitHlg && use10BitHlg
        btnBitDepth.text = if (active10Bit) "RENK: 10-BIT HLG" else "RENK: 8-BIT SDR"
        btnPureSensor.text = if (pureSensorMode) "SAF SENSÖR: AÇIK" else "SAF SENSÖR: KAPALI"
        btnFps.text = "4K $targetFps FPS"
        btnBitrate.text = "VERİ: $bitrateMbps Mbps"
        btnAeLock.text = if (isAeLocked) "POZ KİLİDİ: AÇIK" else "POZ KİLİDİ: KAPALI"
        btnAeLock.background = if (isAeLocked) {
            pillDrawable("#AAFF8F00", "#FFD54F")
        } else {
            pillDrawable("#AA1E1E1E", "#55FFFFFF")
        }

        val depthLabel = if (active10Bit) "10-BIT HLG10" else "8-BIT HEVC"
        val nrLabel = if (pureSensorMode) "NR/KESKİNLİK: KAPALI" else "STANDART İŞLEME"
        statusText.text = "3840x2160 | ${targetFps}p | $depthLabel | ${bitrateMbps}M | $nrLabel"
    }

    private fun hideSystemBars() {
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun hasPermissions(): Boolean {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndRequestPermissions() {
        if (!hasPermissions()) {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                1001
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && hasPermissions() && isSurfaceReady) {
            openCamera()
        } else if (!hasPermissions()) {
            toast("Kamera ve mikrofon izni gerekli")
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        startBackgroundThread()
        if (isSurfaceReady && hasPermissions() && cameraDevice == null) {
            openCamera()
        }
    }

    override fun onPause() {
        if (isRecording) stopRecording()
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun startBackgroundThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("S23CinemaCameraThread").also {
                it.start()
                cameraHandler = Handler(it.looper)
            }
        }
    }

    private fun stopBackgroundThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join()
        } catch (_: InterruptedException) {}
        cameraThread = null
        cameraHandler = null
    }

    private fun openCamera() {
        if (!hasPermissions()) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return

            val chars = manager.getCameraCharacteristics(cameraId)
            activeCharacteristics = chars
            val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            supports10BitHlg = profiles?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
            mainHandler.post { updateButtons() }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreviewSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    mainHandler.post { toast("Kamera hatası: $error") }
                }
            }, cameraHandler)
        } catch (e: SecurityException) {
            mainHandler.post { toast("İzin hatası: ${e.message}") }
        } catch (e: Exception) {
            mainHandler.post { toast("Kamera açılamadı: ${e.message}") }
        }
    }

    private fun startPreviewSession() {
        val camera = cameraDevice ?: return
        if (!isSurfaceReady) return
        try {
            captureSession?.close()
            captureSession = null

            val previewSurface = surfaceView.holder.surface
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
            }
            activeCharacteristics?.let { applyCinemaSensorSettings(builder, it) }
            previewRequestBuilder = builder

            val previewConfig = OutputConfiguration(previewSurface)
            if (supports10BitHlg && use10BitHlg) {
                previewConfig.dynamicRangeProfile = DynamicRangeProfiles.HLG10
            }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(previewConfig),
                cameraExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        } catch (e: Exception) {
                            mainHandler.post { toast("Önizleme hatası: ${e.message}") }
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (use10BitHlg) {
                            use10BitHlg = false
                            mainHandler.post {
                                updateButtons()
                                toast("Önizleme 8-bit moduna alındı")
                            }
                            startPreviewSession()
                        }
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            mainHandler.post { toast("Oturum hatası: ${e.message}") }
        }
    }

    private fun applyActiveSettings() {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = activeCharacteristics ?: return
        cameraHandler?.post {
            try {
                applyCinemaSensorSettings(builder, chars)
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
            } catch (_: Exception) {}
        }
    }

    private fun applyCinemaSensorSettings(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics
    ) {
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        if (pureSensorMode && edgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        } else if (edgeModes?.contains(CaptureRequest.EDGE_MODE_FAST) == true) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }

        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        if (pureSensorMode) {
            when {
                nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true ->
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            }
        } else if (nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) == true) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }

        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }

        selectBestFpsRange(chars, targetFps)?.let {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }

        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, isAeLocked)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, isAeLocked)
    }

    private fun selectBestFpsRange(chars: CameraCharacteristics, fps: Int): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        ranges.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 } ?: ranges.lastOrNull()
    }

    private fun prepareRecorder(enable10Bit: Boolean): MediaRecorder? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tag = if (enable10Bit) "10BitHLG" else "8Bit"
        val fileName = "S23_${stamp}_${targetFps}p_${bitrateMbps}M_${tag}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/S23Sinema")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: run {
            contentResolver.delete(uri, null, null)
            return null
        }

        return try {
            MediaRecorder(this).apply {
                setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncodingBitRate(bitrateMbps * 1_000_000)
                setVideoFrameRate(targetFps)
                setVideoSize(3840, 2160)
                setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                if (enable10Bit) {
                    setVideoEncodingProfileLevel(
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                    )
                }
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(320_000)
                setAudioSamplingRate(48_000)
                setOrientationHint(0)
                prepare()
            }.also {
                currentVideoUri = uri
                recordingPfd = pfd
            }
        } catch (e: Exception) {
            try { pfd.close() } catch (_: Exception) {}
            contentResolver.delete(uri, null, null)
            null
        }
    }

    private fun startRecording() {
        val camera = cameraDevice ?: return
        if (!isSurfaceReady || isRecording) return

        val want10Bit = supports10BitHlg && use10BitHlg
        var active10Bit = want10Bit
        var recorder = prepareRecorder(active10Bit)
        if (recorder == null && active10Bit) {
            active10Bit = false
            use10BitHlg = false
            recorder = prepareRecorder(false)
            mainHandler.post { updateButtons() }
        }
        if (recorder == null) {
            toast("Kayıt başlatılamadı")
            return
        }
        mediaRecorder = recorder

        try {
            captureSession?.close()
            captureSession = null

            val previewSurface = surfaceView.holder.surface
            val recorderSurface = recorder.surface

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recorderSurface)
            }
            activeCharacteristics?.let { applyCinemaSensorSettings(builder, it) }
            previewRequestBuilder = builder

            val previewConfig = OutputConfiguration(previewSurface)
            val recorderConfig = OutputConfiguration(recorderSurface)
            if (active10Bit) {
                previewConfig.dynamicRangeProfile = DynamicRangeProfiles.HLG10
                recorderConfig.dynamicRangeProfile = DynamicRangeProfiles.HLG10
            }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(previewConfig, recorderConfig),
                cameraExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                            recorder.start()
                            isRecording = true
                            recordStartMs = System.currentTimeMillis()
                            mainHandler.post {
                                btnRec.text = "■ DURDUR"
                                btnRec.background = pillDrawable("#B71C1C", "#FFFFFF")
                                timerText.setTextColor(Color.parseColor("#FF5252"))
                                mainHandler.post(timerRunnable)
                            }
                        } catch (e: Exception) {
                            cleanupFailedRecording()
                            mainHandler.post { toast("Kayıt hatası: ${e.message}") }
                            startPreviewSession()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        cleanupFailedRecording()
                        if (use10BitHlg) {
                            use10BitHlg = false
                            mainHandler.post {
                                updateButtons()
                                toast("10-bit oturum reddedildi, 8-bit ile tekrar deneyin")
                            }
                        } else {
                            mainHandler.post { toast("Kayıt oturumu kurulamadı") }
                        }
                        startPreviewSession()
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            cleanupFailedRecording()
            toast("Hata: ${e.message}")
            startPreviewSession()
        }
    }

    private fun cleanupFailedRecording() {
        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        try { recordingPfd?.close() } catch (_: Exception) {}
        recordingPfd = null
        currentVideoUri?.let { contentResolver.delete(it, null, null) }
        currentVideoUri = null
        isRecording = false
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timerRunnable)

        var savedOk = true
        try {
            mediaRecorder?.stop()
        } catch (_: RuntimeException) {
            savedOk = false
        }
        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        try { recordingPfd?.close() } catch (_: Exception) {}
        recordingPfd = null

        currentVideoUri?.let { uri ->
            if (savedOk) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, values, null, null)
                toast("Kaydedildi: Galeri - S23Sinema")
            } else {
                contentResolver.delete(uri, null, null)
                toast("Kayıt çok kısa olduğu için iptal edildi")
            }
        }
        currentVideoUri = null

        btnRec.text = "● KAYIT"
        btnRec.background = pillDrawable("#D32F2F", "#FF5252")
        timerText.text = "HAZIR"
        timerText.setTextColor(Color.parseColor("#4CAF50"))

        startPreviewSession()
    }

    private fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
