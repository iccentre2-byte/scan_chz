import AVFoundation
import SwiftUI
import UIKit
import Vision
import VisionKit

enum CameraLight {
    static var rearCamera: AVCaptureDevice? {
        AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
    }

    static func set(_ enabled: Bool, on camera: AVCaptureDevice) -> Bool {
        let mode: AVCaptureDevice.TorchMode = enabled ? .on : .off
        guard camera.hasTorch, camera.isTorchModeSupported(mode) else { return false }
        guard camera.torchMode != mode else { return true }
        guard !enabled || camera.isTorchAvailable else { return false }
        do {
            try camera.lockForConfiguration()
            defer { camera.unlockForConfiguration() }
            camera.torchMode = mode
            return camera.torchMode == mode
        } catch { return false }
    }
}

enum ScanPayload {
    case marking, profile

    func text(from observation: VNBarcodeObservation, displayed: String?) -> String? {
        if let bytes = observation.payloadData, let raw = String(data: bytes, encoding: .utf8) {
            switch self {
            case .profile:
                if GS1.profileGTIN(raw) != nil { return raw }
            case .marking:
                if observation.symbology == .dataMatrix && GS1.unit(raw) != nil { return raw }
            }
        }
        return displayed
    }
}

struct CodeCamera: View {
    @Environment(\.scenePhase) private var phase
    let types: [VNBarcodeSymbology]
    let multiple: Bool
    var photoMode = false
    var payload = ScanPayload.marking
    var markRevision: String? = nil
    let mark: ([String?]) -> [CodeMark]
    let unavailable: (String) -> Void
    @State private var torchEnabled = false
    @State private var torchError = false

    var body: some View {
        Group {
            if photoMode {
                PhotoSeriesCamera(types: types, payload: payload, mark: mark, unavailable: unavailable, torchEnabled: torchEnabled,
                                  torchUnavailable: reportTorchUnavailable)
            } else {
                LiveCodeCamera(types: types, multiple: multiple, payload: payload, markRevision: markRevision,
                               mark: mark, unavailable: unavailable,
                               torchEnabled: torchEnabled, torchUnavailable: reportTorchUnavailable)
            }
        }
        .overlay(alignment: .topTrailing) {
            if CameraLight.rearCamera?.hasTorch == true {
                VStack(alignment: .trailing, spacing: 6) {
                    Button {
                        torchError = false
                        torchEnabled.toggle()
                    } label: {
                        Label("Фонарик", systemImage: torchEnabled ? "flashlight.on.fill" : "flashlight.off.fill")
                            .font(.callout.weight(.semibold))
                            .foregroundStyle(torchEnabled ? .yellow : .white)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 44)
                            .background(.black.opacity(0.72), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityValue(torchEnabled ? "Включён" : "Выключен")
                    if torchError {
                        Text("Камера не смогла включить фонарик.")
                            .font(.caption).foregroundStyle(.white)
                            .padding(8).background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 6))
                    }
                }.padding(10)
            }
        }
        .onChange(of: photoMode) { resetTorch() }
        .onChange(of: phase) { if phase != .active { resetTorch() } }
    }

    private func resetTorch() {
        torchEnabled = false
        torchError = false
    }

    private func reportTorchUnavailable() {
        guard torchEnabled else { return }
        torchEnabled = false
        torchError = true
    }
}

