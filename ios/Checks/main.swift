import Foundation

let boxGTIN = "04607010740016"
let packGTIN = "04607010740023"
let box = "01\(boxGTIN)21BOX0000000001"
let anotherBox = "01\(boxGTIN)21BOX0000000002"
let pack = "01\(packGTIN)21PAC0000000001"
let anotherPack = "01\(packGTIN)21PAC0000000002"

precondition(GS1.unit("]d2" + box + "\u{1d}93SYNTHETIC") == box)
precondition(GS1.unit("(01)\(boxGTIN)(21)BOX0000000001(93)SYNTHETIC") == box)
precondition(GS1.unit(box + "11unrecognized") == nil)
precondition(GS1.unit("01\(boxGTIN)21TOO-SHORT") == nil)
precondition(GS1.profileGTIN("https://example.invalid/01/\(boxGTIN)/21/example") == boxGTIN)
precondition(GS1.profileGTIN("https://example.invalid/01/\(boxGTIN)/01/\(packGTIN)") == nil)
precondition(GS1.profileGTIN("]d2\u{1D}\(box)<GS>93SYNTHETIC") == boxGTIN)
precondition(GS1.profileGTIN("\u{1D}]D2\u{1D}01\(boxGTIN)21long-serial-12345\u{1D}93SYNTHETIC") == boxGTIN)
precondition(GS1.profileGTIN("(01) \(boxGTIN) (21)ABC(93)SYNTHETIC") == boxGTIN)
precondition(GS1.profileGTIN("]E0\(boxGTIN.dropFirst())") == boxGTIN)
precondition(GS1.profileGTIN("96385074") == "00000096385074")
precondition(GS1.profileGTIN("036000291452") == "00036000291452")
precondition(GS1.profileGTIN("https://example.invalid/%30%31/\(boxGTIN.dropFirst())/21/TEST") == boxGTIN)
precondition(GS1.profileGTIN("01\(boxGTIN)99JUNK") == nil)
precondition(GS1.profileGTIN("01\(boxGTIN.dropLast())9" + "21SERIAL") == nil)
precondition(GS1.validINN("1234567894"))
precondition(!GS1.validINN("1234567890"))

let releaseList = Data("""
[
    {"tag_name":"v1.9.0","draft":false,"prerelease":false,"assets":[]},
    {"tag_name":"ios-v0.1.9","draft":false,"prerelease":false,
     "assets":[{"name":"CHZSets-iPhone-0.1.9-Xcode.zip","state":"uploaded"}]},
    {"tag_name":"ios-v0.1.10","draft":false,"prerelease":false,
     "assets":[{"name":"CHZSets-iPhone-0.1.10-Xcode.zip","state":"uploaded"}]},
    {"tag_name":"ios-v0.2.0","draft":false,"prerelease":true,
     "assets":[{"name":"CHZSets-iPhone-0.2.0-Xcode.zip","state":"uploaded"}]},
    {"tag_name":"ios-v0.3.0","draft":true,"prerelease":false,
     "assets":[{"name":"CHZSets-iPhone-0.3.0-Xcode.zip","state":"uploaded"}]},
    {"tag_name":"ios-v0.4.0","draft":false,"prerelease":false,
     "assets":[{"name":"CHZSets-iPhone-0.4.0-Xcode.zip","state":"new"}]}
]
""".utf8)
let latest = try IOSReleaseCheck.latest(from: releaseList)
precondition(latest == IOSReleaseVersion("0.1.10"))
precondition(latest.releaseURL.lastPathComponent == "ios-v0.1.10")
precondition((try? IOSReleaseCheck.latest(from: Data("[]".utf8))) == nil)

let template = SetTemplate(setGtin: boxGTIN, expected: [packGTIN: 1])
var collection = SetCollection(template: template)
precondition(collection.observe([pack], used: []) == [.waiting])
precondition(collection.observe([nil, pack, box, anotherPack, pack], used: []) ==
    [.waiting, .accepted, .accepted, .rejected, .rejected])
