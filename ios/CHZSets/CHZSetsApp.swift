import SwiftUI
import UniformTypeIdentifiers

@main
struct CHZSetsApp: App {
    @StateObject private var store = SetStore()

    var body: some Scene {
        WindowGroup {
            TabView {
                ProfilesView()
                    .tabItem { Label("Профили", systemImage: "square.stack") }
                QueueView()
                    .tabItem { Label("Очередь", systemImage: "tray.full") }
                HelperView()
                    .tabItem { Label("Помощник", systemImage: "desktopcomputer") }
            }
            .tint(.teal)
            .environmentObject(store)
        }
    }
}

struct ScanDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    var data: Data

    init(_ data: Data) { self.data = data }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw SetError("Файл недоступен.") }
        self.data = data
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

private struct ProfilesView: View {
    @EnvironmentObject private var store: SetStore
    @State private var editing: SavedProfile?
    @State private var scanning: SavedProfile?
    @State private var removing: SavedProfile?
    @State private var imports = false
    @State private var exports = false
    @State private var document: ScanDocument?
    @State private var notice: String?

    var body: some View {
        NavigationStack {
            List {
                if let issue = store.storageIssue {
                    Section { Text(issue).foregroundStyle(.red) }
                }
                if store.profiles.isEmpty {
                    Section {
                        Button("Создать профиль") { editing = SavedProfile(value: Profile()) }
                        Button("Импортировать профили с ТСД") { imports = true }
                    } footer: {
                        Text("Для сборки нужны ИНН, GTIN коробки и состав пачек.")
                    }
                }
                ForEach(store.profiles) { profile in
                    Button { start(profile) } label: {
                        VStack(alignment: .leading, spacing: 5) {
                            Text(profile.value.title.isEmpty ? "Профиль без имени" : profile.value.title)
                                .font(.headline).foregroundStyle(.primary)
                            Text("ИНН \(profile.value.inn) · \(profile.value.environmentLabel)")
                            Text("Состав · \(profile.value.template.total) пач.")
                        }
                        .font(.subheadline).foregroundStyle(.secondary)
                        .padding(.vertical, 4)
                    }
                    .swipeActions {
                        Button("Удалить", role: .destructive) { removing = profile }
                        Button("Изменить") { editing = profile }.tint(.teal)
                    }
                    .contextMenu {
                        Button("Изменить профиль") { editing = profile }
                        Button("Удалить профиль", role: .destructive) { removing = profile }
                    }
                }
            }
            .navigationTitle("ЧЗ: Наборы")
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Menu {
                        Button("Новый профиль", systemImage: "plus") { editing = SavedProfile(value: Profile()) }
                        Button("Импорт профилей", systemImage: "square.and.arrow.down") { imports = true }
                        Button("Экспорт профилей", systemImage: "square.and.arrow.up") { export() }
                            .disabled(store.profiles.isEmpty)
                    } label: { Label("Действия", systemImage: "ellipsis.circle") }
                }
            }
            .sheet(item: $editing) { ProfileEditor(profile: $0) }
            .fullScreenCover(item: $scanning) { SetCaptureView(profile: $0.value) }
            .fileImporter(isPresented: $imports, allowedContentTypes: [.json]) { result in
                do {
                    let count = try store.importProfiles(at: result.get())
                    notice = "Добавлено профилей: \(count)"
                } catch { notice = error.localizedDescription }
            }
            .fileExporter(isPresented: $exports, document: document, contentType: .json,
                          defaultFilename: "chz-profiles-backup") {
                if case .failure(let error) = $0 { notice = error.localizedDescription }
            }
            .confirmationDialog("Удалить профиль?", isPresented: Binding(
                get: { removing != nil }, set: { if !$0 { removing = nil } }
            ), titleVisibility: .visible, presenting: removing) { profile in
                Button("Удалить \(profile.value.title)", role: .destructive) {
                    do { try store.remove(profile) }
                    catch { notice = error.localizedDescription }
                    removing = nil
                }
            } message: { _ in Text("Готовые наборы останутся в очереди.") }
            .chzNotice($notice)
        }
    }

    private func start(_ profile: SavedProfile) {
        do {
            if let issue = store.storageIssue { throw SetError(issue) }
            try profile.value.validate()
            scanning = profile
        } catch { notice = error.localizedDescription }
    }

    private func export() {
        do {
            document = ScanDocument(try store.exportProfiles())
            exports = true
        } catch { notice = error.localizedDescription }
    }
}

