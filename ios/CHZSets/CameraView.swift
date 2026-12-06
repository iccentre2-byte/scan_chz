import AVFoundation
import SwiftUI
import UIKit
import Vision
import VisionKit

struct CodeCamera: UIViewControllerRepresentable {
    let types: [VNBarcodeSymbology]
    let multiple: Bool
    let mark: ([String?]) -> [CodeMark]
    let unavailable: (String) -> Void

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
        return host
    }

    func updateUIViewController(_ host: Host, context: Context) { context.coordinator.parent = self }

    static func dismantleUIViewController(_ host: Host, coordinator: Coordinator) { host.scanner?.stopScanning() }

    @MainActor
    final class Host: UIViewController {
        var scanner: DataScannerViewController?
        weak var coordinator: Coordinator?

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
                do { try scanner.startScanning() }
                catch { self.coordinator?.parent.unavailable("Не удалось открыть камеру.") }
            }
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            scanner?.stopScanning()
        }
    }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        var parent: CodeCamera
        private var layers: [UUID: CAShapeLayer] = [:]

        init(_ parent: CodeCamera) { self.parent = parent }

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

        private func draw(_ items: [RecognizedItem], on scanner: DataScannerViewController) {
            let codes = items.compactMap { item -> RecognizedItem.Barcode? in
                if case .barcode(let code) = item { return code }
                return nil
            }.sorted {
                let a = $0.bounds.topLeft
                let b = $1.bounds.topLeft
                return a.y == b.y ? a.x < b.x : a.y < b.y
            }
            let marks = parent.mark(codes.map { code in
                if #available(iOS 17.0, *), code.observation.symbology == .dataMatrix,
                   let raw = code.observation.payloadData, let text = String(data: raw, encoding: .utf8),
                   GS1.unit(text) != nil { return text }
                return code.payloadStringValue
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
    let accept: (String) throws -> Void
    @State private var delivered = false
    @State private var message: String?

    var body: some View {
        NavigationStack {
            CodeCamera(types: types, multiple: false, mark: scan, unavailable: { message = $0 })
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
        guard !delivered, let value = values.compactMap({ $0 }).first else { return values.map { _ in .waiting } }
        do {
            try accept(value)
            delivered = true
            dismiss()
            return values.map { _ in .accepted }
        } catch {
            if message != error.localizedDescription { message = error.localizedDescription }
            return values.map { _ in .rejected }
        }
    }
}

@MainActor
final class ScanFeedback: NSObject, ObservableObject, AVAudioPlayerDelegate {
    private let speech = AVSpeechSynthesizer()
    private var player: AVAudioPlayer?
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

    func say(_ message: String, gender: String) {
        let wanted: AVSpeechSynthesisVoiceGender = gender == "female" ? .female : .male
        let voices = AVSpeechSynthesisVoice.speechVoices().filter { $0.language == "ru-RU" }
        guard let voice = voices.first(where: { $0.gender == wanted }) ?? AVSpeechSynthesisVoice(language: "ru-RU") else { return }
        if speech.isSpeaking { speech.stopSpeaking(at: .immediate) }
        let line = AVSpeechUtterance(string: message)
        line.voice = voice
        speech.speak(line)
    }

    func acceptedPacks(_ count: Int) {
        guard count > 0 else { return }
        pendingBeeps += count
        if player == nil { playPending() }
    }

    private func playPending() {
        player = nil
        guard pendingBeeps > 0, let tone = try? AVAudioPlayer(data: Self.beep) else { return }
        tone.numberOfLoops = pendingBeeps - 1
        pendingBeeps = 0
        tone.delegate = self
        player = tone
        if !tone.play() { player = nil }
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in self?.playPending() }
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
    @State private var live = false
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
                Group {
                    if photoMode {
                        PhotoSeriesCamera(mark: process, unavailable: cameraError)
                    } else {
                        CodeCamera(types: [.dataMatrix], multiple: true, mark: process, unavailable: cameraError)
                    }
                }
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
        } catch { message = error.localizedDescription }
    }

    private func process(_ codes: [String?]) -> [CodeMark] {
        guard confirmation == nil && profilePrompt == nil && !cameraUnavailable && phase == .active else {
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
                say("Набор открыт")
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                completed = false
            }
            if packBeeps { feedback.acceptedPacks(next.children.count - collection.children.count) }
            if !live && !collection.complete && next.complete { say("Набор собран") }
            collection = next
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
            if live { say("Набор закрыт") }
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        } catch {
            commitFailed = true
            message = error.localizedDescription
        }
    }

    private func reset() {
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

    private func say(_ text: String) {
        if voiceEnabled { feedback.say(text, gender: voiceGender) }
    }
}