private struct LiveCodeCamera: UIViewControllerRepresentable {
    let types: [VNBarcodeSymbology]
    let multiple: Bool
    let payload: ScanPayload
    let markRevision: String?
    let mark: ([String?]) -> [CodeMark]
    let unavailable: (String) -> Void
    let torchEnabled: Bool
    let torchUnavailable: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIViewController(context: Context) -> Host {
        let host = Host()
        if DataScannerViewController.isSupported {
            let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: types)],
                                                   qualityLevel: .accurate, recognizesMultipleItems: multiple,
                                                   isHighFrameRateTrackingEnabled: true, isPinchToZoomEnabled: true,
                                                   isGuidanceEnabled: true, isHighlightingEnabled: false)
            scanner.delegate = context.coordinator
            host.scanner = scanner
        }
        host.coordinator = context.coordinator
        host.updateTorch(torchEnabled)
        return host
    }

    func updateUIViewController(_ host: Host, context: Context) {
        let coordinator = context.coordinator
        let needsRedraw = coordinator.parent.markRevision != markRevision
        coordinator.parent = self
        host.updateTorch(torchEnabled)
        if needsRedraw, let scanner = host.scanner {
            DispatchQueue.main.async { [weak coordinator, weak scanner] in
                guard let scanner, scanner.isScanning else { return }
                coordinator?.redraw(on: scanner)
            }
        }
    }

    static func dismantleUIViewController(_ host: Host, coordinator: Coordinator) { host.stop() }

    @MainActor
    final class Host: UIViewController {
        var scanner: DataScannerViewController?
        weak var coordinator: Coordinator?
        private let camera = CameraLight.rearCamera
        private var wantsTorch = false
        private var torchIsOn = false

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            guard let scanner else { return }
            addChild(scanner)
            scanner.view.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(scanner.view)
            NSLayoutConstraint.activate([
                scanner.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                scanner.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                scanner.view.topAnchor.constraint(equalTo: view.topAnchor),
                scanner.view.bottomAnchor.constraint(equalTo: view.bottomAnchor)
            ])
            scanner.didMove(toParent: self)
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            Task { [weak self] in
                let authorized = await AVCaptureDevice.requestAccess(for: .video)
                guard let self, self.view.window != nil else { return }
                guard let scanner = self.scanner else {
                    self.coordinator?.parent.unavailable("На этом iPhone сканер камеры недоступен.")
                    return
                }
                guard authorized, DataScannerViewController.isAvailable else {
                    self.coordinator?.parent.unavailable("Разрешите доступ к камере в настройках iPhone.")
                    return
                }
                do {
                    try scanner.startScanning()
                    if self.wantsTorch { self.applyTorch() }
                }
                catch { self.coordinator?.parent.unavailable("Не удалось открыть камеру.") }
            }
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            stop()
        }

        func updateTorch(_ enabled: Bool) {
            guard wantsTorch != enabled else { return }
            wantsTorch = enabled
            if scanner?.isScanning == true { applyTorch() }
        }

        private func applyTorch() {
            guard let camera, CameraLight.set(wantsTorch, on: camera) else {
                if wantsTorch {
                    wantsTorch = false
                    DispatchQueue.main.async { [weak self] in self?.coordinator?.parent.torchUnavailable() }
                }
                return
            }
            torchIsOn = wantsTorch
        }

        func stop() {
            wantsTorch = false
            if torchIsOn, let camera { _ = CameraLight.set(false, on: camera) }
            torchIsOn = false
            scanner?.stopScanning()
        }
    }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        var parent: LiveCodeCamera
        private var layers: [UUID: CAShapeLayer] = [:]
        private var lastItems: [RecognizedItem] = []

        init(_ parent: LiveCodeCamera) { self.parent = parent }

        func dataScanner(_ dataScanner: DataScannerViewController, didAdd addedItems: [RecognizedItem],
                         allItems: [RecognizedItem]) { draw(allItems, on: dataScanner) }

        func dataScanner(_ dataScanner: DataScannerViewController, didUpdate updatedItems: [RecognizedItem],
                         allItems: [RecognizedItem]) { draw(allItems, on: dataScanner) }

        func dataScanner(_ dataScanner: DataScannerViewController, didRemove removedItems: [RecognizedItem],
                         allItems: [RecognizedItem]) { draw(allItems, on: dataScanner) }

        func dataScanner(_ dataScanner: DataScannerViewController,
                         becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
            parent.unavailable("Камера временно недоступна. Откройте сканер ещё раз.")
        }

        func redraw(on scanner: DataScannerViewController) { draw(lastItems, on: scanner) }

        private func draw(_ items: [RecognizedItem], on scanner: DataScannerViewController) {
            lastItems = items
            let codes = items.compactMap { item -> RecognizedItem.Barcode? in
                if case .barcode(let code) = item { return code }
                return nil
            }.sorted {
                let a = $0.bounds.topLeft
                let b = $1.bounds.topLeft
                return a.y == b.y ? a.x < b.x : a.y < b.y
            }
            let marks = parent.mark(codes.map { code in
                parent.payload.text(from: code.observation, displayed: code.payloadStringValue)
            })
            let current = Set(codes.map(\.id))
            for id in Array(layers.keys) where !current.contains(id) {
                layers.removeValue(forKey: id)?.removeFromSuperlayer()
            }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            for (code, mark) in zip(codes, marks) {
                let layer: CAShapeLayer
                if let existing = layers[code.id] {
                    layer = existing
                } else {
                    layer = CAShapeLayer()
                    layer.lineWidth = 3
                    layer.lineJoin = .round
                    scanner.overlayContainerView.layer.addSublayer(layer)
                    layers[code.id] = layer
                }
                let path = UIBezierPath()
                path.move(to: code.bounds.topLeft)
                path.addLine(to: code.bounds.topRight)
                path.addLine(to: code.bounds.bottomRight)
                path.addLine(to: code.bounds.bottomLeft)
                path.close()
                let color: UIColor
                switch mark {
                case .waiting: color = .systemYellow
                case .accepted: color = .systemGreen
                case .rejected: color = .systemRed
                }
                layer.path = path.cgPath
                layer.strokeColor = color.cgColor
                layer.fillColor = color.withAlphaComponent(0.15).cgColor
            }
            CATransaction.commit()
        }
    }
}

