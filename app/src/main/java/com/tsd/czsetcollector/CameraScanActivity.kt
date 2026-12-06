package com.tsd.czsetcollector

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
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
import com.tsd.czsetcollector.databinding.ActivityCameraScanBinding
import java.util.concurrent.Executors
import zxingcpp.BarcodeReader

@OptIn(markerClass = [TransformExperimental::class])
class CameraScanActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCameraScanBinding
    private lateinit var collection: CameraCollection
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = true
        isUsingRotationDegrees = true
    }
    private var analysis: ImageAnalysis? = null
    private var cameraError: String? = null
    private var lastFrameTime = 0L
    @Volatile private var scanGeneration = 0

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else cameraFailed("Разрешите доступ к камере в настройках Android.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val setGtin = intent.getStringExtra(SET_GTIN)
        val composition = intent.getStringExtra(COMPOSITION)
        if (setGtin == null || composition == null) {
            finish()
            return
        }
        val template = Template(setGtin, Codes.composition(composition))
        collection = CameraCollection(template, intent.getStringExtra(BOX), intent.getStringArrayListExtra(PACKS).orEmpty())
        if (savedInstanceState != null) {
            collection.restore(savedInstanceState.getStringArrayList(CODES).orEmpty(), savedInstanceState.getBoolean(BOX_CONFLICT))
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityCameraScanBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        binding.preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        binding.cameraBack.setOnClickListener { finish() }
        binding.cameraReset.setOnClickListener {
            scanGeneration++
            collection.reset()
            binding.codeOverlay.clear()
            render()
        }
        binding.cameraSave.setOnClickListener {
            val codes = collection.completeCodes() ?: return@setOnClickListener
            setResult(RESULT_OK, Intent().apply {
                putStringArrayListExtra(CODES, ArrayList(codes))
                putExtra(SESSION, intent.getStringExtra(SESSION))
                putExtra(CURRENT, intent.getStringExtra(CURRENT))
            })
            finish()
        }
        render()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else if (savedInstanceState == null) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        } else {
            cameraFailed("Разрешите доступ к камере в настройках Android.")
        }
    }

    private fun startCamera() {
        binding.preview.doOnLayout {
            val provider = ProcessCameraProvider.getInstance(this)
            provider.addListener({
                if (isFinishing || isDestroyed) return@addListener
                try {
                    val reader = BarcodeReader(BarcodeReader.Options(
                        formats = setOf(BarcodeReader.Format.DATA_MATRIX),
                        tryHarder = true,
                        tryRotate = true,
                        tryInvert = true,
                        tryDownscale = true,
                        maxNumberOfSymbols = 96,
                        returnErrors = true,
                    ))
                    val cameraProvider = provider.get()
                    val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else CameraSelector.DEFAULT_FRONT_CAMERA
                    val preview = Preview.Builder().build().apply { setSurfaceProvider(binding.preview.surfaceProvider) }
                    val analyzer = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                            ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        ).build())
                        .build()
                    val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(analyzer).apply {
                        binding.preview.viewPort?.let(::setViewPort)
                    }.build()
                    val camera = cameraProvider.bindToLifecycle(this, selector, group)
                    analysis = analyzer
                    analyzer.setAnalyzer(analysisExecutor) { analyze(it, reader) }
                    binding.torch.isEnabled = camera.cameraInfo.hasFlashUnit()
                    camera.cameraInfo.torchState.observe(this) { state ->
                        binding.torch.text = if (state == TorchState.ON) "Выключить фонарь" else "Фонарь"
                    }
                    binding.torch.setOnClickListener {
                        camera.cameraControl.enableTorch(camera.cameraInfo.torchState.value != TorchState.ON)
                    }
                    binding.preview.setOnTouchListener { view, event ->
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            val point = binding.preview.meteringPointFactory.createPoint(event.x, event.y)
                            val focus = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE).build()
                            if (camera.cameraInfo.isFocusMeteringSupported(focus)) camera.cameraControl.startFocusAndMetering(focus)
                            view.performClick()
                        }
                        true
                    }
                } catch (_: Exception) {
                    cameraFailed("Камера недоступна. Закройте другое приложение с камерой и попробуйте снова.")
                } catch (_: LinkageError) {
                    cameraFailed("На этом устройстве не удалось запустить распознавание Data Matrix.")
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun analyze(image: ImageProxy, reader: BarcodeReader) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameTime < 120) return
            lastFrameTime = now
            val generation = scanGeneration
            val mapping = transformFactory.getOutputTransform(image)
            val detections = reader.read(image).mapNotNull { result ->
                val p = result.position
                val corners = floatArrayOf(p.topLeft.x.toFloat(), p.topLeft.y.toFloat(), p.topRight.x.toFloat(),
                    p.topRight.y.toFloat(), p.bottomRight.x.toFloat(), p.bottomRight.y.toFloat(),
                    p.bottomLeft.x.toFloat(), p.bottomLeft.y.toFloat())
                if (corners[0] == corners[4] && corners[1] == corners[5]) return@mapNotNull null
                val decoded = result.bytes?.takeIf { result.error == null && it.isNotEmpty() }
                    ?.toString(Charsets.ISO_8859_1)?.trimStart('\u001d')
                CameraDetection(corners, decoded)
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && generation == scanGeneration) displayFrame(mapping, detections)
            }
        } catch (_: Exception) {
            runOnUiThread { if (!isFinishing && !isDestroyed) cameraFailed("Распознавание прервалось. Откройте камеру заново.") }
        } finally {
            image.close()
        }
    }

    private fun displayFrame(source: OutputTransform, detections: List<CameraDetection>) {
        val target = binding.preview.outputTransform ?: return
        val mapper = CoordinateTransform(source, target)
        detections.forEach { mapper.mapPoints(it.corners) }
        val visible = detections.filter { detection ->
            val corners = detection.corners
            val centerX = (corners[0] + corners[2] + corners[4] + corners[6]) * .25f
            val centerY = (corners[1] + corners[3] + corners[5] + corners[7]) * .25f
            centerX >= 0 && centerX < binding.preview.width && centerY >= 0 && centerY < binding.preview.height
        }.sortedWith(compareBy({ it.corners[1] }, { it.corners[0] }))
        val states = collection.observe(visible.map { it.decodedKey })
        binding.codeOverlay.update(visible.mapIndexed { i, detection -> detection.copy(state = states[i]) })
        render()
    }

    private fun cameraFailed(message: String) {
        cameraError = message
        analysis?.clearAnalyzer()
        binding.codeOverlay.clear()
        binding.torch.isEnabled = false
        render()
    }

    private fun render() {
        val count = "${collection.count}/${collection.total}"
        if (binding.cameraCount.text != count) binding.cameraCount.text = count
        val complete = collection.isComplete
        val text = cameraError ?: when {
            collection.boxConflict -> "Замечена другая коробка. Оставьте один набор и начните заново."
            complete && collection.rejectedInFrame > 0 -> "Набор готов. Коды с красными рамками в него не войдут."
            complete -> "Состав совпадает с шаблоном. Сохраните набор."
            collection.box == null -> "Покажите код коробки и коды её пачек. В кадре должен быть один набор."
            collection.rejectedInFrame > 0 -> "Красным отмечены лишние коды. Считайте оставшиеся пачки."
            else -> "Коробка считана. Поднесите камеру к оставшимся пачкам."
        }
        if (binding.cameraStatus.text != text) binding.cameraStatus.text = text
        binding.cameraSave.isEnabled = complete && cameraError == null
        binding.cameraReset.isEnabled = cameraError == null && (collection.hasPendingCodes || collection.boxConflict)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::collection.isInitialized) {
            outState.putStringArrayList(CODES, ArrayList(collection.pendingCodes()))
            outState.putBoolean(BOX_CONFLICT, collection.boxConflict)
        }
    }

    override fun onDestroy() {
        scanGeneration++
        analysis?.clearAnalyzer()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        internal const val CODES = "camera.codes"
        internal const val SESSION = "camera.session"
        internal const val CURRENT = "camera.current"
        private const val SET_GTIN = "camera.setGtin"
        private const val COMPOSITION = "camera.composition"
        private const val BOX = "camera.box"
        private const val PACKS = "camera.packs"
        private const val BOX_CONFLICT = "camera.boxConflict"

        internal fun launchIntent(context: Context, template: Template, snapshot: Snapshot) =
            Intent(context, CameraScanActivity::class.java).apply {
                putExtra(SET_GTIN, template.setGtin)
                putExtra(COMPOSITION, template.expected.entries.joinToString("\n") { "${it.key}=${it.value}" })
                putExtra(SESSION, SessionAccounting.active(snapshot)?.id)
                putExtra(CURRENT, snapshot.current?.id)
                putExtra(BOX, snapshot.current?.setCode)
                putStringArrayListExtra(PACKS, ArrayList(snapshot.current?.children.orEmpty()))
            }
    }
}
