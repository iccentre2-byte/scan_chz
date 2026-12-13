import SwiftUI
import UniformTypeIdentifiers

@main
struct CHZSetsApp: App {
    @StateObject private var store = SetStore()
    @Environment(\.scenePhase) private var phase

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
            .task(id: phase) {
                guard phase == .active else { return }
                await store.restoreSharedCatalog()
                while !Task.isCancelled {
                    await store.publishCatalog()
                    await store.refreshSharedCatalog()
                    try? await Task.sleep(for: .seconds(10))
                }
            }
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
    @AppStorage("selectedProfileId") private var selectedID = ""
    @State private var editing: SavedProfile?
    @State private var scanning: SavedProfile?
    @State private var removing: SavedProfile?
    @State private var imports = false
    @State private var exports = false
    @State private var networkProfiles = false
    @State private var document: ScanDocument?
    @State private var notice: String?
    private let installedVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    @State private var checkedAtLaunch = false
    @State private var checkingUpdate = false
    @State private var newestVersion: IOSReleaseVersion?
    @State private var updateStatus: String?

    private var selected: SavedProfile? {
        store.profiles.first { $0.id.uuidString == selectedID } ?? store.profiles.first
    }

    var body: some View {
        NavigationStack {
            List {
                if let issue = store.storageIssue {
                    Section { Text(issue).foregroundStyle(.red) }
                }
                if store.profiles.isEmpty {
                    Text("Создайте или импортируйте профиль с ИНН, GTIN коробки и составом пачек.")
                        .foregroundStyle(.secondary)
                }
                ForEach(store.profiles) { profile in
                    Button { selectedID = profile.id.uuidString } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 5) {
                                Text(profile.value.title.isEmpty ? "Профиль без имени" : profile.value.title)
                                    .font(.headline).foregroundStyle(.primary)
                                Text("ИНН \(profile.value.inn) · \(profile.value.environmentLabel)")
                                Text("Состав · \(profile.value.template.total) пач.")
                            }
                            .font(.subheadline).foregroundStyle(.secondary)
                            Spacer()
                            if profile.id == selected?.id { Image(systemName: "checkmark.circle.fill") }
                        }
                        .padding(.vertical, 4)
                    }
                    .accessibilityAddTraits(profile.id == selected?.id ? .isSelected : [])
                }
                Section {
                    if let selected {
                        Button("Начать работу", systemImage: "viewfinder") { start(selected) }
                            .disabled(store.storageIssue != nil)
                    }
                    Menu {
                        if let selected {
                            Button("Настроить выбранный профиль", systemImage: "pencil") { editing = selected }
                            Button("Копировать выбранный профиль", systemImage: "plus.square.on.square") {
                                editing = store.duplicateDraft(selected)
                            }
                            Button(role: .destructive) { removing = selected } label: {
                                Label("Удалить выбранный профиль", systemImage: "trash")
                            }
                        }
                        Button("Новый профиль", systemImage: "plus") { editing = SavedProfile(value: Profile()) }
                        Button("Импорт профилей", systemImage: "square.and.arrow.down") { imports = true }
                        Button("Экспорт профилей", systemImage: "square.and.arrow.up") { export() }
                            .disabled(store.profiles.isEmpty)
                        Button("Сетевые копии профилей", systemImage: "icloud") { networkProfiles = true }
                    } label: { Label("Управление профилями", systemImage: "ellipsis.circle") }
                    .disabled(store.storageIssue != nil)
                }
                updateSection
            }
            .navigationTitle("ЧЗ: Наборы")
            .task {
                guard !checkedAtLaunch else { return }
                checkedAtLaunch = true
                await checkUpdate(showStatus: false)
            }
            .sheet(item: $editing) { ProfileEditor(profile: $0) }
            .sheet(isPresented: $networkProfiles) { NetworkProfilesView(selectedID: selected?.id) }
            .fullScreenCover(item: $scanning) { saved in
                SetCaptureView(profile: saved.value) { profile in
                    if let match = store.profiles.first(where: { $0.value == profile }) {
                        selectedID = match.id.uuidString
                    }
                }
            }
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
            document = ScanDocument(try store.exportProfiles(selectedID: selected?.id))
            exports = true
        } catch { notice = error.localizedDescription }
    }
    private var updateSection: some View {
        Section("Обновление") {
            if !installedVersion.isEmpty { LabeledContent("Версия приложения", value: installedVersion) }
            Button("Проверить обновление на GitHub", systemImage: "arrow.clockwise") {
                Task { await checkUpdate(showStatus: true) }
            }
            .disabled(checkingUpdate)
            if checkingUpdate { ProgressView("Проверяю…") }
            if let newest = newestVersion {
                Link(destination: newest.releaseURL) {
                    Label("Открыть версию \(newest) на GitHub", systemImage: "arrow.down.circle")
                }
                Text("Обновление устанавливается через Xcode на Mac.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if let updateStatus { Text(updateStatus).font(.footnote).foregroundStyle(.secondary) }
        }
    }

    @MainActor private func checkUpdate(showStatus: Bool) async {
        guard !checkingUpdate, let installed = IOSReleaseVersion(installedVersion) else { return }
        checkingUpdate = true
        updateStatus = nil
        defer { checkingUpdate = false }
        do {
            let version = try await IOSReleaseCheck.fetch()
            newestVersion = version > installed ? version : nil
            if showStatus && newestVersion == nil { updateStatus = "Установлена актуальная версия." }
        } catch {
            if showStatus { updateStatus = "Не удалось проверить обновление. Проверьте интернет и повторите." }
        }
    }
}

private struct QueueView: View {
    private enum Scope: String, CaseIterable, Identifiable {
        case current = "Текущая", all = "Все", history = "История"
        var id: Self { self }
    }
    private enum HistorySelection: Equatable { case session(UUID), legacy }

    @EnvironmentObject private var store: SetStore
    @State private var notice: String?
    @State private var scope = Scope.all
    @State private var selectedSession: HistorySelection?
    @State private var showArchive = false
    @State private var bulkRunning = false
    @State private var removing = false
    @State private var scanningHelper = false
    @State private var pairingEntries: [String] = []
    @State private var pairingUpload = false
    @State private var transferStatus: String?
    @State private var showingCatalog = false

    private var scoped: [QueueEntry] {
        switch scope {
        case .all: return store.queue
        case .current:
            guard let recent = store.sessions.first else { return [] }
            return store.queue.filter { $0.sessionID == recent.id }
        case .history:
            switch selectedSession {
            case .session(let id): return store.queue.filter { $0.sessionID == id }
            case .legacy: return store.queue.filter { $0.sessionID == nil }
            case nil: return []
            }
        }
    }

    private var visible: [QueueEntry] {
        scoped.filter { $0.archived == showArchive }
    }

    private var ready: [QueueEntry] { visible.filter { $0.status == "LOCAL_READY" } }

    private var transferBlocked: Bool {
        bulkRunning || store.activeRequest != nil || store.storageIssue != nil
    }

    var body: some View {
        NavigationStack {
            List {
                Button("Общие наборы и поиск пачек", systemImage: "magnifyingglass") { showingCatalog = true }
                Picker("Сессия", selection: $scope) {
                    ForEach(Scope.allCases) { Text($0.rawValue).tag($0) }
                }.pickerStyle(.segmented)
                if scope == .history && selectedSession == nil {
                    let counts = Dictionary(grouping: store.queue, by: \.sessionID).mapValues(\.count)
                    ForEach(store.sessions) { session in
                        Button { selectedSession = .session(session.id) } label: {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(session.profile.title).font(.headline)
                                Text(session.started.formatted(date: .abbreviated, time: .shortened) + " · Наборов: \(counts[session.id, default: 0])")
                                    .font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                    if let count = counts[nil], count > 0 {
                        Button("Ранее собранные · \(count)") { selectedSession = .legacy }
                    }
                    if store.sessions.isEmpty && counts[nil] == nil { Text("Сохранённых сессий пока нет.") }
                } else {
                    if scope == .history { Button("К истории сессий") { selectedSession = nil } }
                    Picker("Список", selection: $showArchive) {
                        Text("В работе").tag(false)
                        Text("Архив").tag(true)
                    }.pickerStyle(.segmented)
                    Text("Наборов: \(scoped.count) · в списке: \(visible.count)").font(.subheadline)
                    if !showArchive {
                        Button("Передать готовые из списка на ПК") {
                            requestTransfer(ready.reversed().map(\.id), upload: true)
                        }
                        .disabled(transferBlocked || ready.isEmpty)
                        Button("Обновить статусы списка") {
                            requestTransfer(visible.filter { !$0.canRemove }.map(\.id), upload: false)
                        }
                        .disabled(transferBlocked || !visible.contains(where: { !$0.canRemove }))
                        if bulkRunning {
                            ProgressView(transferStatus ?? "Связь с помощником…")
                        } else if let transferStatus {
                            Text(transferStatus).font(.footnote).foregroundStyle(.secondary)
                        } else if store.helper == nil && !ready.isEmpty {
                            Text("Для первой передачи понадобится QR подключения помощника на ПК.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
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
                    }
                    .padding(.vertical, 5)
                    }
                }
            }
            .navigationTitle("Очередь")
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button("Удалить набор", systemImage: "trash") { removing = true }
                        .disabled(store.queue.isEmpty || store.activeRequest != nil || bulkRunning || store.storageIssue != nil)
                }
            }
            .onChange(of: scope) { selectedSession = nil }
            .fullScreenCover(isPresented: $removing) { RemoveCollectedSetView() }
            .sheet(isPresented: $scanningHelper, onDismiss: { pairingEntries = [] }) {
                QRInput(title: "QR помощника", types: [.qr]) { value in
                    _ = try HelperConfig.readQR(value)
                    transfer(pairingEntries, upload: pairingUpload, pairingCode: value)
                }
            }
            .sheet(isPresented: $showingCatalog) { SharedCatalogView() }
            .chzNotice($notice)
        }
    }

    private func requestTransfer(_ ids: [String], upload: Bool) {
        guard !transferBlocked, !ids.isEmpty else { return }
        if store.helper == nil {
            transferStatus = nil
            pairingEntries = ids
            pairingUpload = upload
            scanningHelper = true
        } else {
            transfer(ids, upload: upload)
        }
    }

    private func transfer(_ ids: [String], upload: Bool, pairingCode: String? = nil) {
        guard !transferBlocked, !ids.isEmpty else { return }
        bulkRunning = true
        transferStatus = pairingCode == nil ? "Проверяю очередь…" : "Подключаю помощника…"
        Task {
            defer { bulkRunning = false }
            do {
                if let pairingCode { try await store.pair(pairingCode) }
                let result = try await store.syncQueue(ids, upload: upload) { processed in
                    transferStatus = "Проверено наборов: \(processed) из \(ids.count)"
                }
                var summary = ["Подтверждено на ПК: \(result.confirmed) из \(ids.count)."]
                if result.ready > 0 { summary.append("Готовы к передаче: \(result.ready).") }
                if result.failed > 0 { summary.append("Получены ошибки: \(result.failed).") }
                if result.deferred > 0 { summary.append("Ожидают проверки: \(result.deferred).") }
                if let error = result.firstError { summary.append(error) }
                transferStatus = summary.joined(separator: " ")
            } catch {
                transferStatus = nil
                notice = error.localizedDescription
            }
        }
    }
}

private struct SharedCatalogView: View {
    @EnvironmentObject private var store: SetStore
    @Environment(\.dismiss) private var dismiss
    @State private var input = ""
    @State private var codes: [String] = []
    @State private var records: [CatalogRecord] = []
    @State private var searched: [String] = []
    @State private var cursor: String?
    @State private var notice: String?
    @State private var loading = false
    @State private var scanning = false
    @State private var searchSnapshot: CatalogSnapshot?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    if let copy = store.sharedCatalog {
                        LabeledContent("Наборов на iPhone", value: "\(copy.entries.count)")
                        LabeledContent("Полная копия от", value: copy.downloadedAt.formatted(date: .abbreviated, time: .shortened))
                        if !copy.devices.isEmpty {
                            DisclosureGroup("Копии с устройств") {
                                ForEach(copy.devices) { source in
                                    LabeledContent(source.label, value: "\(source.count) · " +
                                        Date(timeIntervalSince1970: source.updated).formatted(date: .abbreviated, time: .shortened))
                                }
                            }
                        }
                    } else { Text("Полная копия ещё не загружена на iPhone.") }
                    if store.catalogDownloading { ProgressView("Сверяю базу с ПК…") }
                    if let warning = store.catalogDownloadNotice { Text(warning).font(.footnote) }
                }
                Section {
                    TextField("Data Matrix или серийный номер", text: $input, axis: .vertical)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Найти") { search(input.split(whereSeparator: \.isNewline).map(String.init)) }
                    Button("Камера", systemImage: "viewfinder") { scanning = true }
                    Button("Все наборы", systemImage: "arrow.clockwise") { input = ""; search([]) }
                    Button("Синхронизировать общую базу") {
                        Task {
                            await store.publishCatalog(force: true)
                            await store.refreshSharedCatalog(force: true)
                            search(codes)
                        }
                    }
                    if let message = store.catalogNotice { Text(message).font(.footnote) }
                }.disabled(loading || store.helper == nil)
                if store.helper == nil { Text("Считайте QR подключения на вкладке «Помощник».") }
                if loading { ProgressView("Загружаю наборы…") }
                if let notice { Text(notice).font(.footnote) }
                ForEach(records) { result in
                    DisclosureGroup {
                        Text("ИНН \(result.inn) · \(result.environment == "sandbox" ? "Песочница" : "Реальный контур")")
                        if let document = result.documentId { Text("Документ \(document)").textSelection(.enabled) }
                        Text(result.children.joined(separator: "\n")).font(.caption).textSelection(.enabled)
                    } label: {
                        VStack(alignment: .leading) {
                            Text(result.setCode).font(.callout.monospaced())
                            Text("\(result.statusRu ?? result.status) · \(result.sources?.joined(separator: ", ") ?? "")")
                                .font(.caption)
                        }
                    }
                }
                if cursor != nil { Button("Показать ещё") { load(reset: false) }.disabled(loading) }
                if cursor == nil && !loading && !searched.isEmpty {
                    let found = Set(records.flatMap { $0.matchedCodes ?? [] })
                    let missing = searched.filter { !found.contains($0) }
                    if !missing.isEmpty {
                        Section("Не найдены в общей базе") {
                            Text(missing.joined(separator: "\n")).font(.caption).textSelection(.enabled)
                        }
                    }
                }
            }
            .navigationTitle("Общие наборы")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
            .sheet(isPresented: $scanning) {
                CatalogCamera { scanned, snapshot in
                    input = scanned.joined(separator: "\n")
                    search(scanned, in: snapshot)
                }
            }
            .task {
                await store.restoreSharedCatalog()
                if records.isEmpty && notice == nil && !loading { search([]) }
            }
            .onChange(of: store.sharedCatalog?.revision) { _, _ in
                if records.isEmpty && !loading { search(codes) }
            }
        }
    }

    private func search(_ values: [String], in snapshot: CatalogSnapshot? = nil) {
        guard !loading else { return }
        guard values.count <= 50 else { notice = "За один поиск можно обработать до 50 кодов."; return }
        searchSnapshot = snapshot ?? store.sharedCatalog
        codes = values
        load(reset: true)
    }

    private func load(reset: Bool) {
        guard !loading, let helper = store.helper else { return }
        loading = true
        notice = nil
        if reset { records = []; cursor = nil; searched = [] }
        Task {
            defer { loading = false }
            do {
                let page: CatalogPage
                if let saved = searchSnapshot {
                    let query = codes, after = cursor
                    page = try await Task.detached(priority: .userInitiated) { try saved.search(query, cursor: after) }.value
                } else {
                    page = try await HelperClient(helper).readCatalog(codes: codes, cursor: cursor)
                }
                records.append(contentsOf: page.items)
                cursor = page.cursor
                searched = page.searched
                if records.isEmpty { notice = "В общей базе ничего не найдено." }
            } catch {
                notice = (error as? HelperHTTPError)?.code == 404 ? "Для общей базы обновите помощник на ПК." : error.localizedDescription
            }
        }
    }
}

