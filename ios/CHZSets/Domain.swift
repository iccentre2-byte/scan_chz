import CryptoKit
import Foundation

struct SetError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

enum GS1 {
    private static func digits(_ text: String) -> [Int]? {
        let bytes = text.utf8
        guard bytes.allSatisfy({ (48...57).contains($0) }) else { return nil }
        return bytes.map { Int($0) - 48 }
    }

    static func validGTIN(_ value: String) -> Bool {
        guard let numbers = digits(value), numbers.count == 14 else { return false }
        return numbers.enumerated().reduce(0) { $0 + $1.element * ($1.offset.isMultiple(of: 2) ? 3 : 1) } % 10 == 0
    }

    static func validINN(_ value: String) -> Bool {
        guard let numbers = digits(value) else { return false }
        func checksum(_ weights: [Int]) -> Int {
            zip(numbers, weights).reduce(0) { $0 + $1.0 * $1.1 } % 11 % 10
        }
        switch numbers.count {
        case 10: return checksum([2, 4, 10, 3, 5, 9, 4, 6, 8]) == numbers[9]
        case 12:
            return checksum([7, 2, 4, 10, 3, 5, 9, 4, 6, 8]) == numbers[10] &&
                checksum([3, 7, 2, 4, 10, 3, 5, 9, 4, 6, 8]) == numbers[11]
        default: return false
        }
    }

    private static func withoutPrefix(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: CharacterSet(charactersIn: " \t\r\n"))
        if ["]d2", "]e0", "]Q3", "]C1"].contains(where: { text.hasPrefix($0) }) {
            text = String(text.dropFirst(3))
        }
        return text
    }

    static func unit(_ raw: String) -> String? {
        guard raw.utf8.count <= 512 else { return nil }
        var text = withoutPrefix(raw)
        if text.hasPrefix("(01)") {
            guard text.range(of: #"^\(01\)[0-9]{14}\(21\)[!-~]{13}(?:\((?:91|93)\).*)?$"#,
                             options: .regularExpression) != nil else { return nil }
            let numbers = text.dropFirst(4)
            text = "01" + String(numbers.prefix(14)) + "21" + String(numbers.dropFirst(18).prefix(13))
        }
        var bytes = Array(text.utf8.prefix { $0 != 29 })
        if bytes.count > 31 {
            guard bytes.count >= 33, bytes[31] == 57, [49, 51].contains(bytes[32]) else { return nil }
            bytes = Array(bytes.prefix(31))
        }
        guard bytes.count == 31, bytes[0] == 48, bytes[1] == 49, bytes[16] == 50, bytes[17] == 49,
              bytes[18...].allSatisfy({ (33...126).contains($0) }),
              validGTIN(String(decoding: bytes[2..<16], as: UTF8.self)) else { return nil }
        return String(decoding: bytes, as: UTF8.self)
    }

    static func profileGTIN(_ raw: String) -> String? {
        guard raw.utf8.count <= 4096 else { return nil }
        let separator = "\u{1D}"
        let framing = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{1D}\u{FEFF}\u{02}"))
        var text = raw.trimmingCharacters(in: framing)
        for marker in ["<GS>", "[GS]", "{GS}", "<FNC1>", "␝", "\\u001d", "\\x1d"] {
            text = text.replacingOccurrences(of: marker, with: separator, options: .caseInsensitive)
        }
        text = text.trimmingCharacters(in: framing)
        if ["]d1", "]d2", "]e0", "]q1", "]q3", "]c1"].contains(text.prefix(3).lowercased()) {
            text = String(text.dropFirst(3)).trimmingCharacters(in: framing)
        }

        if let gtin = paddedGTIN(text) { return gtin }
        if let parts = URLComponents(string: text), ["https", "http"].contains(parts.scheme?.lowercased() ?? ""),
                  parts.host != nil, parts.user == nil, parts.password == nil {
            let path = parts.percentEncodedPath.split(separator: "/").map { $0.removingPercentEncoding ?? "" }
            let markers = path.indices.filter { path[$0] == "01" }
            guard markers.count == 1, let marker = markers.first, marker + 1 < path.count else { return nil }
            return paddedGTIN(path[marker + 1])
        }

        let prefixLength: Int
        if text.hasPrefix("(01)") { prefixLength = 4 }
        else if text.hasPrefix("01") { prefixLength = 2 }
        else { return nil }
        let body = text.dropFirst(prefixLength).drop(while: { $0.isWhitespace })
        let value = String(body.prefix(14))
        guard validGTIN(value) else { return nil }
        let tail = body.dropFirst(14).drop(while: { $0.isWhitespace })
        if tail.isEmpty || tail.hasPrefix(separator) { return value }
        let knownField = #"^(?:\([0-9]{2,4}\)|(?:10|11|13|15|17|20|21|22|30|37|91|92|93|240|241|250|310[0-9]))[\s\S]+"#
        return String(tail).range(of: knownField, options: .regularExpression) == nil ? nil : value
    }

    private static func paddedGTIN(_ text: String) -> String? {
        let count = text.utf8.count
        guard [8, 12, 13, 14].contains(count), digits(text) != nil else { return nil }
        let value = String(repeating: "0", count: 14 - count) + text
        return validGTIN(value) ? value : nil
    }

    static func gtin(of unit: String) -> String { String(unit.dropFirst(2).prefix(14)) }
}

