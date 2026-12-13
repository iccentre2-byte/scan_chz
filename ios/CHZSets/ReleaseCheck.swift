import Foundation

struct IOSReleaseVersion: Comparable, CustomStringConvertible {
    let major: Int
    let minor: Int
    let patch: Int

    init?(_ value: String) {
        let parts = value.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, parts.allSatisfy({ part in
            !part.isEmpty && part.utf8.allSatisfy { (48...57).contains($0) }
        }), let major = Int(parts[0]), let minor = Int(parts[1]), let patch = Int(parts[2]) else { return nil }
        self.major = major
        self.minor = minor
        self.patch = patch
    }

    var description: String { "\(major).\(minor).\(patch)" }

    static func < (lhs: Self, rhs: Self) -> Bool {
        (lhs.major, lhs.minor, lhs.patch) < (rhs.major, rhs.minor, rhs.patch)
    }

    var releaseURL: URL {
        URL(string: "https://github.com/iccentre2-byte/scan_chz/releases/tag/ios-v\(self)")!
    }
}

enum IOSReleaseCheck {
    private struct Release: Decodable {
        struct Asset: Decodable {
            let name: String
            let state: String
        }

        let tag_name: String
        let draft: Bool
        let prerelease: Bool
        let assets: [Asset]
    }

    static func latest(from data: Data) throws -> IOSReleaseVersion {
        let releases = try JSONDecoder().decode([Release].self, from: data)
        let versions = releases.compactMap { release -> IOSReleaseVersion? in
            guard !release.draft, !release.prerelease, release.tag_name.hasPrefix("ios-v"),
                  let version = IOSReleaseVersion(String(release.tag_name.dropFirst(5))),
                  release.tag_name == "ios-v\(version)",
                  release.assets.contains(where: {
                      $0.state == "uploaded" && $0.name == "CHZSets-iPhone-\(version)-Xcode.zip"
                  }) else { return nil }
            return version
        }
        guard let latest = versions.max() else { throw SetError("GitHub не вернул готовый выпуск для iPhone.") }
        return latest
    }

    static func fetch() async throws -> IOSReleaseVersion {
        let endpoint = URL(string: "https://api.github.com/repos/iccentre2-byte/scan_chz/releases?per_page=100")!
        var request = URLRequest(url: endpoint, timeoutInterval: 15)
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let reply = response as? HTTPURLResponse, reply.statusCode == 200 else {
            throw SetError("GitHub временно недоступен. Повторите проверку позже.")
        }
        return try latest(from: data)
    }
}