private struct QueueView: View {
    @EnvironmentObject private var store: SetStore
    @State private var notice: String?
    @State private var showArchive = false
    @State private var bulkRunning = false

    private var visible: [QueueEntry] {
        store.queue.filter { (["VERIFIED", "CANCELLED_LOCAL"].contains($0.status)) == showArchive }
    }

    var body: some View {
        NavigationStack {
            List {
                Picker("Список", selection: $showArchive) {
                    Text("Текущие").tag(false)
                    Text("Архив").tag(true)
                }.pickerStyle(.segmented)
                if !showArchive {
                    Button("Передать готовые на ПК") { transferReady() }
                        .disabled(bulkRunning || store.activeRequest != nil || store.helper == nil ||
                                  !store.queue.contains { $0.status == "LOCAL_READY" && !$0.attempted })
                }
                if visible.isEmpty { Text("В этом списке пока нет наборов.").foregroundStyle(.secondary) }
                ForEach(visible) { entry in
                    VStack(alignment: .leading, spacing: 5) {
                        Text(entry.profileTitle).font(.headline)
                        Text(entry.statusLabel).font(.subheadline)
                        Text("Набор …\(entry.job.setCode.suffix(8)) · \(entry.job.children.count) пач.")
                            .font(.caption).foregroundStyle(.secondary)
                        if let id = entry.documentID { Text("Документ \(id)").font(.caption).textSelection(.enabled) }
                        if !entry.detail.isEmpty { Text(entry.detail).font(.caption).foregroundStyle(.secondary) }
                        if !showArchive {
                            Button(entry.status == "LOCAL_READY" && !entry.attempted ? "Передать на ПК" : "Обновить статус") {
                                Task {
                                    do { try await store.sync(entry.id) }
                                    catch { notice = error.localizedDescription }
                                }
                            }
                            .disabled(bulkRunning || store.activeRequest != nil)
                            .buttonStyle(.bordered)
                        }
                    }
                    .padding(.vertical, 5)
                }
            }
            .navigationTitle("Очередь")
            .chzNotice($notice)
        }
    }

    private func transferReady() {
        bulkRunning = true
        let pending = store.queue.filter { $0.status == "LOCAL_READY" && !$0.attempted }.reversed()
        Task {
            defer { bulkRunning = false }
            for entry in pending {
                do { try await store.sync(entry.id) }
                catch {
                    notice = error.localizedDescription
                    return
                }
            }
        }
    }
}

private struct HelperView: View {
    @EnvironmentObject private var store: SetStore
    @AppStorage("voiceFeedback") private var voice = true
    @State private var scanning = false
    @State private var notice: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Помощник ПК") {
                    if let helper = store.helper {
                        LabeledContent("Адрес", value: helper.url.absoluteString)
                    } else { Text("Подключение ещё не настроено.").foregroundStyle(.secondary) }
                    Button("Считать QR подключения") { scanning = true }.disabled(store.activeRequest != nil)
                }
                Section("Сканирование") {
                    Toggle("Голосовые подсказки", isOn: $voice)
                }
            }
            .navigationTitle("Помощник")
            .sheet(isPresented: $scanning) {
                QRInput(title: "QR помощника", types: [.qr]) { value in
                    _ = try HelperConfig.readQR(value)
                    Task {
                        do { try await store.pair(value); notice = "Помощник подключён." }
                        catch { notice = error.localizedDescription }
                    }
                }
            }
            .chzNotice($notice)
        }
    }
}

extension View {
    func chzNotice(_ message: Binding<String?>) -> some View {
        alert("ЧЗ: Наборы", isPresented: Binding(
            get: { message.wrappedValue != nil }, set: { if !$0 { message.wrappedValue = nil } }
        )) {
            Button("OK", role: .cancel) { message.wrappedValue = nil }
        } message: { Text(message.wrappedValue ?? "") }
    }
}
