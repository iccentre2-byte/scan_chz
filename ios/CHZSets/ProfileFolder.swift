import SwiftUI
import UIKit
import UniformTypeIdentifiers

private enum ProfileFolder {
    private static let filenamePrefix = "chz-profiles-"

    static func bookmark(for url: URL) throws -> Data {
        guard url.startAccessingSecurityScopedResource() else { throw SetError("Не удалось получить доступ к папке.") }
        defer { url.stopAccessingSecurityScopedResource() }
        return try url.bookmarkData(options: [.minimalBookmark], includingResourceValuesForKeys: nil, relativeTo: nil)
    }

    private static func withFolder<T>(_ bookmark: Data, _ work: (URL) throws -> T) throws -> T {
        var stale = false
        guard let directory = try? URL(resolvingBookmarkData: bookmark, options: [.withoutUI],
                                       relativeTo: nil, bookmarkDataIsStale: &stale),
              !stale, directory.startAccessingSecurityScopedResource() else {
            throw SetError("Снова выберите сетевую папку в «Файлах».")
        }
        defer { directory.stopAccessingSecurityScopedResource() }
        return try work(directory)
    }

    static func save(_ data: Data, to bookmark: Data) throws -> String {
        try withFolder(bookmark) { directory in
            let date = Date().ISO8601Format().replacingOccurrences(of: ":", with: "-")
            let name = filenamePrefix + date + "-" + String(UUID().uuidString.prefix(8)) + ".json"
            let target = directory.appendingPathComponent(name, isDirectory: false)
            var writeError: NSError?
            var outcome: Result<Void, Error>?
            NSFileCoordinator(filePresenter: nil).coordinate(writingItemAt: target, options: [], error: &writeError) { url in
                outcome = Result { try data.write(to: url, options: .atomic) }
            }
            if let writeError { throw writeError }
            guard let outcome else { throw SetError("Не удалось сохранить копию.") }
            try outcome.get()
            return name
        }
    }

    static func latest(from bookmark: Data) throws -> Data {
        try withFolder(bookmark) { directory in
            let files = try read(directory) { url in
                try FileManager.default.contentsOfDirectory(at: url, includingPropertiesForKeys: [.isRegularFileKey],
                                                            options: [.skipsHiddenFiles])
            }
            guard let newest = files.filter({
                $0.lastPathComponent.hasPrefix(filenamePrefix) && $0.pathExtension.lowercased() == "json"
            }).max(by: { $0.lastPathComponent < $1.lastPathComponent }) else {
                throw SetError("В этой папке пока нет сетевых копий профилей.")
            }
            return try read(newest) { url in
                let properties = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
                guard properties.isRegularFile == true, properties.isSymbolicLink != true else {
                    throw SetError("Выбранная копия профилей недоступна.")
                }
                let file = try FileHandle(forReadingFrom: url)
                defer { try? file.close() }
                let data = try file.read(upToCount: ProfileBackup.maximumBytes + 1) ?? Data()
                guard data.count <= ProfileBackup.maximumBytes else { throw SetError("Резервная копия слишком велика.") }
                return data
            }
        }
    }

    private static func read<T>(_ url: URL, _ work: (URL) throws -> T) throws -> T {
        var readError: NSError?
        var outcome: Result<T, Error>?
        NSFileCoordinator(filePresenter: nil).coordinate(readingItemAt: url, options: [], error: &readError) { coordinated in
            outcome = Result { try work(coordinated) }
        }
        if let readError { throw readError }
        guard let outcome else { throw SetError("Не удалось прочитать сетевую копию.") }
        return try outcome.get()
    }
}

struct NetworkProfilesView: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var store: SetStore
    @AppStorage("profileBackupFolderBookmark") private var bookmark = Data()
    @AppStorage("profileBackupFolderName") private var folderName = ""
    @State private var choosing = false
    @State private var busy = false
    @State private var notice: String?
    let selectedID: UUID?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("Папка", value: folderName.isEmpty ? "Не выбрана" : folderName)
                    Button("Выбрать папку в «Файлах»", systemImage: "folder") { choosing = true }
                } footer: {
                    Text("Выберите папку в iCloud Drive или другом доступном облачном хранилище. На другом iPhone выберите ту же папку.")
                }
                Section {
                    Button("Сохранить копию профилей", systemImage: "square.and.arrow.up") { save() }
                        .disabled(bookmark.isEmpty || store.profiles.isEmpty)
                    Button("Загрузить последнюю копию", systemImage: "square.and.arrow.down") { restore() }
                        .disabled(bookmark.isEmpty)
                } footer: {
                    Text("Каждое сохранение создаёт отдельный файл. При загрузке профили добавляются к существующим. Очередь наборов хранится отдельно.")
                }
                if busy { ProgressView("Доступ к сетевой папке…") }
            }
            .disabled(busy)
            .navigationTitle("Сетевые копии профилей")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Готово") { dismiss() }.disabled(busy)
                }
            }
            .sheet(isPresented: $choosing) {
                ProfileFolderPicker { url in
                    defer { choosing = false }
                    guard let url else { return }
                    do {
                        bookmark = try ProfileFolder.bookmark(for: url)
                        folderName = url.lastPathComponent
                    } catch { notice = error.localizedDescription }
                }
            }
            .chzNotice($notice)
        }
        .interactiveDismissDisabled(busy)
    }

    private func save() {
        do {
            let data = try store.exportProfiles(selectedID: selectedID)
            let target = bookmark
            busy = true
            Task {
                defer { busy = false }
                do {
                    let name = try await Task.detached { try ProfileFolder.save(data, to: target) }.value
                    notice = "Копия сохранена: \(name)"
                } catch { notice = error.localizedDescription }
            }
        } catch { notice = error.localizedDescription }
    }

    private func restore() {
        let target = bookmark
        busy = true
        Task {
            defer { busy = false }
            do {
                let data = try await Task.detached { try ProfileFolder.latest(from: target) }.value
                let added = try store.importProfiles(data: data)
                notice = added == 0 ? "Все профили из этой копии уже сохранены." : "Добавлено профилей: \(added)"
            } catch { notice = error.localizedDescription }
        }
    }
}

private struct ProfileFolderPicker: UIViewControllerRepresentable {
    let didPick: (URL?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(didPick) }
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.folder], asCopy: false)
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let didPick: (URL?) -> Void
        init(_ didPick: @escaping (URL?) -> Void) { self.didPick = didPick }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            didPick(urls.first)
        }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { didPick(nil) }
    }
}