struct QRInput: View {
    @Environment(\.dismiss) private var dismiss
    let title: String
    let types: [VNBarcodeSymbology]
    var forProfile = false
    let accept: (String) throws -> Void
    @State private var delivered = false
    @State private var message: String?
    @State private var photoMode = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if forProfile {
                    Picker("Камера", selection: $photoMode) {
                        Text("Видео").tag(false)
                        Text("Снимки").tag(true)
                    }
                    .pickerStyle(.segmented)
                    .padding(10)
                    .onChange(of: photoMode) { message = nil }
                }
                CodeCamera(types: types, multiple: false, photoMode: photoMode,
                           payload: forProfile ? .profile : .marking, mark: scan, unavailable: { message = $0 })
            }
                .onAppear {
                    if forProfile && !DataScannerViewController.isSupported { photoMode = true }
                }
                .overlay(alignment: .bottom) {
                    if let message {
                        Text(message).padding().frame(maxWidth: .infinity)
                            .foregroundStyle(.white).background(.black.opacity(0.83))
                    }
                }
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
    }

    private func scan(_ values: [String?]) -> [CodeMark] {
        guard !delivered else { return values.map { _ in .waiting } }
        var marks = values.map { $0 == nil ? CodeMark.waiting : CodeMark.rejected }
        for (index, value) in values.enumerated() {
            guard let value else { continue }
            do {
                try accept(value)
                delivered = true
                marks[index] = .accepted
                dismiss()
                break
            } catch {
                if message != error.localizedDescription { message = error.localizedDescription }
            }
        }
        return marks
    }
}

@MainActor
final class ScanFeedback: NSObject, ObservableObject, AVAudioPlayerDelegate {
    enum Phrase: String {
        case opened, assembled, closed, testMode

        var message: String {
            switch self {
            case .opened: return "Набор открыт"
            case .assembled: return "Набор собран"
            case .closed: return "Набор закрыт"
            case .testMode: return "Внимание, тестовый режим"
            }
        }

        var maleClip: URL? {
            Bundle.main.url(forResource: "ru-male-\(rawValue)", withExtension: "wav", subdirectory: "VoicePrompts")
        }
    }

