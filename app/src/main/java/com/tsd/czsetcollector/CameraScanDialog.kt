package com.tsd.czsetcollector

import android.app.Dialog
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@OptIn(markerClass = [TransformExperimental::class])
internal class CameraScanDialog(
    private val activity: AppCompatActivity,
    private var session: CameraSession,
    savedState: Bundle?,
    private val onOpened: () -> Unit,
    private val onTestCompleted: () -> Unit,
    private val onSave: (CameraSession, List<String>) -> Result<CameraSession?>,
    private val onDismiss: () -> Unit,
) {
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val binding = ActivityCameraScanBinding.inflate(activity.layoutInflater)
    private val executor = Executors.newSingleThreadExecutor()
    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = true
        isUsingRotationDegrees = true
    }
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private val torchObserver = Observer<Int> { state ->
        binding.torch.text = if (state == TorchState.ON) "Фонарь вкл." else "Фонарь"
    }
    private val zoomObserver = Observer<ZoomState> { state ->
        binding.cameraZoom.text = String.format(Locale.ROOT, "%.1f×", state.zoomRatio)
        binding.cameraZoom.isEnabled = cameraError == null && state.maxZoomRatio > state.minZoomRatio
    }
    private var previousCodes = emptySet<String>()
    private var live = savedState?.getBoolean("live") ?: false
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
    @Volatile private var scanGeneration = 0
    private val autoSave = Runnable {
        autoSavePending = false
        if (live && dialog.isShowing && dialog.window?.decorView?.hasWindowFocus() == true) finishSet()
    }

    init {
        if (savedState != null && savedState.getString("session") == session.sessionId &&
            savedState.getString("current") == session.currentId) {
            previousCodes = savedState.getStringArrayList("previous").orEmpty().toSet()
            collection = newCollection()
            collection.restore(savedState.getStringArrayList("codes").orEmpty(), savedState.getBoolean("boxConflict"))
            setSaved = previousCodes.isNotEmpty()
        }
        binding.preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        binding.preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        binding.cameraBack.setOnClickListener { dismiss() }
        binding.liveMode.isChecked = live
        binding.liveMode.setOnCheckedChangeListener { _, enabled ->
            live = enabled
            scanGeneration++
            previousCodes = emptySet()
            collection = newCollection()
            setSaved = false
            saveError = null
            binding.codeOverlay.clear()
            binding.root.removeCallbacks(autoSave)
            render()
        }
        binding.cameraReset.setOnClickListener {
            scanGeneration++
            binding.root.removeCallbacks(autoSave)
            if (!live && setSaved) {
                previousCodes = emptySet()
                setSaved = false
                collection = newCollection()
            } else collection.reset()
            saveError = null
            binding.codeOverlay.clear()
            render()
        }
        binding.cameraSave.setOnClickListener { if (!live) finishSet() }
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
        putStringArrayList("previous", ArrayList(previousCodes))
        putStringArrayList("codes", ArrayList(collection.pendingCodes()))
        putBoolean("boxConflict", collection.boxConflict)
    }

    private fun newCollection() = CameraCollection(session.template, session.box.takeIf { live },
        if (live) session.packs else emptyList(), previousCodes)

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (closed || activity.isDestroyed || !dialog.isShowing) return@addListener
            try {
                val decoder = CameraFrameDecoder()
                val cameraProvider = future.get()
                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else CameraSelector.DEFAULT_FRONT_CAMERA
                val cameraPreview = Preview.Builder().build().apply { setSurfaceProvider(binding.preview.surfaceProvider) }
                val analyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(2560, 1920), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    ).build())
                    .build()
                val group = UseCaseGroup.Builder().addUseCase(cameraPreview).addUseCase(analyzer).apply {
                    binding.preview.viewPort?.let(::setViewPort)
                }.build()
                val bound = cameraProvider.bindToLifecycle(activity, selector, group)
                provider = cameraProvider
                camera = bound
                preview = cameraPreview
                analysis = analyzer
                analyzer.setAnalyzer(executor) { analyze(it, decoder) }
                connectControls(bound)
            } catch (_: Exception) {
                cameraFailed("Камера недоступна. Закройте другое приложение с камерой и попробуйте снова.")
            } catch (_: LinkageError) {
                cameraFailed("На этом устройстве не удалось запустить распознавание Data Matrix.")
            }
        }, ContextCompat.getMainExecutor(activity))
    }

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
                manualFocusUntil = SystemClock.elapsedRealtime() + 2_000
                focusAt(bound, event.x, event.y)
                view.performClick()
            }
            true
        }
    }

    private fun focusAt(bound: Camera, x: Float, y: Float) {
        val point = binding.preview.meteringPointFactory.createPoint(x, y, .16f)
        val focus = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(2, TimeUnit.SECONDS).build()
        if (bound.cameraInfo.isFocusMeteringSupported(focus)) bound.cameraControl.startFocusAndMetering(focus)
    }

    private fun aimAtUnreadCode(visible: List<CameraDetection>) {
        val bound = camera ?: return
        val width = binding.preview.width.toFloat()
        val height = binding.preview.height.toFloat()
        val now = SystemClock.elapsedRealtime()
        if (now < manualFocusUntil) return
        val unread = if (collection.isComplete || collection.boxConflict) emptyList()
            else visible.filter { it.decodedKey == null }
        val target = unread.minByOrNull { abs(it.centerX / width - .5f) + abs(it.centerY / height - .5f) }
        val zoom = bound.cameraInfo.zoomState.value
        if (target == null) {
            previousTarget = null
            if (autoZoomed && !manualZoom && zoom != null && now - lastTargetTime >= 850) {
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
        previousTarget = target
        if (stable && unread.size == 1 && !manualZoom && zoom != null && now - lastZoomTime >= 650) {
            val ratio = cameraZoomForCode(visible, target.span, width, height, zoom.zoomRatio, zoom.maxZoomRatio)
            if (ratio != null) {
                autoZoomed = true
                lastZoomTime = now
                focusedTarget = null
                bound.cameraControl.setZoomRatio(ratio)
                return
            }
        }
        if (now - lastZoomTime < 350 || now - lastFocusTime < 650) return
        if (!near(focusedTarget) || now - lastFocusTime >= 2_500) {
            lastFocusTime = now
            focusedTarget = target
            focusAt(bound, target.centerX, target.centerY)
        }
    }

    private fun analyze(image: ImageProxy, decoder: CameraFrameDecoder) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameTime < 115) return
            lastFrameTime = now
            val generation = scanGeneration
            val mapping = transformFactory.getOutputTransform(image)
            val detections = decoder.read(image)
            activity.runOnUiThread {
                if (!closed && generation == scanGeneration) displayFrame(mapping, detections)
            }
        } catch (_: Exception) {
            activity.runOnUiThread { if (!closed) cameraFailed("Распознавание прервалось. Откройте камеру заново.") }
        } finally {
            image.close()
        }
    }

    private fun displayFrame(source: OutputTransform, detections: List<CameraDetection>) {
        val target = binding.preview.outputTransform ?: return
        val mapper = CoordinateTransform(source, target)
        detections.forEach { mapper.mapPoints(it.corners) }
        val visible = detections.filter {
            it.centerX >= 0 && it.centerX < binding.preview.width && it.centerY >= 0 && it.centerY < binding.preview.height
        }.sortedWith(compareBy({ it.centerY }, { it.centerX }))
        val wasOpen = collection.box != null
        val wasComplete = collection.isComplete
        val states = collection.observe(visible.map { it.decodedKey })
        binding.codeOverlay.update(visible.mapIndexed { i, detection -> detection.copy(state = states[i]) })
        aimAtUnreadCode(visible)
        if (!wasOpen && collection.box != null && !collection.boxConflict) onOpened()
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
            onTestCompleted()
            beginNext((listOfNotNull(collection.box) + codes).toSet())
            render()
            return
        }
        onSave(session, codes).fold(onSuccess = { next ->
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
    }

    private fun cameraFailed(message: String) {
        cameraError = message
        binding.root.removeCallbacks(autoSave)
        analysis?.clearAnalyzer()
        binding.codeOverlay.clear()
        binding.torch.isEnabled = false
        binding.cameraZoom.isEnabled = false
        render()
    }

    private fun render() {
        val count = "${collection.count}/${collection.total}"
        if (binding.cameraCount.text != count) binding.cameraCount.text = count
        val modeLabel = when {
            !live -> "Тестовый режим · без записи"
            session.environment == "production" -> "Рабочий режим · реальный контур"
            else -> "Рабочий режим · песочница"
        }
        if (binding.liveMode.text != modeLabel) binding.liveMode.text = modeLabel
        val complete = collection.isComplete
        val text = cameraError ?: saveError ?: when {
            collection.boxConflict -> "Замечена другая коробка. Оставьте один набор и начните заново."
            complete && live -> "Набор собран. Сохранение…"
            complete -> "Состав совпадает с шаблоном. Можно завершить тест."
            collection.box == null && setSaved && live -> "Набор сохранён. Покажите код следующей коробки."
            collection.box == null && setSaved -> "Тест завершён. Можно проверить следующую коробку."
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
        camera?.cameraInfo?.torchState?.removeObserver(torchObserver)
        camera?.cameraInfo?.zoomState?.removeObserver(zoomObserver)
        analysis?.clearAnalyzer()
        val useCases = listOfNotNull(preview, analysis).toTypedArray()
        if (useCases.isNotEmpty()) provider?.unbind(*useCases)
        executor.shutdown()
    }
}
