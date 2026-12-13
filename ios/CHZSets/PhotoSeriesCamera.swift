import AVFoundation
import ImageIO
import SwiftUI
import UIKit
import Vision

// Capture on one queue and run recognition on up to three independent photos in memory.
private final class PhotoSeriesCapture: NSObject, AVCapturePhotoCaptureDelegate {
    struct Code {
        let value: String?
        let bounds: CGRect
    }

    struct Frame {
        let id: Int64
        let size: CGSize
        let codes: [Code]
    }
    private enum CaptureResult { case frame(Frame), failed }

    let session = AVCaptureSession()
    private let photos = AVCapturePhotoOutput()
    private let cameraQueue = DispatchQueue(label: "chz.photo.camera", qos: .userInitiated)
    private let decoding = DispatchQueue(label: "chz.photo.recognition", qos: .userInitiated, attributes: .concurrent)
    private let onFrame: @MainActor (Frame) -> Void
    private let unavailable: @MainActor (String) -> Void
    private let torchUnavailable: @MainActor () -> Void
    private let types: [VNBarcodeSymbology]
    private let payload: ScanPayload
    private var timer: DispatchSourceTimer?
    private var device: AVCaptureDevice?
    private var pending: [Int64] = []
    private var results: [Int64: CaptureResult] = [:]
    private var manualZoom = false
    private var wantsTorch = false
    private var torchIsOn = false

    init(types: [VNBarcodeSymbology], payload: ScanPayload,
         onFrame: @escaping @MainActor (Frame) -> Void, unavailable: @escaping @MainActor (String) -> Void,
         torchUnavailable: @escaping @MainActor () -> Void) {
        self.types = types
        self.payload = payload
        self.onFrame = onFrame
        self.unavailable = unavailable
        self.torchUnavailable = torchUnavailable
        super.init()
    }

    func start() {
        cameraQueue.async { [self] in
            guard timer == nil else { return }
            do {
                if device == nil { try configure() }
                session.startRunning()
                if wantsTorch { applyTorch() }
                let timer = DispatchSource.makeTimerSource(queue: cameraQueue)
                timer.schedule(deadline: .now(), repeating: .milliseconds(333), leeway: .milliseconds(30))
                timer.setEventHandler { [weak self] in self?.capture() }
                self.timer = timer
                timer.resume()
            } catch {
                Task { @MainActor in unavailable(error.localizedDescription) }
            }
        }
    }

    func stop() {
        cameraQueue.async { [self] in
            timer?.cancel()
            timer = nil
            pending.removeAll()
            results.removeAll()
            wantsTorch = false
            if torchIsOn { applyTorch() }
            if session.isRunning { session.stopRunning() }
        }
    }

    func updateTorch(_ enabled: Bool) {
        cameraQueue.async { [self] in
            guard wantsTorch != enabled || torchIsOn != enabled else { return }
            wantsTorch = enabled
            if session.isRunning { applyTorch() }
        }
    }

    private func applyTorch() {
        if let device, CameraLight.set(wantsTorch, on: device) {
            torchIsOn = wantsTorch
        } else if wantsTorch {
            wantsTorch = false
            DispatchQueue.main.async { self.torchUnavailable() }
        }
    }

    func focus(at point: CGPoint) {
        cameraQueue.async { [self] in
            guard let device, (try? device.lockForConfiguration()) != nil else { return }
            defer { device.unlockForConfiguration() }
            if device.isFocusPointOfInterestSupported && device.isFocusModeSupported(.continuousAutoFocus) {
                device.focusPointOfInterest = point
                device.focusMode = .continuousAutoFocus
            }
            if device.isExposurePointOfInterestSupported && device.isExposureModeSupported(.continuousAutoExposure) {
                device.exposurePointOfInterest = point
                device.exposureMode = .continuousAutoExposure
            }
        }
    }

    func zoom(by scale: CGFloat) {
        cameraQueue.async { [self] in
            guard let device else { return }
            manualZoom = true
            setZoom(device.videoZoomFactor * scale, device: device)
        }
    }

