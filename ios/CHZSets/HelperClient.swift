import Foundation
import Security

struct HelperConfig: Codable, Equatable {
    let url: URL
    let key: String
    let pin: String

    static func readQR(_ code: String) throws -> Self {
        guard code.hasPrefix("CZPAIR1:"), code.utf8.count <= 4096 else {
            throw SetError("Покажите QR подключения из помощника ПК.")
        }
        var encoded = code.dropFirst(8).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        encoded += String(repeating: "=", count: (4 - encoded.count % 4) % 4)
        guard let data = Data(base64Encoded: encoded), let config = try? JSONDecoder().decode(Self.self, from: data) else {
            throw SetError("QR подключения повреждён.")
        }
        try config.validate()
        return config
    }

    func validate() throws {
        guard let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              parts.scheme == "https", parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, parts.path.isEmpty || parts.path == "/",
              let port = parts.port, (1...65535).contains(port),
              let host = parts.host, Self.isPrivateIPv4(host),
              key.range(of: #"^[A-Za-z0-9_-]{32,128}$"#, options: .regularExpression) != nil,
              pin.range(of: #"^[0-9a-fA-F]{64}$"#, options: .regularExpression) != nil else {
            throw SetError("Нужен QR помощника с локальным HTTPS-адресом и отпечатком сертификата.")
        }
    }

    private static func isPrivateIPv4(_ host: String) -> Bool {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        let octets = parts.compactMap { part -> UInt8? in
            guard let value = UInt8(part), String(value) == part else { return nil }
            return value
        }
        guard parts.count == 4, octets.count == 4 else { return false }
        return octets[0] == 10 || (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && (16...31).contains(octets[1]))
    }
}

enum HelperKeychain {
    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "ru.scan_chz.ios.helper",
        kSecAttrAccount as String: "paired-helper"
    ]

    static func load() throws -> HelperConfig? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else {
            throw SetError("Не удалось прочитать подключение из связки ключей.")
        }
        return try JSONDecoder().decode(HelperConfig.self, from: data)
    }

    static func save(_ config: HelperConfig) throws {
        let data = try JSONEncoder().encode(config)
        let value = [kSecValueData as String: data]
        var status = SecItemUpdate(query as CFDictionary, value as CFDictionary)
        if status == errSecItemNotFound {
            var attributes = query
            attributes[kSecValueData as String] = data
            attributes[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            status = SecItemAdd(attributes as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw SetError("Не удалось сохранить подключение в связке ключей.") }
    }
}

private final class HelperTrust: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    let host: String
    let port: Int
    let pin: String

    init(host: String, port: Int, pin: String) {
        self.host = host
        self.port = port
        self.pin = pin.lowercased()
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              space.host == host, space.port == port, let trust = space.serverTrust,
              let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate], let leaf = chain.first,
              digest(SecCertificateCopyData(leaf) as Data) == pin else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        // The existing helper uses a self-signed certificate with localhost in its SAN.
        // The local IPv4 endpoint and exact certificate are bound by the scanned QR.
        guard SecTrustSetPolicies(trust, SecPolicyCreateBasicX509()) == errSecSuccess,
              SecTrustSetAnchorCertificates(trust, [leaf] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess,
              SecTrustSetNetworkFetchAllowed(trust, false) == errSecSuccess,
              SecTrustEvaluateWithError(trust, nil) else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

struct HelperReply: Decodable {
    let job: SetJob
    let status: String
    let detail: String
    let documentId: String?

    private enum CodingKeys: String, CodingKey { case status, detail, documentId }

    init(from decoder: Decoder) throws {
        job = try SetJob(from: decoder)
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        status = try fields.decode(String.self, forKey: .status)
        detail = try fields.decode(String.self, forKey: .detail)
        documentId = try fields.decodeIfPresent(String.self, forKey: .documentId)
    }

    func matches(_ original: SetJob) -> Bool {
        let states = ["WAITING_SIGNATURE", "SUBMITTING", "SUBMITTED", "PROCESSING", "VERIFIED", "REJECTED",
                      "UNKNOWN", "BLOCKED", "CHECK_REQUIRED", "CANCELLED_LOCAL"]
        return states.contains(status) && job.schemaVersion == original.schemaVersion && job.id == original.id &&
            job.environment == original.environment && job.inn == original.inn && job.pg == original.pg &&
            job.template == original.template && job.setCode == original.setCode &&
            job.children.count == original.children.count && Set(job.children) == Set(original.children) &&
            (!["SUBMITTED", "PROCESSING"].contains(status) || !(documentId ?? "").isEmpty)
    }
}

struct HelperHTTPError: LocalizedError {
    let code: Int
    let detail: String?
    var jobMissing: Bool { code == 404 && detail == "Набор с этим UUID ещё не принят на ПК" }
    var errorDescription: String? {
        switch code {
        case 401, 403: return "Помощник отклонил подключение. Сверьте QR на ПК."
        case 404: return "Помощник пока не видит этот набор."
        default: return "Помощник вернул ошибку HTTP \(code). Проверьте очередь на ПК."
        }
    }
}

struct CatalogRecord: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let environment: String
    let inn: String
    let status: String
    let setCode: String
    let children: [String]
    let documentId: String?
    var sources: [String]? = nil
    var statusRu: String? = nil
    var matchedCodes: [String]? = nil
}

struct CatalogPage: Decodable {
    let items: [CatalogRecord]
    let cursor: String?
    let searched: [String]
    var revision: String? = nil
    var total: Int? = nil
    var devices: [CatalogSource]? = nil
    var unchanged: Bool? = nil
    var changed: Bool? = nil
}

struct CatalogSource: Codable, Identifiable, Sendable {
    let id: String
    let label: String
    let updated: Double
    let count: Int
}

struct CatalogSnapshot: Codable, Sendable {
    let helperPin: String
    let revision: String
    let downloadedAt: Date
    var devices: [CatalogSource]
    let entries: [CatalogRecord]
    var format = 1

    var cameraRevision: String { "\(helperPin):\(revision)" }

    func markingCodes() -> Set<String> {
        entries.reduce(into: Set<String>()) { codes, entry in
            codes.insert(entry.setCode)
            codes.formUnion(entry.children)
        }
    }

    func search(_ input: [String], cursor: String?) throws -> CatalogPage {
        var codes: [String] = []
        for raw in input {
            let text = raw.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "␝", with: "\u{1d}")
            if text.isEmpty { continue }
            if text.utf8.count == 13 && text.utf8.allSatisfy({ (33...126).contains($0) }) {
                if !codes.contains(text) { codes.append(text) }
            } else if let code = GS1.unit(text) {
                if !codes.contains(code) { codes.append(code) }
            } else { throw SetError("Проверьте Data Matrix или серийный номер пачки.") }
        }
        let targets = Set(codes)
        var found: [CatalogRecord] = []
        for var entry in entries where cursor.map({ entry.id > $0 }) ?? true {
            if !targets.isEmpty {
                let keys = Set(([entry.setCode] + entry.children).flatMap { [$0, String($0.dropFirst(18))] })
                let matches = codes.filter(keys.contains)
                guard !matches.isEmpty else { continue }
                entry.matchedCodes = matches
            }
            found.append(entry)
            if found.count == 26 { break }
        }
        let next = found.count > 25 ? found[24].id : nil
        return CatalogPage(items: Array(found.prefix(25)), cursor: next, searched: codes)
    }
}

