import Foundation
import SwiftUI

struct SavedProfile: Codable, Equatable, Identifiable {
    var id = UUID()
    var value: Profile
}

private struct LocalState: Codable {
    var profiles: [SavedProfile] = []
    var queue: [QueueEntry] = []
}

@MainActor
final class SetStore: ObservableObject {
    @Published private var state = LocalState()
    @Published private(set) var helper: HelperConfig?
    @Published private(set) var activeRequest: String?
    @Published private(set) var storageIssue: String?

    var profiles: [SavedProfile] { state.profiles }
    var queue: [QueueEntry] { state.queue }
    private let file: URL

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

    func importProfiles(at url: URL) throws -> Int {
        let opened = url.startAccessingSecurityScopedResource()
        defer { if opened { url.stopAccessingSecurityScopedResource() } }
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard size <= 16 * 1024 * 1024 else { throw SetError("Резервная копия слишком велика.") }
        let incoming = try ProfileBackup.decode(Data(contentsOf: url))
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
        try commit(next)
        return added
    }

    func exportProfiles() throws -> Data {
        if let storageIssue { throw SetError(storageIssue) }
        return try ProfileBackup(profiles: state.profiles.map(\.value), selectedIndex: 0).encode()
    }

    func usedCodes(in environment: String) -> Set<String> {
        var used = Set<String>()
        for entry in state.queue where entry.job.environment == environment && entry.status != "CANCELLED_LOCAL" {
            used.insert(entry.job.setCode)
            used.formUnion(entry.job.children)
        }
        return used
    }

    func enqueue(_ collection: SetCollection, profile: Profile) throws {
        guard collection.complete, collection.template == profile.template, let box = collection.box else {
            throw SetError("Набор ещё не собран.")
        }
        let used = usedCodes(in: profile.environment)
        guard !used.contains(box), used.isDisjoint(with: collection.children) else {
            throw SetError("Один из кодов уже есть в очереди.")
        }
        let job = SetJob(environment: profile.environment, inn: profile.inn, pg: profile.pg,
                         template: profile.template, setCode: box, children: collection.children)
        var next = state
        next.queue.insert(QueueEntry(job: job, profileTitle: profile.title, created: Date()), at: 0)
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
    }

    func sync(_ id: String) async throws {
        guard activeRequest == nil, var item = state.queue.first(where: { $0.id == id }) else { return }
        guard let helper else { throw SetError("Сначала считайте QR подключения помощника ПК.") }
        if let pin = item.helperPin, pin != helper.pin.lowercased() {
            throw SetError("Для проверки этого набора подключите тот помощник, которому он был передан.")
        }
        activeRequest = id
        defer { activeRequest = nil }

        let client = try HelperClient(helper)
        let reply: HelperReply
        if item.status == "LOCAL_READY", !item.attempted {
            // Record the attempt on disk before transmitting. Restarting the app preserves the UUID.
            item.attempted = true
            item.helperPin = helper.pin.lowercased()
            try replace(item)
            reply = try await client.upload(item.job)
        } else {
            do {
                reply = try await client.status(item.job)
            } catch let error as HelperHTTPError where error.code == 404 && item.status == "LOCAL_READY" {
                item.attempted = false
                try replace(item)
                throw SetError("В очереди этого ПК набора нет. Его можно передать ещё раз.")
            }
        }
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