    private let speech = AVSpeechSynthesizer()
    private var beepPlayer: AVAudioPlayer?
    private var voicePlayer: AVAudioPlayer?
    private var voiceQueue: [URL] = []
    private var pendingBeeps = 0
    private static let beep: Data = {
        let rate = 16_000
        let soundSamples = 800
        let totalSamples = 1_440
        var wave = Data("RIFF".utf8)
        func append<T: FixedWidthInteger>(_ value: T) {
            var little = value.littleEndian
            withUnsafeBytes(of: &little) { wave.append(contentsOf: $0) }
        }
        append(UInt32(36 + 2 * totalSamples))
        wave.append(contentsOf: "WAVEfmt ".utf8)
        append(UInt32(16))
        append(UInt16(1))
        append(UInt16(1))
        append(UInt32(rate))
        append(UInt32(2 * rate))
        append(UInt16(2))
        append(UInt16(16))
        wave.append(contentsOf: "data".utf8)
        append(UInt32(2 * totalSamples))
        let phaseStep: Double = 2 * Double.pi * 1_350 / Double(rate)
        for sample in 0..<totalSamples {
            let edgeSamples = max(0, min(80, min(sample, soundSamples - sample)))
            let envelope = Double(edgeSamples) / 80.0
            let sinusoid = sin(phaseStep * Double(sample))
            let sampleValue = 9_000.0 * envelope * sinusoid
            append(Int16(sampleValue))
        }
        return wave
    }()

    private static func russianVoice(_ gender: AVSpeechSynthesisVoiceGender) -> AVSpeechSynthesisVoice? {
        AVSpeechSynthesisVoice.speechVoices().first {
            $0.gender == gender && $0.language.lowercased().hasPrefix("ru-")
        }
    }

    static var hasFemaleVoice: Bool { russianVoice(.female) != nil }

    func preview(gender: String) {
        speech.stopSpeaking(at: .immediate)
        voicePlayer?.stop()
        voicePlayer = nil
        voiceQueue.removeAll()
        say(.opened, gender: gender)
    }

    func say(_ phrase: Phrase, gender: String) {
        if gender != "female", let clip = phrase.maleClip {
            voiceQueue.append(clip)
            if voicePlayer == nil { playNextVoice() }
            return
        }
        guard let voice = Self.russianVoice(gender == "female" ? .female : .male) ??
            (phrase == .testMode ? AVSpeechSynthesisVoice(language: "ru-RU") : nil) else { return }
        let line = AVSpeechUtterance(string: phrase.message)
        line.voice = voice
        speech.speak(line)
    }

    private func playNextVoice() {
        voicePlayer = nil
        while !voiceQueue.isEmpty {
            guard let audio = try? AVAudioPlayer(contentsOf: voiceQueue.removeFirst()) else { continue }
            audio.delegate = self
            if audio.play() { voicePlayer = audio; return }
        }
    }

    func acceptedPacks(_ count: Int) {
        guard count > 0 else { return }
        pendingBeeps += count
        if beepPlayer == nil { playPending() }
    }

    private func playPending() {
        beepPlayer = nil
        guard pendingBeeps > 0, let tone = try? AVAudioPlayer(data: Self.beep) else { return }
        tone.numberOfLoops = pendingBeeps - 1
        pendingBeeps = 0
        tone.delegate = self
        beepPlayer = tone
        if !tone.play() { beepPlayer = nil }
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            if player === beepPlayer { playPending() }
            if player === voicePlayer { playNextVoice() }
        }
    }
}