func catalogCameraMark(_ code: String?, known: Set<String>?) -> CodeMark {
    guard let code, let known else { return .waiting }
    return known.contains(code) ? .rejected : .accepted
}

struct CatalogCameraIndex: Sendable {
    let snapshot: CatalogSnapshot
    private let codes: Set<String>

    init(_ snapshot: CatalogSnapshot) {
        self.snapshot = snapshot
        codes = snapshot.markingCodes()
    }

    func matching(helperPin: String?) -> Self? {
        snapshot.helperPin == helperPin?.lowercased() ? self : nil
    }

    func mark(_ code: String?) -> CodeMark { catalogCameraMark(code, known: codes) }
}

final class HelperClient {
    private let config: HelperConfig
    private let host: String
    private let port: Int
    private let session: URLSession

    init(_ config: HelperConfig) throws {
        try config.validate()
        guard let host = config.url.host, let port = config.url.port else { throw SetError("Неверный адрес помощника.") }
        self.config = config
        self.host = host
        self.port = port
        let transport = URLSessionConfiguration.ephemeral
        transport.timeoutIntervalForRequest = 12
        transport.timeoutIntervalForResource = 20
        transport.httpShouldSetCookies = false
        transport.tlsMinimumSupportedProtocolVersion = .TLSv12
        session = URLSession(configuration: transport, delegate: HelperTrust(host: host, port: port, pin: config.pin),
                             delegateQueue: nil)
    }

    deinit { session.invalidateAndCancel() }

    func ping() async throws {
        struct Ping: Decodable { let version: String; let signing: String }
        let data = try await request("/v1/ping")
        let result = try JSONDecoder().decode(Ping.self, from: data)
        guard !result.version.isEmpty, !result.signing.isEmpty else {
            throw SetError("Помощник вернул неполный ответ.")
        }
    }

    func status(_ job: SetJob) async throws -> HelperReply {
        guard UUID(uuidString: job.id) != nil else { throw SetError("Некорректный номер набора.") }
        let path = "/v1/jobs/" + job.id
        do { return try checked(await request(path), job) }
        catch let error as URLError where Self.connectionInterrupted(error) {
            return try checked(await request(path), job)
        }
    }

    func upload(_ job: SetJob) async throws -> HelperReply {
        let body = try JSONEncoder().encode(job)
        do {
            return try checked(await request("/v1/jobs", body: body), job)
        } catch let error as URLError where Self.connectionInterrupted(error) {
            return try await status(job)
        } catch is DecodingError {
            return try await status(job)
        } catch let error as HelperHTTPError where error.code >= 500 {
            return try await status(job)
        }
    }