private struct CatalogCamera: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var store: SetStore
    @State private var codes: [String] = []
    @State private var message: String?
    @State private var photoMode = false
    @State private var indexed: CatalogCameraIndex?
    let accept: ([String], CatalogSnapshot?) -> Void

    private var index: CatalogCameraIndex? {
        indexed?.matching(helperPin: store.helper?.pin)
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 8) {
                Toggle("Серия снимков", isOn: $photoMode).padding(.horizontal)
                CodeCamera(types: [.dataMatrix], multiple: true, photoMode: photoMode,
                           markRevision: index?.snapshot.cameraRevision,
                           mark: scan, unavailable: { message = $0 })
                if let message { Text(message).font(.footnote) }
                if let index {
                    let present = codes.filter { index.mark($0) == .rejected }.count
                    Text("Красные — в базе: \(present) · Зелёные — нет в копии: \(codes.count - present)")
                        .font(.footnote).multilineTextAlignment(.center).padding(.horizontal)
                } else {
                    Text(store.sharedCatalog != nil ? "Подготавливаю локальную копию…" :
                        store.catalogDownloading ? "Скачиваю общую базу. Жёлтый — код ещё не проверен." :
                        "Полная копия не загружена. Жёлтый — код ещё не проверен.")
                        .font(.footnote).multilineTextAlignment(.center).padding(.horizontal)
                    if !store.catalogDownloading, let warning = store.catalogDownloadNotice {
                        Text(warning).font(.footnote).multilineTextAlignment(.center).padding(.horizontal)
                    }
                }
                Button("Результаты · \(codes.count)") { accept(codes, index?.snapshot); dismiss() }
                    .buttonStyle(.borderedProminent).disabled(codes.isEmpty).padding(.bottom)
            }
            .navigationTitle("Сканировать пачки")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
        .task {
            await store.restoreSharedCatalog()
            if store.sharedCatalog == nil { await store.refreshSharedCatalog(force: true) }
        }
        .task(id: store.sharedCatalog?.cameraRevision) {
            guard let snapshot = store.sharedCatalog else { return }
            let updated = await Task.detached(priority: .userInitiated) { CatalogCameraIndex(snapshot) }.value
            guard !Task.isCancelled, store.sharedCatalog?.cameraRevision == snapshot.cameraRevision else { return }
            indexed = updated
        }
    }

    private func scan(_ raw: [String?]) -> [CodeMark] {
        raw.map { value in
            guard let value else { return .waiting }
            guard let code = GS1.unit(value) else { return .waiting }
            if !codes.contains(code) {
                guard codes.count < 50 else { return .waiting }
                codes.append(code)
            }
            return index?.mark(code) ?? .waiting
        }
    }
}