    private func configure() throws {
        guard let camera = CameraLight.rearCamera else {
            throw SetError("Задняя камера недоступна.")
        }
        let input = try AVCaptureDeviceInput(device: camera)
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        session.sessionPreset = .photo
        guard session.canAddInput(input) else { throw SetError("Не удалось включить заднюю камеру.") }
        session.addInput(input)
        guard session.canAddOutput(photos) else {
            session.removeInput(input)
            throw SetError("На этом iPhone серийная съёмка недоступна.")
        }
        session.addOutput(photos)
        photos.maxPhotoQualityPrioritization = .speed
        if let connection = photos.connection(with: .video), connection.isVideoRotationAngleSupported(90) {
            connection.videoRotationAngle = 90
        }
        if (try? camera.lockForConfiguration()) != nil {
            if camera.isFocusModeSupported(.continuousAutoFocus) { camera.focusMode = .continuousAutoFocus }
            if camera.isExposureModeSupported(.continuousAutoExposure) { camera.exposureMode = .continuousAutoExposure }
            camera.unlockForConfiguration()
        }
        device = camera
    }

    private func capture() {
        guard session.isRunning, pending.count < 3, photos.connection(with: .video)?.isActive == true else { return }
        let settings = AVCapturePhotoSettings()
        settings.photoQualityPrioritization = .speed
        pending.append(settings.uniqueID)
        photos.capturePhoto(with: settings, delegate: self)
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        let id = photo.resolvedSettings.uniqueID
        guard error == nil, let bytes = photo.fileDataRepresentation() else { complete(id, frame: nil); return }
        decoding.async { [self] in
            let frame = autoreleasepool { read(bytes, id: id) }
            complete(id, frame: frame)
        }
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishCaptureFor resolvedSettings: AVCaptureResolvedPhotoSettings,
                     error: Error?) {
        if error != nil { complete(resolvedSettings.uniqueID, frame: nil) }
    }

    private func complete(_ id: Int64, frame: Frame?) {
        cameraQueue.async { [self] in
            guard pending.contains(id), results[id] == nil else { return }
            results[id] = frame.map(CaptureResult.frame) ?? .failed
            while let next = pending.first, let result = results.removeValue(forKey: next) {
                pending.removeFirst()
                guard case .frame(let picture) = result else { continue }
                autoZoom(picture.codes)
                DispatchQueue.main.async { self.onFrame(picture) }
            }
        }
    }

    private func autoZoom(_ codes: [Code]) {
        guard !manualZoom, let device, device.videoZoomFactor < 1.5, !codes.isEmpty else { return }
        let region = codes.reduce(CGRect.null) { $0.union($1.bounds) }
        let centered = (0.27...0.73).contains(region.midX) && (0.27...0.73).contains(region.midY)
        if centered && region.width < 0.45 && region.height < 0.45 &&
            codes.contains(where: { min($0.bounds.width, $0.bounds.height) < 0.065 }) {
            setZoom(1.5, device: device)
        }
    }

    private func setZoom(_ factor: CGFloat, device: AVCaptureDevice) {
        guard (try? device.lockForConfiguration()) != nil else { return }
        defer { device.unlockForConfiguration() }
        device.videoZoomFactor = min(max(factor, device.minAvailableVideoZoomFactor),
                                     min(4, device.maxAvailableVideoZoomFactor))
    }

    private func read(_ bytes: Data, id: Int64) -> Frame? {
        guard let source = CGImageSourceCreateWithData(bytes as CFData, nil),
              let metadata = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = metadata[kCGImagePropertyPixelWidth] as? NSNumber,
              let height = metadata[kCGImagePropertyPixelHeight] as? NSNumber else { return nil }
        let exif = (metadata[kCGImagePropertyOrientation] as? NSNumber)?.uint32Value ?? 1
        let orientation = CGImagePropertyOrientation(rawValue: exif) ?? .up
        let rotated = [.left, .right, .leftMirrored, .rightMirrored].contains(orientation)
        let size = CGSize(width: rotated ? height.doubleValue : width.doubleValue,
                          height: rotated ? width.doubleValue : height.doubleValue)
        let request = VNDetectBarcodesRequest()
        request.symbologies = types
        guard (try? VNImageRequestHandler(data: bytes, orientation: orientation, options: [:]).perform([request])) != nil else { return nil }
        let observations: [VNBarcodeObservation] = request.results ?? []
        var codes: [Code] = []
        for observation in observations {
            let value = payload.text(from: observation, displayed: observation.payloadStringValue)
            codes.append(Code(value: value, bounds: observation.boundingBox))
        }
        codes.sort { a, b in
            if a.bounds.midY == b.bounds.midY { return a.bounds.midX < b.bounds.midX }
            return a.bounds.midY > b.bounds.midY
        }
        return Frame(id: id, size: size, codes: codes)
    }
}