precondition(collection.complete && collection.children == [pack])
precondition(collection.observe([box, anotherBox], used: []).allSatisfy { $0 == .rejected })
precondition(!collection.complete && collection.conflict)
var next = SetCollection(template: template)
precondition(next.observe([box, pack], used: [box, pack]) == [.rejected, .rejected])
precondition(next.box == nil && next.children.isEmpty)

let profile = Profile(inn: "1234567894", title: "Проверочный профиль", environment: "sandbox", template: template)
try profile.validate()
let backup = try ProfileBackup(profiles: [profile], selectedIndex: 0).encode()
let decoded = try ProfileBackup.decode(backup)
precondition(decoded.profiles == [profile])
var envelope = try JSONSerialization.jsonObject(with: backup) as! [String: Any]
envelope["sha256"] = String(repeating: "0", count: 64)
let damaged = try JSONSerialization.data(withJSONObject: envelope)
precondition((try? ProfileBackup.decode(damaged)) == nil)

let config = HelperConfig(url: URL(string: "https://192.168.0.20:18765")!, key: String(repeating: "a", count: 32),
                          pin: String(repeating: "b", count: 64))
let encoded = try JSONEncoder().encode(config).base64EncodedString()
    .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
let paired = try HelperConfig.readQR("CZPAIR1:" + encoded)
precondition(paired == config)
let external = HelperConfig(url: URL(string: "https://192.0.2.30:18765")!, key: config.key, pin: config.pin)
precondition((try? external.validate()) == nil)

let job = SetJob(environment: profile.environment, inn: profile.inn, pg: profile.pg, template: template,
                 setCode: box, children: [pack])
let otherGTIN = "04607010740030"
var otherProfile = profile
otherProfile.title = "Другой профиль"
otherProfile.template.setGtin = otherGTIN
let otherProfileBox = "01\(otherGTIN)21BOX0000000003"
precondition(FirstBoxProfile.matching([pack, otherProfileBox], current: profile, profiles: [profile, otherProfile]) == [otherProfile])
precondition(FirstBoxProfile.matching([box, otherProfileBox], current: profile, profiles: [profile, otherProfile]).isEmpty)
var packAsBox = otherProfile
packAsBox.template = SetTemplate(setGtin: packGTIN, expected: [otherGTIN: 1])
precondition(FirstBoxProfile.matching([pack], current: profile, profiles: [packAsBox]).isEmpty)

let session = UUID()
let anotherSession = UUID()
let entry = QueueEntry(job: job, profileTitle: profile.title, created: Date(), sessionID: session)
let neighborJob = SetJob(environment: profile.environment, inn: profile.inn, pg: profile.pg, template: template,
                         setCode: anotherBox, children: [anotherPack])
let neighbor = QueueEntry(job: neighborJob, profileTitle: profile.title, created: Date(), sessionID: anotherSession)
let oldEntry = QueueEntry(job: neighborJob, profileTitle: profile.title, created: Date())
let oldJSON = try JSONEncoder().encode(oldEntry)
let restored = try JSONDecoder().decode(QueueEntry.self, from: oldJSON)
precondition(restored == oldEntry && restored.sessionID == nil)
let queue = [entry, neighbor]
let matching = try CollectedSetRemoval.matching("]d2" + box + "\u{1d}93SYNTHETIC", in: queue)
precondition(matching == [entry])
precondition((try? CollectedSetRemoval.matching(pack, in: queue)) == nil)
let smaller = try CollectedSetRemoval.removing(entry, from: queue)
precondition(smaller.count == queue.count - 1 && smaller == [neighbor])
precondition(smaller.filter { $0.sessionID == session }.count == queue.filter { $0.sessionID == session }.count - 1)
var attempted = entry
attempted.attempted = true
precondition((try? CollectedSetRemoval.removing(attempted, from: [attempted, neighbor])) == nil)
precondition((try? CollectedSetRemoval.removing(entry, from: [attempted, neighbor])) == nil)
var legacyAttempt = entry
legacyAttempt.helperPin = config.pin
precondition((try? CollectedSetRemoval.removing(legacyAttempt, from: [legacyAttempt])) == nil)
var transmitted = entry
transmitted.status = "WAITING_SIGNATURE"
precondition((try? CollectedSetRemoval.removing(transmitted, from: [transmitted])) == nil)
var response = try JSONSerialization.jsonObject(with: JSONEncoder().encode(job)) as! [String: Any]
response["status"] = "WAITING_SIGNATURE"
response["detail"] = "Набор принят на ПК"
response["documentId"] = NSNull()
let reply = try JSONDecoder().decode(HelperReply.self, from: JSONSerialization.data(withJSONObject: response))
precondition(reply.matches(job))
response["children"] = [anotherPack]
let mismatch = try JSONDecoder().decode(HelperReply.self, from: JSONSerialization.data(withJSONObject: response))
precondition(!mismatch.matches(job))
print("GS1, profile switching, collection, local deletion, session totals and helper checks passed.")