private struct RemoveCollectedSetView: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var store: SetStore
    @State private var matches: [QueueEntry] = []
    @State private var target: QueueEntry?
    @State private var hint = "Считайте Data Matrix коробки ранее собранного набора."
    @State private var notice: String?

    var body: some View {
        NavigationStack {
            Group {
                if matches.isEmpty {
                    VStack(spacing: 0) {
                        CodeCamera(types: [.dataMatrix], multiple: false, mark: scan, unavailable: { hint = $0 })
                        Text(hint).padding().frame(maxWidth: .infinity)
                    }
                } else {
                    List {
                        ForEach(matches) { entry in
                            Button { target = entry } label: {
                                VStack(alignment: .leading, spacing: 5) {
                                    Text(entry.profileTitle).font(.headline)
                                    Text(summary(entry)).font(.subheadline)
                                    Text(entry.statusLabel).font(.footnote).foregroundStyle(.secondary)
                                }
                            }.disabled(!entry.canRemove)
                        }
                        Button("Считать другую коробку") { matches = [] }
                    }
                }
            }
            .navigationTitle("Удалить набор")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
            .confirmationDialog("Удалить этот набор?", isPresented: Binding(
                get: { target != nil }, set: { if !$0 { target = nil } }
            ), titleVisibility: .visible, presenting: target) { entry in
                Button("Удалить", role: .destructive) {
                    do { try store.removeCollectedSet(entry); dismiss() }
                    catch { notice = error.localizedDescription }
                }
                Button("Отмена", role: .cancel) { target = nil }
            } message: { entry in Text("\(entry.profileTitle)\n\(summary(entry))") }
            .chzNotice($notice)
        }
    }

    private func summary(_ entry: QueueEntry) -> String {
        let contour = entry.job.environment == "sandbox" ? "Песочница" : "Реальный контур"
        return "ИНН \(entry.job.inn) · \(contour)\nКод …\(entry.job.setCode.suffix(8)) · \(entry.job.children.count) пач."
    }

    private func scan(_ codes: [String?]) -> [CodeMark] {
        guard matches.isEmpty, let raw = codes.compactMap({ $0 }).first else { return codes.map { _ in .waiting } }
        do {
            matches = try CollectedSetRemoval.matching(raw, in: store.queue)
            if matches.count == 1 && matches[0].canRemove { target = matches[0] }
            return codes.map { _ in .accepted }
        } catch {
            hint = error.localizedDescription
            return codes.map { _ in .rejected }
        }
    }
}

private struct HelperView: View {
    @EnvironmentObject private var store: SetStore
    @AppStorage("voiceFeedback") private var voice = true
    @AppStorage("voiceGender") private var voiceGender = "male"
    @AppStorage("packBeeps") private var packBeeps = true
    @StateObject private var feedback = ScanFeedback()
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
                    Picker("Русский голос", selection: $voiceGender) {
                        Text("Мужской").tag("male")
                        Text("Женский").tag("female")
                    }.disabled(!voice)
                    Button("Прослушать голос", systemImage: "speaker.wave.2") { feedback.preview(gender: voiceGender) }
                        .disabled(!voice || (voiceGender == "female" && !ScanFeedback.hasFemaleVoice))
                    if voice && voiceGender == "female" && !ScanFeedback.hasFemaleVoice {
                        Text("Женский русский голос можно загрузить в настройках синтеза речи iPhone.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    Toggle("Звук новой пачки", isOn: $packBeeps)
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
