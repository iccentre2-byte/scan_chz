import Foundation
import SwiftUI

struct SavedProfile: Codable, Equatable, Identifiable {
    var id = UUID()
    var value: Profile
}

struct QueueBatchResult {
    var confirmed = 0
    var ready = 0
    var failed = 0
    var deferred = 0
    var firstError: String?
}

private struct LocalState: Codable {
    var profiles: [SavedProfile] = []
    var queue: [QueueEntry] = []
    var sessions: [CollectionSession]?
}

@MainActor
final class SetStore: ObservableObject {
    @Published private var state = LocalState()
    @Published private(set) var helper: HelperConfig?
    @Published private(set) var activeRequest: String?
    @Published private(set) var storageIssue: String?

    var profiles: [SavedProfile] { state.profiles }
    var queue: [QueueEntry] { state.queue }
    var sessions: [CollectionSession] { state.sessions ?? [] }
    private let file: URL
    private let catalogDevice: String = {
        let key = "sharedCatalogDevice"
        if let saved = UserDefaults.standard.string(forKey: key), UUID(uuidString: saved) != nil { return saved }
        let device = UUID().uuidString.lowercased()
        UserDefaults.standard.set(device, forKey: key)
        return device
    }()
    var catalogLabel: String { "iPhone · " + catalogDevice.prefix(6) }
    private var catalogDraft: CatalogRecord?
    private var catalogPushing = false
    private var lastCatalog: [CatalogRecord]?
    private var lastCatalogHelper: HelperConfig?
    private var catalogRetry = Date.distantPast
    private var catalogPublished = Date.distantPast
    @Published private(set) var catalogNotice: String?
    @Published private var downloadedCatalog: CatalogSnapshot?
    @Published private(set) var catalogDownloadNotice: String?
    @Published private(set) var catalogDownloading = false
    private var catalogFileLoaded = false
    private var catalogRestore: Task<CatalogSnapshot?, Never>?
    private var nextCatalogDownload = Date.distantPast
    private var catalogFile: URL {
        file.deletingLastPathComponent().appendingPathComponent("SharedCatalog", isDirectory: true)
            .appendingPathComponent("snapshot.json")
    }
    var sharedCatalog: CatalogSnapshot? {
        guard let helper, downloadedCatalog?.helperPin == helper.pin.lowercased() else { return nil }
        return downloadedCatalog
    }