if CommandLine.arguments.count == 2 {
    let qrFile = URL(fileURLWithPath: CommandLine.arguments[1])
    let fixture = try HelperConfig.readQR(String(contentsOf: qrFile, encoding: .utf8))
    let client = try HelperClient(fixture)
    try await client.ping()
    do {
        _ = try await client.status(neighborJob)
        preconditionFailure("The helper found an unknown set")
    } catch let error as HelperHTTPError {
        precondition(error.jobMissing)
    }
    let accepted = try await client.upload(job)
    precondition(accepted.status == "WAITING_SIGNATURE")
    let stored = try await client.status(job)
    precondition(stored.job == accepted.job && stored.status == accepted.status)
    let local = CatalogRecord(id: neighborJob.id, environment: neighborJob.environment, inn: neighborJob.inn,
                              status: "LOCAL_READY", setCode: neighborJob.setCode, children: neighborJob.children, documentId: nil)
    try await client.publishCatalog(device: UUID().uuidString, label: "iPhone fixture", items: [local])
    let catalog = try await client.readCatalog(codes: [job.setCode, neighborJob.setCode], cursor: nil)
    precondition(catalog.items.contains { $0.id == accepted.job.id && $0.status == "WAITING_SIGNATURE" })
    precondition(catalog.items.contains { $0.id == local.id && $0.sources == ["iPhone fixture"] })
    let snapshot = try await client.downloadCatalog(previous: nil)
    precondition(snapshot.entries.count == 2 && snapshot.devices.count == 1)
    let offline = try snapshot.search([neighborJob.setCode], cursor: nil)
    precondition(offline.items.contains { $0.id == local.id && $0.matchedCodes == [neighborJob.setCode] })
    guard let foreignPack = neighborJob.children.first else { preconditionFailure("Missing fixture pack") }
    var cameraIndex: CatalogCameraIndex?
    precondition((cameraIndex?.mark(foreignPack) ?? .waiting) == .waiting)
    cameraIndex = CatalogCameraIndex(snapshot)
    precondition(cameraIndex?.matching(helperPin: fixture.pin.uppercased())?.mark(foreignPack) == .rejected)
    precondition(cameraIndex?.mark(neighborJob.setCode) == .rejected)
    let unknownPack = String(foreignPack.prefix(18)) + "UNKNOWN000001"
    precondition(GS1.unit(unknownPack) == unknownPack && cameraIndex?.mark(unknownPack) == .accepted)
    precondition(cameraIndex?.mark(nil) == .waiting)
    precondition(cameraIndex?.matching(helperPin: nil) == nil)
    let current = try await client.downloadCatalog(previous: snapshot)
    precondition(current.downloadedAt == snapshot.downloadedAt && current.entries == snapshot.entries)
    let wrongPin = HelperConfig(url: fixture.url, key: fixture.key, pin: String(repeating: "0", count: 64))
    precondition(cameraIndex?.matching(helperPin: wrongPin.pin) == nil)
    do {
        try await HelperClient(wrongPin).ping()
        preconditionFailure("The client accepted a certificate with the wrong pin")
    } catch let error as URLError {
        precondition(error.code == .cancelled || error.code == .serverCertificateUntrusted ||
            error.code == .secureConnectionFailed || error.code == .userAuthenticationRequired)
    }
    print("The client recovered a lost upload response. Shared catalog and certificate rejection checks passed.")
}