struct SetTemplate: Codable, Equatable {
    var setGtin = ""
    var expected: [String: Int] = [:]
    var total: Int { expected.values.reduce(0, +) }

    var supportedShape: Bool {
        setGtin.utf8.count <= 64 && expected.count <= 100 &&
            expected.allSatisfy { $0.key.utf8.count <= 64 && (1...1000).contains($0.value) } && total <= 1000
    }
}

struct Profile: Codable, Equatable {
    var inn = ""
    var pg = "grocery"
    var title = ""
    var environment = "production"
    var template = SetTemplate()

    var environmentLabel: String { environment == "sandbox" ? "Песочница" : "Реальный контур" }

    func validate() throws {
        guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, title.utf16.count <= 512 else {
            throw SetError("Введите название шаблона.")
        }
        guard GS1.validINN(inn) else { throw SetError("Проверьте ИНН и контрольные цифры.") }
        guard pg == "grocery", ["production", "sandbox"].contains(environment) else {
            throw SetError("Этот профиль относится к неподдерживаемой товарной группе или контуру.")
        }
        guard GS1.validGTIN(template.setGtin) else { throw SetError("Проверьте GTIN коробки.") }
        guard template.supportedShape, !template.expected.isEmpty, template.expected.keys.allSatisfy(GS1.validGTIN) else {
            throw SetError("Добавьте GTIN пачек и их количество. В наборе может быть до 1000 пачек.")
        }
        guard template.expected[template.setGtin] == nil else {
            throw SetError("Для сборки камерой GTIN коробки должен отличаться от GTIN пачек.")
        }
    }
}

struct ProfileBackup: Codable {
    static let maximumBytes = 16 * 1024 * 1024
    let profiles: [Profile]
    let selectedIndex: Int

    private struct Envelope: Codable {
        let format: String
        let version: Int
        let payloadJson: String
        let sha256: String
    }

    static func decode(_ bytes: Data) throws -> Self {
        guard bytes.count <= maximumBytes else { throw SetError("Резервная копия слишком велика.") }
        let decoder = JSONDecoder()
        let envelope = try decoder.decode(Envelope.self, from: bytes)
        guard envelope.format == "cz-profiles-backup", envelope.version == 1 else {
            throw SetError("Выберите файл резервной копии профилей.")
        }
        let payload = Data(envelope.payloadJson.utf8)
        guard digest(payload) == envelope.sha256.lowercased() else {
            throw SetError("Контрольная сумма копии профилей не совпадает.")
        }
        let backup = try decoder.decode(Self.self, from: payload)
        guard backup.profiles.count <= 1000,
              backup.profiles.isEmpty ? backup.selectedIndex == 0 : backup.profiles.indices.contains(backup.selectedIndex),
              backup.profiles.allSatisfy({
                  $0.template.supportedShape && $0.title.utf16.count <= 512 && $0.inn.utf8.count <= 64 &&
                      $0.pg.utf8.count <= 64 && $0.environment.utf8.count <= 64
              }) else {
            throw SetError("В копии неверный список профилей или состав.")
        }
        return backup
    }

    func encode() throws -> Data {
        let encoder = JSONEncoder()
        let payload = try encoder.encode(self)
        let envelope = Envelope(format: "cz-profiles-backup", version: 1,
                                payloadJson: String(decoding: payload, as: UTF8.self), sha256: digest(payload))
        let data = try encoder.encode(envelope)
        _ = try Self.decode(data)
        return data
    }
}

func digest(_ bytes: Data) -> String {
    SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
}

enum CodeMark: Equatable {
    case waiting, accepted, rejected
}