    static func connectionInterrupted(_ error: URLError) -> Bool {
        [.timedOut, .networkConnectionLost, .cannotConnectToHost, .cannotFindHost, .notConnectedToInternet,
         .badServerResponse, .cannotParseResponse, .cannotDecodeRawData, .cannotDecodeContentData].contains(error.code)
    }

    func publishCatalog(device: String, label: String, items: [CatalogRecord]) async throws {
        struct Part: Encodable {
            let device: String, label: String, snapshot: String
            let part: Int, last: Bool, items: [CatalogRecord]
        }
        struct Receipt: Decodable { let part: Int; let complete: Bool }
        let generation = UUID().uuidString
        var pages: [[CatalogRecord]] = [[]]
        var packs = 0
        for item in items {
            if pages[pages.count - 1].count >= 200 || packs + item.children.count > 20_000 {
                pages.append([])
                packs = 0
            }
            pages[pages.count - 1].append(item)
            packs += item.children.count
        }
        for (part, page) in pages.enumerated() {
            let last = part == pages.count - 1
            let body = try JSONEncoder().encode(Part(device: device, label: label, snapshot: generation,
                part: part, last: last, items: page))
            let receipt = try JSONDecoder().decode(Receipt.self, from: await request("/v1/catalog/publish", body: body))
            guard receipt.part == part && receipt.complete == last else { throw SetError("ПК не подтвердил копию общей базы.") }
        }
    }

    func readCatalog(codes: [String], cursor: String?) async throws -> CatalogPage {
        struct Query: Encodable { let codes: [String]; let cursor: String? }
        let body = try JSONEncoder().encode(Query(codes: codes, cursor: cursor))
        let data = try await request("/v1/catalog/read", body: body)
        return try JSONDecoder().decode(CatalogPage.self, from: data)
    }

    func downloadCatalog(previous: CatalogSnapshot?) async throws -> CatalogSnapshot {
        struct Query: Encodable {
            let cursor: String?, revision: String?, knownRevision: String?
            let snapshot = true
        }
        func fetch(_ cursor: String?, _ revision: String?, _ known: String?) async throws -> CatalogPage {
            let body = try JSONEncoder().encode(Query(cursor: cursor, revision: revision, knownRevision: known))
            let data = try await request("/v1/catalog/read", body: body)
            return try JSONDecoder().decode(CatalogPage.self, from: data)
        }
        let previous = previous.flatMap { $0.helperPin == config.pin.lowercased() ? $0 : nil }
        let first = try await fetch(nil, nil, previous?.revision)
        guard let revision = first.revision, revision.range(of: "^[a-f0-9]{32}$", options: .regularExpression) != nil else {
            throw SetError("Для локальной копии обновите помощник до версии 1.3.7.")
        }
        guard let devices = first.devices else { throw SetError("Помощник не прислал список источников.") }
        if first.unchanged == true {
            guard var saved = previous, saved.revision == revision else { throw SetError("ПК вернул неизвестную версию общей базы.") }
            saved.devices = devices
            return saved
        }
        guard let count = first.total, (0...100_000).contains(count) else { throw SetError("Неверный размер общей базы.") }
        var entries: [CatalogRecord] = []
        entries.reserveCapacity(count)
        var page = first
        var lastID = ""
        while true {
            guard page.changed != true && page.revision == revision else {
                throw SetError("База на ПК изменилась во время загрузки. Повторю синхронизацию.")
            }
            for entry in page.items {
                guard entry.id > lastID, entries.count < count else { throw SetError("Порядок записей общей базы нарушен.") }
                entries.append(entry)
                lastID = entry.id
            }
            guard let next = page.cursor else { break }
            guard next == page.items.last?.id, entries.count < count else { throw SetError("Не удалось прочитать все страницы базы.") }
            page = try await fetch(next, revision, nil)
        }
        guard entries.count == count else { throw SetError("Полная копия не получена. Сохранена прежняя база.") }
        return CatalogSnapshot(helperPin: config.pin.lowercased(), revision: revision, downloadedAt: Date(),
                               devices: devices, entries: entries)
    }

    private func checked(_ data: Data, _ job: SetJob) throws -> HelperReply {
        let reply = try JSONDecoder().decode(HelperReply.self, from: data)
        guard reply.matches(job) else { throw SetError("Ответ ПК не совпадает с набором в очереди.") }
        return reply
    }

    private func request(_ path: String, body: Data? = nil) async throws -> Data {
        var parts = URLComponents()
        parts.scheme = "https"
        parts.host = host
        parts.port = port
        parts.path = path
        guard let url = parts.url else { throw SetError("Неверный адрес помощника.") }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.setValue("Bearer " + config.key, forHTTPHeaderField: "Authorization")
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, data.count <= 2 * 1024 * 1024 else {
            throw SetError("Помощник вернул некорректный ответ.")
        }
        guard (200..<300).contains(http.statusCode) else {
            struct Failure: Decodable { let error: String }
            let failure = try? JSONDecoder().decode(Failure.self, from: data)
            throw HelperHTTPError(code: http.statusCode, detail: failure?.error)
        }
        return data
    }
}