struct SetCaptureView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @EnvironmentObject private var store: SetStore
    @AppStorage("voiceFeedback") private var voiceEnabled = true
    @AppStorage("voiceGender") private var voiceGender = "male"
    @AppStorage("packBeeps") private var packBeeps = true
    @StateObject private var feedback = ScanFeedback()
    private let onSwitch: (Profile) -> Void
    @State private var profile: Profile
    @State private var collection: SetCollection
    @State private var sessionID: UUID?
    @State private var used: Set<String> = []
    @State private var live = true
    @State private var photoMode = false
    @State private var lostMode: Bool?
    @State private var confirmation: String?
    @State private var message: String?
    @State private var cameraUnavailable = false
    @State private var commitFailed = false
    @State private var completed = false
    @State private var checkedFirstBox = false
    @State private var profilePrompt: BoxProfilePrompt?
    @State private var lastRejected: Set<String> = []
    @State private var redFlash = false
    @State private var rejectionID = 0

    private struct BoxProfilePrompt { let candidates: [Profile]; let codes: [String?] }

    init(profile: Profile, onSwitch: @escaping (Profile) -> Void) {
        self.onSwitch = onSwitch
        _profile = State(initialValue: profile)
        _collection = State(initialValue: SetCollection(template: profile.template))
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Toggle(live ? "Рабочий режим · \(profile.environmentLabel)" : "Тестовый режим · без записи",
                       isOn: Binding(get: { live }, set: changeMode))
                    .tint(.teal).padding()
                Picker("Камера", selection: $photoMode) {
                    Text("Видео").tag(false)
                    Text("Серия снимков").tag(true)
                }.pickerStyle(.segmented).padding(.horizontal).padding(.bottom, 8)
                .onChange(of: photoMode) { cameraUnavailable = false; message = nil }
                CodeCamera(types: [.dataMatrix], multiple: true, photoMode: photoMode, mark: process, unavailable: cameraError)
                .confirmationDialog("Сменить профиль по коду коробки?", isPresented: Binding(
                    get: { profilePrompt != nil }, set: { if !$0 { profilePrompt = nil } }
                ), titleVisibility: .visible, presenting: profilePrompt) { prompt in
                    ForEach(prompt.candidates.indices, id: \.self) { index in
                        let candidate = prompt.candidates[index]
                        Button(prompt.candidates.count == 1 ? "Да, сменить профиль" : "Да, \(candidate.title) · \(candidate.inn)") {
                            switchProfile(candidate, codes: prompt.codes)
                        }
                    }
                    Button("Нет, оставить профиль", role: .cancel) { profilePrompt = nil }
                } message: { prompt in
                    Text(prompt.candidates.count == 1 ? "Подходит «\(prompt.candidates[0].title)», ИНН \(prompt.candidates[0].inn)." : "Выберите профиль для считанной коробки.")
                }
                .overlay(alignment: .bottom) {
                    Text("\(collection.children.count)/\(profile.template.total)")
                        .font(.system(size: 76, weight: .heavy, design: .rounded))
                        .monospacedDigit().foregroundStyle(.white)
                        .shadow(color: .black, radius: 8)
                        .accessibilityLabel("Считано \(collection.children.count) из \(profile.template.total)")
                        .allowsHitTesting(false).padding()
                }
                VStack(alignment: .leading, spacing: 8) {
                    Text(message ?? guidance).font(.callout.weight(.semibold))
                    HStack {
                        Button("Сбросить набор", role: .destructive) { confirmation = "reset" }
                            .disabled(collection.box == nil && !collection.conflict)
                        Spacer()
                        if !live || commitFailed {
                            Button(live ? "Сохранить" : "Завершить тест") { finish() }
                                .buttonStyle(.borderedProminent)
                                .disabled(!collection.complete || cameraUnavailable)
                        }
                    }
                }
                .padding().frame(maxWidth: .infinity, alignment: .leading)
                .foregroundStyle(.black)
                .background(indicatorColor)
            }
            .navigationTitle(profile.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Закрыть") {
                        if collection.box != nil || collection.conflict { confirmation = "close" } else { dismiss() }
                    }
                }
            }
            .confirmationDialog("Сбросить текущий набор?", isPresented: Binding(
                get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }
            ), titleVisibility: .visible, presenting: confirmation) { action in
                Button("Сбросить набор", role: .destructive) {
                    let nextMode = lostMode
                    confirmation = nil
                    reset()
                    if action == "close" { dismiss() }
                    if action == "mode", let nextMode { setMode(nextMode) }
                }
                Button("Продолжить сборку", role: .cancel) { confirmation = nil }
            } message: { _ in
                Text("Пачки текущего набора будут сброшены. Готовые наборы останутся в очереди.")
            }
        }
        .task {
            if live && sessionID == nil { setMode(true) }
        }
        .onDisappear { store.setCatalogDraft(box: nil) }
        .task(id: canAutoSave) {
            guard canAutoSave else { return }
            try? await Task.sleep(nanoseconds: 450_000_000)
            guard !Task.isCancelled, canAutoSave else { return }
            finish()
        }
        .task(id: rejectionID) {
            guard redFlash else { return }
            try? await Task.sleep(for: .milliseconds(450))
            if !Task.isCancelled { redFlash = false }
        }
    }

    private var canAutoSave: Bool {
        live && collection.complete && !commitFailed && !cameraUnavailable && confirmation == nil &&
            profilePrompt == nil && phase == .active
    }

    private var indicatorColor: Color {
        if collection.conflict || redFlash { return Color(red: 1, green: 0.38, blue: 0.38) }
        if completed || collection.complete { return .green }
        return collection.box == nil ? Color(white: 0.90) : .yellow
    }

    private var guidance: String {
        if collection.conflict { return "В кадре две коробки. Оставьте одну и сбросьте текущий набор." }
        if collection.complete { return live ? "Набор собран. Сохраняю…" : "Состав совпадает. Можно завершить тест." }
        if completed { return live ? "Набор в очереди. Покажите следующую коробку." : "Тест завершён. Покажите следующую коробку." }
        return collection.box == nil ? "Покажите Data Matrix коробки и пачек." : "Коробка считана. Добавьте оставшиеся пачки."
    }

    private func changeMode(_ enabled: Bool) {
        if collection.box != nil || collection.conflict {
            lostMode = enabled
            confirmation = "mode"
        } else {
            reset()
            setMode(enabled)
        }
    }

    private func setMode(_ enabled: Bool) {
        do {
            sessionID = enabled ? try store.beginSession(profile) : nil
            live = enabled
            used = enabled ? store.usedCodes(in: profile.environment) : []
            checkedFirstBox = false
            if !enabled { feedback.say(.testMode, gender: voiceGender) }
        } catch { message = error.localizedDescription }
    }

    private func process(_ codes: [String?]) -> [CodeMark] {
        guard confirmation == nil && profilePrompt == nil && !cameraUnavailable && phase == .active && (!live || sessionID != nil) else {
            return codes.map { _ in .waiting }
        }
        if !checkedFirstBox && collection.box == nil {
            let candidates = FirstBoxProfile.matching(codes, current: profile, profiles: store.profiles.map(\.value))
            if !candidates.isEmpty {
                checkedFirstBox = true
                profilePrompt = BoxProfilePrompt(candidates: candidates, codes: codes)
                return codes.map { _ in .waiting }
            }
        }
        var next = collection
        let marks = next.observe(codes, used: used)
        let rejected = Set(zip(codes, marks).compactMap { raw, mark in
            mark == .rejected ? raw.flatMap(GS1.unit) : nil
        })
        if !rejected.isSubset(of: lastRejected) { redFlash = true; rejectionID += 1 }
        lastRejected = rejected
        if next.box != collection.box || next.children != collection.children || next.conflict != collection.conflict {
            if !next.conflict && next.box != nil && collection.box == nil {
                checkedFirstBox = true
                say(.opened)
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                completed = false
            }
            if packBeeps { feedback.acceptedPacks(next.children.count - collection.children.count) }
            if !live && !collection.complete && next.complete { say(.assembled) }
            collection = next
            if live { store.setCatalogDraft(box: next.box, children: next.children, profile: profile) }
        }
        return marks
    }

    private func finish() {
        guard collection.complete, let box = collection.box, phase == .active else { return }
        do {
            if live {
                guard let sessionID else { throw SetError("Сначала начните рабочую сессию.") }
                try store.enqueue(collection, profile: profile, sessionID: sessionID)
            }
            used.insert(box)
            used.formUnion(collection.children)
            reset()
            completed = true
            if live { say(.closed) }
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        } catch {
            commitFailed = true
            message = error.localizedDescription
        }
    }

    private func reset() {
        store.setCatalogDraft(box: nil)
        collection = SetCollection(template: profile.template)
        commitFailed = false
        completed = false
        if !cameraUnavailable { message = nil }
    }

    private func switchProfile(_ next: Profile, codes: [String?]) {
        profilePrompt = nil
        do {
            if let sessionID { try store.changeSession(sessionID, profile: next) }
            profile = next
            used = live ? store.usedCodes(in: next.environment) : []
            reset()
            onSwitch(next)
            _ = process(codes)
        } catch { message = error.localizedDescription }
    }

    private func cameraError(_ message: String) {
        cameraUnavailable = true
        self.message = message
    }

    private func say(_ phrase: ScanFeedback.Phrase) {
        if voiceEnabled { feedback.say(phrase, gender: voiceGender) }
    }
}