    init() {
        let directory = URL.applicationSupportDirectory.appendingPathComponent("CHZSets", isDirectory: true)
        file = directory.appendingPathComponent("state.json")
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: file.path) {
                state = try JSONDecoder().decode(LocalState.self, from: Data(contentsOf: file))
            }
        } catch {
            storageIssue = "Не удалось открыть сохранённые профили и очередь. Изменения заблокированы."
        }
        helper = try? HelperKeychain.load()
    }

    private func commit(_ next: LocalState) throws {
        if let storageIssue { throw SetError(storageIssue) }
        do {
            let bytes = try JSONEncoder().encode(next)
            try bytes.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            throw SetError("Не удалось сохранить данные на iPhone. Повторите операцию после проверки свободного места.")
        }
        state = next
    }

    func save(_ profile: SavedProfile) throws {
        try profile.value.validate()
        var next = state
        guard !next.profiles.contains(where: { $0.id != profile.id && $0.value.title == profile.value.title }) else {
            throw SetError("Профиль с таким названием уже есть.")
        }
        if let index = next.profiles.firstIndex(where: { $0.id == profile.id }) {
            next.profiles[index] = profile
        } else {
            guard next.profiles.count < 1000 else { throw SetError("Достигнут предел в 1000 профилей.") }
            next.profiles.append(profile)
        }
        try commit(next)
    }

    func remove(_ profile: SavedProfile) throws {
        var next = state
        next.profiles.removeAll { $0.id == profile.id }
        try commit(next)
    }

    func duplicateDraft(_ original: SavedProfile) -> SavedProfile {
        var profile = original.value
        let base = String(profile.title.prefix(100)) + " (копия"
        let names = Set(profiles.map(\.value.title))
        var index = 1
        var title = base + ")"
        while names.contains(title) {
            index += 1
            title = "\(base) \(index))"
        }
        profile.title = title
        return SavedProfile(value: profile)
    }

    func importProfiles(at url: URL) throws -> Int {
        let opened = url.startAccessingSecurityScopedResource()
        defer { if opened { url.stopAccessingSecurityScopedResource() } }
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard size <= ProfileBackup.maximumBytes else { throw SetError("Резервная копия слишком велика.") }
        return try importProfiles(data: Data(contentsOf: url))
    }

    func importProfiles(data: Data) throws -> Int {
        if let storageIssue { throw SetError(storageIssue) }
        let incoming = try ProfileBackup.decode(data)
        var next = state
        var added = 0
        for var profile in incoming.profiles {
            let original = profile.title
            if next.profiles.contains(where: { saved in
                if saved.value == profile { return true }
                let prefix = String(original.prefix(100)) + " (импорт "
                guard saved.value.title.hasPrefix(prefix), saved.value.title.hasSuffix(")"),
                      Int(saved.value.title.dropFirst(prefix.count).dropLast()) != nil else { return false }
                var same = saved.value
                same.title = original
                return same == profile
            }) { continue }
            if next.profiles.contains(where: { $0.value.title == original }) {
                var suffix = 1
                repeat {
                    profile.title = "\(original.prefix(100)) (импорт \(suffix))"
                    suffix += 1
                } while next.profiles.contains(where: { $0.value.title == profile.title })
            }
            next.profiles.append(SavedProfile(value: profile))
            added += 1
        }
        guard next.profiles.count <= 1000 else { throw SetError("Слишком много профилей после импорта.") }
        if added > 0 { try commit(next) }
        return added
    }

    func exportProfiles(selectedID: UUID? = nil) throws -> Data {
        if let storageIssue { throw SetError(storageIssue) }
        let index = state.profiles.firstIndex { $0.id == selectedID } ?? 0
        return try ProfileBackup(profiles: state.profiles.map(\.value), selectedIndex: index).encode()
    }

    func usedCodes(in environment: String) -> Set<String> {
        var used = Set<String>()
        for entry in state.queue where entry.job.environment == environment && entry.status != "CANCELLED_LOCAL" {
            used.insert(entry.job.setCode)
            used.formUnion(entry.job.children)
        }
        return used
    }

    func beginSession(_ profile: Profile) throws -> UUID {
        try profile.validate()
        let session = CollectionSession(profile: profile, started: Date())
        var next = state
        next.sessions = [session] + sessions
        try commit(next)
        return session.id
    }

    func changeSession(_ id: UUID, profile: Profile) throws {
        try profile.validate()
        var updated = sessions
        guard let index = updated.firstIndex(where: { $0.id == id }),
              !queue.contains(where: { $0.sessionID == id }) else {
            throw SetError("В этой сессии уже собраны наборы.")
        }
        updated[index].profile = profile
        var next = state
        next.sessions = updated
        try commit(next)
    }

    func removeCollectedSet(_ entry: QueueEntry) throws {
        guard activeRequest == nil else { throw SetError("Дождитесь ответа помощника.") }
        var next = state
        next.queue = try CollectedSetRemoval.removing(entry, from: queue)
        try commit(next)
    }

    func enqueue(_ collection: SetCollection, profile: Profile, sessionID: UUID) throws {
        guard collection.complete, collection.template == profile.template, let box = collection.box else {
            throw SetError("Набор ещё не собран.")
        }
        guard sessions.contains(where: { $0.id == sessionID && $0.profile == profile }) else {
            throw SetError("Не удалось найти рабочую сессию.")
        }
        let used = usedCodes(in: profile.environment)
        guard !used.contains(box), used.isDisjoint(with: collection.children) else {
            throw SetError("Один из кодов уже есть в очереди.")
        }
        let job = SetJob(environment: profile.environment, inn: profile.inn, pg: profile.pg,
                         template: profile.template, setCode: box, children: collection.children)
        var next = state
        next.queue.insert(QueueEntry(job: job, profileTitle: profile.title, created: Date(), sessionID: sessionID), at: 0)
        try commit(next)
    }

    func pair(_ code: String) async throws {
        guard activeRequest == nil else { throw SetError("Дождитесь ответа помощника.") }
        activeRequest = "pairing"
        defer { activeRequest = nil }
        let config = try HelperConfig.readQR(code)
        try await HelperClient(config).ping()
        try HelperKeychain.save(config)
        helper = config
        catalogRetry = .distantPast
    }

    func setCatalogDraft(box: String?, children: [String] = [], profile: Profile? = nil) {
        guard let box, let profile else { catalogDraft = nil; return }
        let id = catalogDraft?.setCode == box ? catalogDraft?.id ?? UUID().uuidString : UUID().uuidString
        catalogDraft = CatalogRecord(id: id, environment: profile.environment, inn: profile.inn,
                                    status: "COLLECTING", setCode: box, children: children, documentId: nil)
    }

    func publishCatalog(force: Bool = false) async {
        guard let helper, storageIssue == nil, !catalogPushing, activeRequest == nil,
              force || Date() >= catalogRetry else { return }
        var items = queue.map { row in
            CatalogRecord(id: row.id, environment: row.job.environment, inn: row.job.inn,
                          status: row.status, setCode: row.job.setCode, children: row.job.children, documentId: row.documentID)
        }
        if let catalogDraft { items.append(catalogDraft) }
        guard force || lastCatalogHelper != helper || lastCatalog != items || Date().timeIntervalSince(catalogPublished) > 300 else { return }
        catalogPushing = true
        defer { catalogPushing = false }
        do {
            try await HelperClient(helper).publishCatalog(device: catalogDevice, label: catalogLabel, items: items)
            lastCatalogHelper = helper
            lastCatalog = items
            catalogPublished = Date()
            catalogNotice = "Копия устройства обновлена · \(catalogLabel)"
        } catch is CancellationError { return }
        catch {
            catalogRetry = Date().addingTimeInterval(45)
            catalogNotice = (error as? HelperHTTPError)?.code == 404 ? "Для общей базы обновите помощник на ПК." : error.localizedDescription
        }
    }

    func restoreSharedCatalog() async {
        guard !catalogFileLoaded else { return }
        let target = catalogFile
        if catalogRestore == nil {
            catalogRestore = Task.detached(priority: .utility) {
                guard let bytes = try? Data(contentsOf: target),
                      let result = try? JSONDecoder().decode(CatalogSnapshot.self, from: bytes), result.format == 1 else { return nil as CatalogSnapshot? }
                return result
            }
        }
        let saved = await catalogRestore?.value
        if !catalogFileLoaded {
            downloadedCatalog = saved ?? nil
            catalogFileLoaded = true
        }
        catalogRestore = nil
    }

    func refreshSharedCatalog(force: Bool = false) async {
        guard !Task.isCancelled, !catalogDownloading, force || Date() >= nextCatalogDownload else { return }
        nextCatalogDownload = Date().addingTimeInterval(30)
        catalogDownloading = true
        defer { catalogDownloading = false }
        await restoreSharedCatalog()
        let target = catalogFile
        guard !Task.isCancelled, let helper else { return }
        do {
            let previous = sharedCatalog
            let result = try await HelperClient(helper).downloadCatalog(previous: previous)
            if previous?.revision != result.revision {
                try await Task.detached(priority: .utility) {
                    var folder = target.deletingLastPathComponent()
                    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                    var excluded = URLResourceValues()
                    excluded.isExcludedFromBackup = true
                    try folder.setResourceValues(excluded)
                    let data = try JSONEncoder().encode(result)
                    try data.write(to: target, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                }.value
            }
            if self.helper == helper {
                downloadedCatalog = result
                catalogDownloadNotice = nil
            }
        } catch is CancellationError { return }
        catch {
            if self.helper == helper {
                catalogDownloadNotice = (error as? HelperHTTPError)?.code == 404 ?
                    "Для локальной копии обновите помощник до версии 1.3.7." : error.localizedDescription
            }
        }
    }

    func syncQueue(_ ids: [String], upload: Bool, progress: (Int) -> Void) async throws -> QueueBatchResult {
        guard activeRequest == nil else { throw SetError("Дождитесь ответа помощника.") }
        if let storageIssue { throw SetError(storageIssue) }
        guard let helper else { throw SetError("Сначала считайте QR подключения помощника ПК.") }
        activeRequest = "queue"
        defer { activeRequest = nil }

        let client = try HelperClient(helper)
        var result = QueueBatchResult()
        var consecutiveConnectionErrors = 0
        for (index, id) in ids.enumerated() {
            try Task.checkCancellation()
            do {
                if try await syncJob(id, upload: upload, client: client, pin: helper.pin.lowercased()) {
                    result.confirmed += 1
                } else { result.ready += 1 }
                consecutiveConnectionErrors = 0
            } catch {
                try Task.checkCancellation()
                result.failed += 1
                if result.firstError == nil { result.firstError = error.localizedDescription }
                let http = (error as? HelperHTTPError)?.code ?? 0
                if (error as? URLError).map(HelperClient.connectionInterrupted) == true || http >= 500 {
                    consecutiveConnectionErrors += 1
                } else { consecutiveConnectionErrors = 0 }
                if [401, 403].contains(http) || consecutiveConnectionErrors >= 2 {
                    result.deferred = ids.count - index - 1
                    progress(index + 1)
                    break
                }
            }
            progress(index + 1)
        }
        return result
    }

    private func syncJob(_ id: String, upload: Bool, client: HelperClient, pin: String) async throws -> Bool {
        guard var item = state.queue.first(where: { $0.id == id }) else { throw SetError("Запись очереди отсутствует.") }
        if let helperPin = item.helperPin, helperPin != pin {
            throw SetError("Для проверки этого набора подключите тот помощник, которому он был передан.")
        }
        if !item.canRemove {
            do {
                let reply = try await client.status(item.job)
                try commitReply(reply, for: item)
                return true
            } catch let error as HelperHTTPError where error.jobMissing && item.status == "LOCAL_READY" {
                item.attempted = false
                item.helperPin = nil
                try replace(item)
            }
        }
        guard upload, item.canRemove else { return false }
        // Persist the attempt and keep the same UUID if the helper has to look up a lost response.
        item.attempted = true
        item.helperPin = pin
        try replace(item)
        do {
            let reply = try await client.upload(item.job)
            try commitReply(reply, for: item)
            return true
        } catch let error as HelperHTTPError where error.jobMissing {
            // The helper explicitly reported that this UUID was absent. The same UUID is idempotent.
            do {
                let reply = try await client.upload(item.job)
                try commitReply(reply, for: item)
                return true
            } catch let retry as HelperHTTPError where retry.jobMissing {
                item.attempted = false
                item.helperPin = nil
                try replace(item)
                return false
            }
        }
    }

    private func commitReply(_ reply: HelperReply, for original: QueueEntry) throws {
        var item = original
        item.status = reply.status
        item.detail = reply.detail
        item.documentID = reply.documentId
        try replace(item)
    }

    private func replace(_ item: QueueEntry) throws {
        var next = state
        guard let index = next.queue.firstIndex(where: { $0.id == item.id }) else {
            throw SetError("Запись очереди отсутствует.")
        }
        next.queue[index] = item
        try commit(next)
    }
}