struct SetCollection {
    let template: SetTemplate
    private(set) var box: String?
    private(set) var children: [String] = []
    private(set) var conflict = false
    private var knownChildren: Set<String> = []
    private var quantities: [String: Int] = [:]

    var complete: Bool { box != nil && children.count == template.total && !conflict }

    init(template: SetTemplate) { self.template = template }

    mutating func observe(_ raw: [String?], used: Set<String>) -> [CodeMark] {
        let codes = raw.map { $0.flatMap(GS1.unit) }
        let boxes = Set(codes.compactMap { $0 }.filter { !used.contains($0) && GS1.gtin(of: $0) == template.setGtin })
        if boxes.count > 1 || (box != nil && boxes.contains { $0 != box }) { conflict = true }
        if box == nil && !conflict { box = boxes.first }

        var visible = Set<String>()
        return codes.enumerated().map { index, code in
            guard let code else { return raw[index] == nil ? .waiting : .rejected }
            guard !used.contains(code), visible.insert(code).inserted, !conflict else { return .rejected }
            if code == box || knownChildren.contains(code) { return .accepted }
            let gtin = GS1.gtin(of: code)
            guard let limit = template.expected[gtin], quantities[gtin, default: 0] < limit else { return .rejected }
            guard box != nil else { return .waiting }
            children.append(code)
            knownChildren.insert(code)
            quantities[gtin, default: 0] += 1
            return .accepted
        }
    }
}

struct SetJob: Codable, Equatable, Identifiable {
    var schemaVersion = 1
    var id = UUID().uuidString.lowercased()
    let environment: String
    let inn: String
    let pg: String
    let template: SetTemplate
    let setCode: String
    let children: [String]
}

struct QueueEntry: Codable, Equatable, Identifiable {
    let job: SetJob
    let profileTitle: String
    let created: Date
    var status = "LOCAL_READY"
    var detail = ""
    var documentID: String?
    var attempted = false
    var helperPin: String?
    var sessionID: UUID?

    var id: String { job.id }
    var canRemove: Bool { status == "LOCAL_READY" && !attempted && helperPin == nil && documentID == nil }
    var archived: Bool { ["VERIFIED", "CANCELLED_LOCAL"].contains(status) }
    var statusLabel: String {
        switch status {
        case "LOCAL_READY": return canRemove ? "Готов к передаче на ПК" : "Передача ожидает подтверждения"
        case "WAITING_SIGNATURE": return "На ПК · ожидает подписи"
        case "SUBMITTING": return "ПК отправляет в ЧЗ"
        case "SUBMITTED", "PROCESSING": return "Обрабатывается в ЧЗ"
        case "VERIFIED": return "Принят ЧЗ"
        case "REJECTED": return "Отклонён ЧЗ"
        case "CANCELLED_LOCAL": return "Отменён на ПК"
        case "BLOCKED", "UNKNOWN", "CHECK_REQUIRED": return "Требуется проверка на ПК"
        default: return status
        }
    }
}

struct CollectionSession: Codable, Equatable, Identifiable {
    var id = UUID()
    var profile: Profile
    let started: Date
}

enum CollectedSetRemoval {
    static func matching(_ raw: String, in queue: [QueueEntry]) throws -> [QueueEntry] {
        guard let box = GS1.unit(raw) else { throw SetError("Считайте полный Data Matrix коробки.") }
        let matches = queue.filter { $0.job.setCode == box }
        guard !matches.isEmpty else { throw SetError("Этой коробки нет среди готовых наборов.") }
        return matches
    }

    static func removing(_ target: QueueEntry, from queue: [QueueEntry]) throws -> [QueueEntry] {
        guard let index = queue.firstIndex(where: { $0.id == target.id }), queue[index] == target else {
            throw SetError("Запись изменилась. Считайте коробку ещё раз.")
        }
        guard target.canRemove else { throw SetError("Набор уже передан на ПК или его передачу нужно проверить.") }
        var next = queue
        next.remove(at: index)
        return next
    }
}

enum FirstBoxProfile {
    static func matching(_ codes: [String?], current: Profile, profiles: [Profile]) -> [Profile] {
        let gtins = Set(codes.compactMap { $0.flatMap(GS1.unit).map(GS1.gtin) })
        guard !gtins.contains(current.template.setGtin) else { return [] }
        let candidates = profiles.filter { profile in
            profile != current && gtins.contains(profile.template.setGtin) &&
                current.template.expected[profile.template.setGtin] == nil && (try? profile.validate()) != nil
        }
        return Set(candidates.map(\.template.setGtin)).count == 1 ? candidates : []
    }
}
