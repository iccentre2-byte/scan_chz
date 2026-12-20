package com.tsd.czsetcollector

import android.app.Dialog
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Observer
import com.tsd.czsetcollector.databinding.ActivityCameraScanBinding
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val SHOTS_PER_SERIES = 5
private const val SHOT_INTERVAL_MS = 333L

@OptIn(markerClass = [TransformExperimental::class, ExperimentalZeroShutterLag::class])
internal class CameraScanDialog(
    private val activity: AppCompatActivity,
    private var session: CameraSession,
    savedState: Bundle?,
    private val reservedCodes: (String) -> Set<String>,
    private val onCheckFirstProfile: (List<String?>) -> Boolean,
    private val onOpened: () -> Unit,
    private val onPacksAccepted: (Int) -> Unit,
    private val onTestAssembled: () -> Unit,
    private val onSave: (CameraSession, List<String>, Map<String, String>) -> Result<CameraSession?>,
    private val onDismiss: () -> Unit,
    private val onIdentifyBoxes: ((List<String>) -> Unit)? = null,
    private val onProfileGtin: ((String) -> Unit)? = null,
    private val onCatalogCodes: ((List<String>) -> Unit)? = null,
    private val catalogKnownCodes: Set<String>? = null,
    private val onPairingQr: ((String) -> String?)? = null,
    private val onTestMode: () -> Unit = {},
    private val onWorkingDraft: (String?, List<String>) -> Unit = { _, _ -> },
) {
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
    val temporaryMode get() = onIdentifyBoxes != null || onProfileGtin != null || onCatalogCodes != null || onPairingQr != null
    private val qrFormats get() = onProfileGtin != null || onPairingQr != null
    private val catalogCodes = linkedSetOf<String>()
    private var rejectedPairing: Pair<String, String>? = null
    private val binding = ActivityCameraScanBinding.inflate(activity.layoutInflater)
    private val executor = Executors.newSingleThreadExecutor()
    private val stillExecutor = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(SHOTS_PER_SERIES))
    private val stillDecoder = object : ThreadLocal<Pair<CameraStillFrame, CameraFrameDecoder>>() {
        override fun initialValue() = CameraStillFrame() to CameraFrameDecoder(profileFormats = qrFormats)
    }
    private val mainExecutor = ContextCompat.getMainExecutor(activity)
    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = true
        isUsingRotationDegrees = true
    }
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var photoCapture: PhotoCapture? = null
    private var photoMode = savedState?.getBoolean("photoMode") ?: false
    private var photoProgress = 0
    private var photoTiming: String? = null
    private var useZeroShutterLag = true
    private val nextPhoto = Runnable { takePhoto() }
    private val streamObserver = Observer<PreviewView.StreamState> { schedulePhoto(220) }
    private val torchObserver = Observer<Int> { state ->
        binding.torch.text = if (state == TorchState.ON) "Фонарь вкл." else "Фонарь"
    }
    private val zoomObserver = Observer<ZoomState> { state ->
        binding.cameraZoom.text = String.format(Locale.ROOT, "%.1f×", state.zoomRatio)
        binding.cameraZoom.isEnabled = cameraError == null && state.maxZoomRatio > state.minZoomRatio
    }
    private var previousCodes = emptySet<String>()
    private var live = savedState?.getBoolean("live") ?: !temporaryMode
    private var collection = newCollection()
    private var cameraError: String? = null
    private var saveError: String? = null
    private var setSaved = false
    private var closed = false
    private var lastFrameTime = 0L
    private var previousTarget: CameraDetection? = null
    private var focusedTarget: CameraDetection? = null
    private var lastTargetTime = 0L
    private var lastFocusTime = 0L
    private var lastZoomTime = 0L
    private var manualFocusUntil = 0L
    private var manualZoom = false
    private var autoZoomed = false
    private var searchingSince = 0L
    private var triedCenter = false
    @Volatile private var scanGeneration = 0
    private class PhotoCapture(val useCase: ImageCapture) {
        var series: PhotoBurst? = null
        var inFlight = 0
        var failures = 0
        var initialFocusRequested = false
        var focusRequest = 0
        var waitForFocusUntil = 0L
    }

    private class PhotoBurst(val generation: Int, val startedAt: Long) {
        val frames = arrayOfNulls<List<CameraDetection>>(SHOTS_PER_SERIES)
        var requested = 0
        var processed = 0
        var captured = 0
        var nextShotAt = startedAt
        var lastCaptureAt = startedAt
    }
    private val autoSave = Runnable {
        autoSavePending = false
        if (live && dialog.isShowing && dialog.window?.decorView?.hasWindowFocus() == true) finishSet()
    }

    init {
        if (savedState != null && savedState.getString("session") == session.sessionId &&
            savedState.getString("current") == session.currentId) {
            previousCodes = savedState.getStringArrayList("previous").orEmpty().toSet()
            collection = newCollection()
            collection.restore(savedState.getStringArrayList("codes").orEmpty(), savedState.getBoolean("boxConflict"),
                savedState.getStringArrayList("fullCodes").orEmpty())
            setSaved = previousCodes.isNotEmpty()
        }
        binding.preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        binding.preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        binding.cameraBack.setOnClickListener { dismiss() }
        if (temporaryMode) {
            binding.cameraTitle.text = when {
                onPairingQr != null -> "QR подключения помощника"
                onCatalogCodes != null -> "Сканировать пачки"
                onProfileGtin != null -> "Считать GTIN"
                else -> "Удаление набора"
            }
            if (onIdentifyBoxes != null) binding.cameraPhotoMode.visibility = View.GONE
            binding.liveMode.visibility = View.GONE
            binding.cameraCount.visibility = View.GONE
            binding.cameraReset.visibility = View.GONE
        }
        binding.cameraPhotoMode.isChecked = photoMode
        binding.cameraPhotoMode.setOnCheckedChangeListener { _, enabled ->
            if (enabled == photoMode) return@setOnCheckedChangeListener
            photoMode = enabled
            scanGeneration++
            binding.codeOverlay.clear()
            provider?.let(::bindCamera)
        }
        binding.liveMode.isChecked = live
        binding.liveMode.setOnCheckedChangeListener { _, enabled ->
            live = enabled
            onWorkingDraft(null, emptyList())
            if (!enabled) onTestMode()
            scanGeneration++
            previousCodes = emptySet()
            collection = newCollection()
            setSaved = false
            saveError = null
            binding.codeOverlay.clear()
            binding.root.removeCallbacks(autoSave)
            schedulePhoto()
            render()
        }
        binding.cameraReset.setOnClickListener {
            scanGeneration++
            onWorkingDraft(null, emptyList())
            binding.root.removeCallbacks(autoSave)
            if (!live && setSaved) {
                previousCodes = emptySet()
                setSaved = false
                collection = newCollection()
            } else collection.reset()
            saveError = null
            binding.codeOverlay.clear()
            schedulePhoto()
            render()
        }
        binding.cameraSave.setOnClickListener {
            if (onCatalogCodes != null) {
                val matches = catalogCodes.toList()
                if (matches.isNotEmpty()) { dismiss(); onCatalogCodes.invoke(matches) }
            } else if (!live) finishSet()
        }
        dialog.setContentView(binding.root)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.setOnDismissListener { releaseCamera(); onDismiss() }
        render()
    }

    fun show() {
        dialog.show()
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        binding.preview.doOnLayout { startCamera() }
    }

    fun dismiss() {
        releaseCamera()
        dialog.dismiss()
    }

    fun saveState() = Bundle().apply {
        putString("session", session.sessionId)
        putString("current", session.currentId)
        putBoolean("live", live)
        putBoolean("photoMode", photoMode)
        putStringArrayList("previous", ArrayList(previousCodes))
        putStringArrayList("codes", ArrayList(collection.pendingCodes()))
        if (live) putStringArrayList("fullCodes", ArrayList(collection.fullCodes.values))
        putBoolean("boxConflict", collection.boxConflict)
    }

    private fun newCollection() = CameraCollection(session.template, session.box.takeIf { live },
        if (live) session.packs else emptyList(), previousCodes + (if (live) reservedCodes(session.environment) else emptySet()))

    fun replaceFirstProfile(next: CameraSession) {
        session = next
        scanGeneration++
        previousCodes = emptySet()
        collection = newCollection()
        setSaved = false
        binding.codeOverlay.clear()
        binding.root.removeCallbacks(autoSave)
        schedulePhoto()
        render()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (closed || activity.isDestroyed || !dialog.isShowing) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                binding.preview.previewStreamState.observe(activity, streamObserver)
                bindCamera(cameraProvider)
            } catch (_: Exception) {
                cameraFailed("Камера недоступна. Закройте другое приложение с камерой и попробуйте снова.")
            }
        }, mainExecutor)
    }

    private fun bindCamera(cameraProvider: ProcessCameraProvider) {
        detachCamera()
        val decoder = try {
            CameraFrameDecoder(profileFormats = qrFormats)
        } catch (_: LinkageError) {
            cameraFailed("На этом устройстве не удалось запустить распознавание Data Matrix.")
            return
        }
        val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else CameraSelector.DEFAULT_FRONT_CAMERA
        val cameraPreview = Preview.Builder().build()
        val group = UseCaseGroup.Builder().addUseCase(cameraPreview)
        binding.preview.viewPort?.let(group::setViewPort)
        val analyzer = if (photoMode) null else ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(resolution(2560, 1920)).build().also(group::addUseCase)
        val still = if (!photoMode) null else ImageCapture.Builder()
            .setCaptureMode(if (useZeroShutterLag) ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(resolution(2048, 1536)).build().also(group::addUseCase)
        val bound = try {
            cameraProvider.bindToLifecycle(activity, selector, group.build())
        } catch (_: Exception) {
            if (photoMode) fallBackFromPhotos()
            else cameraFailed("Камера недоступна. Закройте другое приложение с камерой и попробуйте снова.")
            return
        }
        camera = bound
        preview = cameraPreview
        analysis = analyzer
        photoCapture = still?.let(::PhotoCapture)
        cameraError = null
        previousTarget = null
        focusedTarget = null
        lastFocusTime = 0
        lastZoomTime = 0
        manualFocusUntil = 0
        searchingSince = 0
        triedCenter = false
        autoZoomed = false
        manualZoom = false
        photoProgress = 0
        photoTiming = null
        cameraPreview.setSurfaceProvider(binding.preview.surfaceProvider)
        analyzer?.let { source -> source.setAnalyzer(executor) { analyze(it, decoder, source) } }
        connectControls(bound)
        binding.cameraPhotoMode.isEnabled = true
        schedulePhoto(220)
        render()
    }

    private fun resolution(width: Int, height: Int) = ResolutionSelector.Builder().setResolutionStrategy(
        ResolutionStrategy(Size(width, height), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
    ).build()

    private fun fallBackFromPhotos() {
        if (useZeroShutterLag) {
            useZeroShutterLag = false
            scanGeneration++
            provider?.let(::bindCamera)
            return
        }
        photoMode = false
        scanGeneration++
        binding.cameraPhotoMode.isChecked = false
        Toast.makeText(activity, "Серия снимков недоступна. Включено сканирование по видео.", Toast.LENGTH_LONG).show()
        provider?.let(::bindCamera)
    }

    private fun schedulePhoto(delay: Long = 120) {
        binding.root.removeCallbacks(nextPhoto)
        val photo = photoCapture ?: return
        val series = photo.series
        if (!closed && photo.inFlight < 2 && cameraError == null && saveError == null &&
            !collection.isComplete && !collection.boxConflict &&
            (series == null || series.requested < SHOTS_PER_SERIES) &&
            binding.preview.previewStreamState.value == PreviewView.StreamState.STREAMING) {
            val untilNext = (series?.nextShotAt ?: 0) - SystemClock.elapsedRealtime()
            binding.root.postDelayed(nextPhoto, maxOf(delay, untilNext))
        }
    }

    private fun takePhoto() {
        val photo = photoCapture ?: return
        if (closed || photo.inFlight >= 2 || cameraError != null || saveError != null ||
            collection.isComplete || collection.boxConflict ||
            binding.preview.previewStreamState.value != PreviewView.StreamState.STREAMING) return
        if (dialog.window?.decorView?.hasWindowFocus() != true) {
            photo.series = null
            photoProgress = 0
            schedulePhoto(250)
            return
        }
        if (!photo.initialFocusRequested) {
            photo.initialFocusRequested = true
            camera?.let { focusAt(it, binding.preview.width / 2f, binding.preview.height / 2f, .25f) }
        }
        val now = SystemClock.elapsedRealtime()
        val focusDelay = photo.waitForFocusUntil - now
        if (photo.series == null && focusDelay > 0) {
            schedulePhoto(focusDelay)
            return
        }
        val generation = scanGeneration
        val series = photo.series?.takeIf { it.generation == generation }
            ?: PhotoBurst(generation, now).also {
                photo.series = it
                photoProgress = 0
                render()
            }
        val index = series.requested++
        series.nextShotAt = now + SHOT_INTERVAL_MS
        photo.inFlight++
        photo.useCase.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val capturedAt = SystemClock.elapsedRealtime()
                val shot = try {
                    if (isCurrentPhoto(photo, series)) runCatching {
                        transformFactory.getOutputTransform(image) to CameraStillFrame.Shot(image)
                    }.getOrNull() else null
                } finally {
                    image.close()
                }
                deliverPhoto(photo, series, index, shot, capturedAt)
            }

            override fun onError(exception: ImageCaptureException) {
                deliverPhoto(photo, series, index, null, SystemClock.elapsedRealtime())
            }
        })
        if (photo.series === series) schedulePhoto(0)
    }

    private fun isCurrentPhoto(photo: PhotoCapture, series: PhotoBurst) =
        !closed && photoCapture === photo && photo.series === series &&
            series.generation == scanGeneration && dialog.window?.decorView?.hasWindowFocus() == true

    private fun discardPhoto(photo: PhotoCapture, series: PhotoBurst) {
        if (photoCapture !== photo || photo.series !== series) return
        photo.series = null
        photoProgress = 0
        schedulePhoto(250)
    }

    private fun deliverPhoto(photo: PhotoCapture, series: PhotoBurst, index: Int,
                             shot: Pair<OutputTransform, CameraStillFrame.Shot>?, capturedAt: Long) {
        if (photoCapture !== photo) return
        photo.inFlight--
        if (!isCurrentPhoto(photo, series)) {
            discardPhoto(photo, series)
            schedulePhoto()
            return
        }
        if (shot == null) {
            finishPhoto(photo, series, index, null)
        } else {
            photoProgress = ++series.captured
            series.lastCaptureAt = capturedAt
            if (series.captured == SHOTS_PER_SERIES) {
                photoTiming = "Съёмка ${seconds(capturedAt - series.startedAt)} · распознаю…"
            }
            render()
            try {
                stillExecutor.execute {
                    val result = if (series.generation == scanGeneration) runCatching {
                        val (frame, reader) = checkNotNull(stillDecoder.get())
                        shot.first to frame.read(shot.second, reader, index)
                    }.getOrNull() else null
                    mainExecutor.execute { finishPhoto(photo, series, index, result) }
                }
            } catch (_: RejectedExecutionException) {
                finishPhoto(photo, series, index, null)
            }
        }
        if (photo.series === series) schedulePhoto(0)
    }

    private fun finishPhoto(photo: PhotoCapture, series: PhotoBurst, index: Int,
                            result: Pair<OutputTransform, List<CameraDetection>>?) {
        if (!isCurrentPhoto(photo, series)) {
            discardPhoto(photo, series)
            return
        }
        series.frames[index] = result?.let { (source, detections) -> visibleCodes(source, detections) }
        if (++series.processed < SHOTS_PER_SERIES) return
        photo.series = null
        val frames = series.frames.filterNotNull()
        if (frames.isEmpty()) {
            if (++photo.failures >= 3) fallBackFromPhotos() else schedulePhoto(250)
            return
        }
        photo.failures = 0
        val codes = PhotoSeriesCodes()
        frames.dropLast(1).forEach { frame -> codes.record(frame.map { it.decodedKey }) }
        val last = frames.last()
        val previous = codes.record(last.map { it.decodedKey })
        val captureTime = series.lastCaptureAt - series.startedAt
        photoTiming = "Съёмка ${seconds(captureTime)} · результат за ${seconds(SystemClock.elapsedRealtime() - series.startedAt)}"
        displayFrame(last, previous)
        schedulePhoto(maxOf(0, series.nextShotAt - SystemClock.elapsedRealtime()))
    }

    private fun seconds(ms: Long) = String.format(Locale("ru", "RU"), "%.1f с", ms / 1000.0)

    private fun connectControls(bound: Camera) {
        binding.torch.isEnabled = bound.cameraInfo.hasFlashUnit()
        bound.cameraInfo.torchState.observe(activity, torchObserver)
        binding.torch.setOnClickListener { bound.cameraControl.enableTorch(bound.cameraInfo.torchState.value != TorchState.ON) }

        val zoomState = bound.cameraInfo.zoomState
        zoomState.observe(activity, zoomObserver)
        val changeManualZoom = { zoom: Float ->
            zoomState.value?.let { state ->
                manualZoom = true
                val ratio = zoom.coerceIn(state.minZoomRatio, state.maxZoomRatio)
                bound.cameraControl.setZoomRatio(ratio)
            }
        }
        binding.cameraZoom.setOnClickListener { changeManualZoom(if ((zoomState.value?.zoomRatio ?: 1f) < 1.5f) 2f else 1f) }
        val pinch = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                changeManualZoom((zoomState.value?.zoomRatio ?: 1f) * detector.scaleFactor)
                return true
            }
        })
        var pinched = false
        binding.preview.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) pinched = false
            if (event.pointerCount > 1) pinched = true
            pinch.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP && !pinched) {
                manualFocusUntil = SystemClock.elapsedRealtime() + 1_050
                focusAt(bound, event.x, event.y, .20f)
                view.performClick()
            }
            true
        }
    }

    private fun focusAt(bound: Camera, x: Float, y: Float, area: Float) {
        val point = binding.preview.meteringPointFactory.createPoint(x, y, area)
        val focus = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(900, TimeUnit.MILLISECONDS).build()
        if (!bound.cameraInfo.isFocusMeteringSupported(focus)) return
        lastFocusTime = SystemClock.elapsedRealtime()
        val result = bound.cameraControl.startFocusAndMetering(focus)
        val photo = photoCapture ?: return
        val request = ++photo.focusRequest
        photo.waitForFocusUntil = lastFocusTime + 420
        result.addListener({
            if (photoCapture === photo && request == photo.focusRequest &&
                SystemClock.elapsedRealtime() < photo.waitForFocusUntil) {
                photo.waitForFocusUntil = 0
                schedulePhoto(40)
            }
        }, mainExecutor)
    }

    private fun aimAtUnreadCode(visible: List<CameraDetection>, allowZoom: Boolean = true) {
        val bound = camera ?: return
        val width = binding.preview.width.toFloat()
        val height = binding.preview.height.toFloat()
        val now = SystemClock.elapsedRealtime()
        if (now < manualFocusUntil || collection.isComplete || collection.boxConflict) return
        if (visible.isEmpty()) {
            if (searchingSince == 0L) searchingSince = now
            if (!triedCenter && now - searchingSince >= 240 && now - lastFocusTime >= 600) {
                triedCenter = true
                focusAt(bound, width / 2, height / 2, .25f)
            }
        } else {
            searchingSince = 0
            triedCenter = false
        }
        val unread = visible.filter { it.decodedKey == null }
        val target = unread.minByOrNull { abs(it.centerX / width - .5f) + abs(it.centerY / height - .5f) }
        val zoom = bound.cameraInfo.zoomState.value
        if (target == null) {
            previousTarget = null
            if (now - lastTargetTime >= 650) focusedTarget = null
            if (allowZoom && autoZoomed && !manualZoom && zoom != null && now - lastTargetTime >= 850) {
                autoZoomed = false
                lastZoomTime = now
                focusedTarget = null
                bound.cameraControl.setZoomRatio(1f.coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio))
            }
            return
        }

        lastTargetTime = now
        fun near(other: CameraDetection?) = other != null &&
            abs(target.centerX - other.centerX) < width * .07f &&
            abs(target.centerY - other.centerY) < height * .07f
        val stable = near(previousTarget)
        if (allowZoom) previousTarget = target
        if (allowZoom && stable && unread.size == 1 && !manualZoom && zoom != null &&
            now - lastZoomTime >= 650 && now - lastFocusTime >= 120) {
            val ratio = cameraZoomForCode(visible, target.span, width, height, zoom.zoomRatio, zoom.maxZoomRatio)
            if (ratio != null) {
                autoZoomed = true
                lastZoomTime = now
                focusedTarget = null
                bound.cameraControl.setZoomRatio(ratio)
                return
            }
        }
        if (now - lastZoomTime < 120 || now - lastFocusTime < 300) return
        if (!near(focusedTarget)) {
            focusedTarget = target
            focusAt(bound, target.centerX, target.centerY, .12f)
        }
    }

    private fun analyze(image: ImageProxy, decoder: CameraFrameDecoder, source: ImageAnalysis) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameTime < 115) return
            lastFrameTime = now
            val generation = scanGeneration
            val mapping = transformFactory.getOutputTransform(image)
            val detections = decoder.read(MatrixFrame(image)) { coarse ->
                if (coarse.isEmpty() || coarse.any { it.decodedKey == null }) {
                    val candidates = coarse.map { it.copy(corners = it.corners.copyOf()) }
                    mainExecutor.execute {
                        if (acceptVideoResult(source, generation)) {
                            visibleCodes(mapping, candidates)?.let { aimAtUnreadCode(it, allowZoom = false) }
                        }
                    }
                }
            }
            activity.runOnUiThread {
                if (acceptVideoResult(source, generation)) {
                    visibleCodes(mapping, detections)?.let { displayFrame(it) }
                }
            }
        } catch (_: Exception) {
            activity.runOnUiThread {
                if (!closed && analysis === source) cameraFailed("Распознавание прервалось. Откройте камеру заново.")
            }
        } finally {
            image.close()
        }
    }

    private fun acceptVideoResult(source: ImageAnalysis, generation: Int) =
        !closed && analysis === source && generation == scanGeneration &&
            dialog.window?.decorView?.hasWindowFocus() == true

    private fun visibleCodes(source: OutputTransform, detections: List<CameraDetection>): List<CameraDetection>? {
        val target = binding.preview.outputTransform ?: return null
        val mapper = CoordinateTransform(source, target)
        detections.forEach { mapper.mapPoints(it.corners) }
        return detections.filter {
            it.centerX >= 0 && it.centerX < binding.preview.width && it.centerY >= 0 && it.centerY < binding.preview.height
        }.sortedWith(compareBy({ it.centerY }, { it.centerX }))
    }

    private fun displayFrame(visible: List<CameraDetection>, earlierCodes: List<String> = emptyList()) {
        val codes = visible.map { it.decodedKey } + earlierCodes
        onPairingQr?.let { accept ->
            val pairing = codes.filterNotNull().map(Codes::withoutPrefix).filter { it.startsWith("CZPAIR1:") }.distinct()
            val message = when {
                pairing.size > 1 -> "Оставьте в кадре один QR помощника."
                pairing.size == 1 -> {
                    val code = pairing.single()
                    val error = rejectedPairing?.takeIf { it.first == code }?.second ?: accept(code) ?: return
                    rejectedPairing = code to error
                    error
                }
                codes.any { it != null } -> "Нужен QR из окна подключения помощника ПК."
                else -> null
            }
            binding.codeOverlay.update(visible)
            aimAtUnreadCode(visible)
            if (message == null) render() else binding.cameraStatus.text = message
            return
        }
        if (onCatalogCodes != null) {
            fun code(raw: String?) = raw?.let { runCatching { Codes.normalize(it) }.getOrNull() }
            codes.mapNotNull(::code).forEach { if (catalogCodes.size < 50) catalogCodes.add(it) }
            binding.codeOverlay.update(visible.map { detection ->
                val normalized = code(detection.decodedKey)
                detection.copy(state = catalogCameraColor(normalized?.takeIf { it in catalogCodes }, catalogKnownCodes))
            })
            aimAtUnreadCode(visible)
            render()
            return
        }
        onProfileGtin?.let { accepted ->
            fun gtin(raw: String?) = raw?.let { runCatching { Codes.profileGtin(it) }.getOrNull() }
            val values = codes.mapNotNull(::gtin).distinct()
            binding.codeOverlay.update(visible.map { detection ->
                detection.copy(state = when {
                    detection.decodedKey == null -> CameraCodeState.UNREAD
                    gtin(detection.decodedKey) in values && values.size == 1 -> CameraCodeState.READ
                    else -> CameraCodeState.REJECTED
                })
            })
            aimAtUnreadCode(visible)
            when {
                values.size == 1 -> accepted(values.single())
                values.size > 1 -> binding.cameraStatus.text = "Оставьте в кадре один нужный код."
                codes.any { it != null } -> binding.cameraStatus.text = "В считанном коде нет корректного GTIN."
                else -> render()
            }
            return
        }
        onIdentifyBoxes?.let { identify ->
            binding.codeOverlay.update(visible.map {
                it.copy(state = if (it.decodedKey == null) CameraCodeState.UNREAD else CameraCodeState.READ)
            })
            aimAtUnreadCode(visible)
            val decoded = codes.filterNotNull()
            if (decoded.isNotEmpty()) identify(decoded)
            return
        }
        if (collection.box == null && !collection.boxConflict && onCheckFirstProfile(codes)) return
        val wasOpen = collection.box != null
        val wasComplete = collection.isComplete
        val observation = collection.observe(codes)
        if (live && (wasOpen != (collection.box != null) || observation.newPacks > 0)) {
            onWorkingDraft(collection.box, (session.packs + collection.pendingCodes()).filter { it != collection.box }.distinct())
        }
        binding.codeOverlay.update(visible.mapIndexed { i, detection -> detection.copy(state = observation.states[i]) })
        aimAtUnreadCode(visible)
        if (!wasOpen && collection.box != null && !collection.boxConflict) onOpened()
        if (observation.newPacks > 0) onPacksAccepted(observation.newPacks)
        if (!live && !wasComplete && collection.isComplete) onTestAssembled()
        if (!collection.isComplete) binding.root.removeCallbacks(autoSave)
        if ((!wasComplete || !autoSavePending) && collection.isComplete) scheduleSave()
        render()
    }

    private var autoSavePending = false
    private fun scheduleSave() {
        autoSavePending = false
        if (live && collection.isComplete && cameraError == null && saveError == null) {
            binding.root.removeCallbacks(autoSave)
            autoSavePending = binding.root.postDelayed(autoSave, 450)
        }
    }

    private fun finishSet() {
        autoSavePending = false
        if (closed || cameraError != null || saveError != null) return
        val codes = collection.completeCodes() ?: return
        if (!live) {
            beginNext((listOfNotNull(collection.box) + codes).toSet())
            render()
            return
        }
        onSave(session, codes, collection.fullCodes).fold(onSuccess = { next ->
            val finishedCodes = listOfNotNull(collection.box) + session.packs + codes
            if (next == null) {
                cameraFailed("Набор сохранён. Для следующего начните новую рабочую сессию.")
            } else {
                session = next
                beginNext(finishedCodes.toSet())
            }
        }, onFailure = { error ->
            saveError = error.message ?: "Не удалось сохранить набор."
        })
        render()
    }

    private fun beginNext(finishedCodes: Set<String>) {
        previousCodes = finishedCodes
        scanGeneration++
        setSaved = true
        collection = newCollection()
        binding.codeOverlay.clear()
        schedulePhoto()
    }

    private fun cameraFailed(message: String) {
        cameraError = message
        binding.root.removeCallbacks(nextPhoto)
        binding.root.removeCallbacks(autoSave)
        analysis?.clearAnalyzer()
        binding.codeOverlay.clear()
        binding.torch.isEnabled = false
        binding.cameraZoom.isEnabled = false
        render()
    }

    private fun render() {
        if (onPairingQr != null) {
            binding.cameraSave.visibility = View.GONE
            binding.cameraStatus.text = cameraError ?: "Наведите камеру на QR подключения в помощнике ПК."
            return
        }
        if (onCatalogCodes != null) {
            binding.cameraSave.isEnabled = catalogCodes.isNotEmpty()
            val action = "Результаты · ${catalogCodes.size}"
            if (binding.cameraSave.text != action) binding.cameraSave.text = action
            val known = catalogKnownCodes
            val status = cameraError ?: if (known == null) {
                "Полная копия не загружена. Жёлтый — код ещё не проверен."
            } else {
                val present = catalogCodes.count { it in known }
                "Красные — в базе: $present · Зелёные — нет в копии: ${catalogCodes.size - present}"
            }
            if (binding.cameraStatus.text != status) binding.cameraStatus.text = status
            return
        }
        if (onProfileGtin != null) {
            binding.cameraSave.visibility = View.GONE
            binding.cameraStatus.text = cameraError ?: "Наведите камеру на один код ЧЗ или товарный штрихкод."
            return
        }
        if (onIdentifyBoxes != null) {
            binding.cameraSave.visibility = View.GONE
            binding.cameraStatus.text = cameraError ?: "Наведите камеру на код коробки собранного набора."
            return
        }
        val count = "${collection.count}/${collection.total}"
        if (binding.cameraCount.text != count) binding.cameraCount.text = count
        val modeLabel = when {
            !live -> "Тестовый режим · без записи"
            session.environment == "production" -> "Рабочий режим · реальный контур"
            else -> "Рабочий режим · песочница"
        }
        if (binding.liveMode.text != modeLabel) binding.liveMode.text = modeLabel
        val photoLabel = if (photoMode && photoProgress > 0) {
            "Серия снимков · $photoProgress/$SHOTS_PER_SERIES"
        } else "Серия снимков"
        if (binding.cameraPhotoMode.text != photoLabel) binding.cameraPhotoMode.text = photoLabel
        binding.cameraPhotoTiming.visibility = if (photoMode && photoTiming != null) View.VISIBLE else View.GONE
        if (binding.cameraPhotoTiming.text != photoTiming) binding.cameraPhotoTiming.text = photoTiming.orEmpty()
        val complete = collection.isComplete
        val text = cameraError ?: saveError ?: when {
            collection.boxConflict -> "Замечена другая коробка. Оставьте один набор и начните заново."
            complete && live -> "Набор собран. Сохранение…"
            complete -> "Состав совпадает с шаблоном. Можно завершить тест."
            collection.box == null && setSaved && live -> "Набор сохранён. Покажите код следующей коробки."
            collection.box == null && setSaved -> "Тест завершён. Можно проверить следующую коробку."
            collection.box == null && photoMode -> "Держите коробку и пачки в кадре до конца серии."
            collection.box == null -> "Покажите коробку и пачки одного набора. Коснитесь мелкого кода для фокуса."
            collection.rejectedInFrame > 0 -> "Красным отмечены лишние коды. Считайте оставшиеся пачки."
            else -> "Коробка считана. Считайте оставшиеся пачки."
        }
        if (binding.cameraStatus.text != text) binding.cameraStatus.text = text
        binding.cameraSave.visibility = if (live) View.GONE else View.VISIBLE
        binding.cameraSave.isEnabled = complete && cameraError == null && saveError == null
        binding.cameraReset.isEnabled = cameraError == null &&
            (collection.hasPendingCodes || collection.boxConflict || saveError != null || !live && setSaved)
    }

    private fun releaseCamera() {
        if (closed) return
        closed = true
        scanGeneration++
        binding.root.removeCallbacks(autoSave)
        binding.preview.previewStreamState.removeObserver(streamObserver)
        detachCamera()
        executor.shutdown()
        stillExecutor.shutdown()
    }

    private fun detachCamera() {
        binding.root.removeCallbacks(nextPhoto)
        camera?.cameraInfo?.torchState?.removeObserver(torchObserver)
        camera?.cameraInfo?.zoomState?.removeObserver(zoomObserver)
        analysis?.clearAnalyzer()
        val useCases = listOfNotNull(preview, analysis, photoCapture?.useCase).toTypedArray()
        camera = null
        preview = null
        analysis = null
        photoCapture = null
        if (useCases.isNotEmpty()) provider?.unbind(*useCases)
    }
}

internal fun catalogCameraColor(code: String?, known: Set<String>?): CameraCodeState = when {
    code == null || known == null -> CameraCodeState.UNREAD
    code in known -> CameraCodeState.REJECTED
    else -> CameraCodeState.READ
}