struct PhotoSeriesCamera: UIViewControllerRepresentable {
    let types: [VNBarcodeSymbology]
    let payload: ScanPayload
    let mark: ([String?]) -> [CodeMark]
    let unavailable: (String) -> Void
    let torchEnabled: Bool
    let torchUnavailable: () -> Void

    func makeUIViewController(context: Context) -> Controller { Controller(self) }
    func updateUIViewController(_ controller: Controller, context: Context) { controller.update(self) }
    static func dismantleUIViewController(_ controller: Controller, coordinator: Void) { controller.stop() }

    @MainActor
    final class Controller: UIViewController {
        var input: PhotoSeriesCamera
        private lazy var camera = PhotoSeriesCapture(types: input.types, payload: input.payload,
                                                    onFrame: { [weak self] in self?.draw($0) },
                                                    unavailable: { [weak self] in self?.input.unavailable($0) },
                                                    torchUnavailable: { [weak self] in self?.input.torchUnavailable() })
        private lazy var preview = AVCaptureVideoPreviewLayer(session: camera.session)
        private let overlays = CALayer()
        private var showing = false
        private var shownFrame: Int64 = 0

        init(_ input: PhotoSeriesCamera) { self.input = input; super.init(nibName: nil, bundle: nil) }
        required init?(coder: NSCoder) { return nil }

        func update(_ updated: PhotoSeriesCamera) {
            let change = input.torchEnabled != updated.torchEnabled
            input = updated
            if change { camera.updateTorch(updated.torchEnabled) }
        }

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            preview.videoGravity = .resizeAspect
            view.layer.addSublayer(preview)
            view.layer.addSublayer(overlays)
            view.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(focus(_:))))
            view.addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(zoom(_:))))
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            preview.frame = view.bounds
            overlays.frame = view.bounds
            orientPreview()
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            showing = true
            Task { [weak self] in
                let allowed = await AVCaptureDevice.requestAccess(for: .video)
                guard let self, showing else { return }
                if allowed {
                    camera.updateTorch(input.torchEnabled)
                    camera.start()
                }
                else { input.unavailable("Разрешите доступ к камере в настройках iPhone.") }
            }
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            stop()
        }

        func stop() {
            showing = false
            camera.stop()
        }

        @objc private func focus(_ tap: UITapGestureRecognizer) {
            camera.focus(at: preview.captureDevicePointConverted(fromLayerPoint: tap.location(in: view)))
        }

        @objc private func zoom(_ pinch: UIPinchGestureRecognizer) {
            guard pinch.state == .changed else { return }
            camera.zoom(by: pinch.scale)
            pinch.scale = 1
        }

        private func orientPreview() {
            if let connection = preview.connection, connection.isVideoRotationAngleSupported(90) {
                connection.videoRotationAngle = 90
            }
        }

        private func draw(_ frame: PhotoSeriesCapture.Frame) {
            guard showing, frame.id > shownFrame else { return }
            shownFrame = frame.id
            orientPreview()
            let marks = input.mark(frame.codes.map(\.value))
            let fitted = AVMakeRect(aspectRatio: frame.size, insideRect: overlays.bounds)
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            overlays.sublayers = zip(frame.codes, marks).map { code, mark in
                let r = code.bounds
                let rect = CGRect(x: fitted.minX + r.minX * fitted.width,
                                  y: fitted.minY + (1 - r.maxY) * fitted.height,
                                  width: r.width * fitted.width, height: r.height * fitted.height)
                let layer = CAShapeLayer()
                let color: UIColor = mark == .accepted ? .systemGreen : mark == .rejected ? .systemRed : .systemYellow
                layer.path = UIBezierPath(roundedRect: rect, cornerRadius: 3).cgPath
                layer.lineWidth = 3
                layer.strokeColor = color.cgColor
                layer.fillColor = color.withAlphaComponent(0.15).cgColor
                return layer
            }
            CATransaction.commit()
        }
    }
}
