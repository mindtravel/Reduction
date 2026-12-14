import CryptoKit
import Foundation

struct LibraryChannel {
    enum Route: String {
        case health = "/personal/health", pair = "/personal/pair", exchange = "/personal/exchange"
        case parts = "/personal/parts", control = "/control/exchange"
        var name: String {
            switch self {
            case .control: return "workspace-control-sealed-v1"
            case .parts: return "personal-original-v1"
            case .exchange: return "personal-catalog-v1"
            default: preconditionFailure()
            }
        }
    }
    typealias Send = @MainActor (Route, JSON?) async throws -> JSON
    let phone: String
    let library: String
    let identity: String
    private let key: SymmetricKey
    private let send: Send

    init(phone: String, library: String, reply: JSON, send: @escaping Send) throws {
        guard !library.isEmpty, phone.count == 64, reply["phone"].text == phone, reply["library"].text == library,
              let secret = Data(base64Encoded:reply["key"].text), secret.count == 32 else {
            throw ReductionError("电脑配对回执无效")
        }
        self.phone = phone
        self.library = library
        self.identity = digest(secret)
        self.key = SymmetricKey(data:secret)
        self.send = send
    }

    private func direction(_ route: Route, _ name: String) -> SymmetricKey {
        let input = Data("Reduction/\(route.name)/\(name)".utf8)
        return SymmetricKey(data:HMAC<SHA256>.authenticationCode(for:input,using:key))
    }

    @MainActor
    private func exchange(_ route: Route, _ request: JSON) async throws -> JSON {
        let aad = Data((library + "\u{0}" + phone).utf8)
        let box = try AES.GCM.seal(request.data(),using:direction(route,"phone"),authenticating:aad)
        let nonce = box.nonce.withUnsafeBytes { Data($0) }
        var body = (box.ciphertext + box.tag).base64EncodedString()
        if route == .parts { body = body.replacingOccurrences(of:"+",with:"-").replacingOccurrences(of:"/",with:"_") }
        let response = try await send(route, ["protocol":.string(route.name),"nonce":.string(nonce.base64EncodedString()),"body":.string(body)])
        try Task.checkCancellation()
        let raw = response["body"].text.replacingOccurrences(of:"-",with:"+").replacingOccurrences(of:"_",with:"/")
        guard response["protocol"].text == route.name, let iv = Data(base64Encoded: response["nonce"].text), iv.count == 12,
              let encrypted = Data(base64Encoded: raw), encrypted.count >= 16 else { throw ReductionError("电脑的加密回执不完整") }
        let reply = try AES.GCM.SealedBox(combined: iv + encrypted)
        let clear = try JSON(data:AES.GCM.open(reply,using:direction(route,"desktop"),authenticating:aad))
        guard clear["id"] == request["id"], case .object = clear["payload"] else { throw ReductionError("电脑回执与本次请求不符") }
        return clear["payload"]
    }

    @MainActor
    func transfer(_ sequence: Int, _ action: String, _ payload: JSON) async throws -> JSON {
        try await exchange(["read","write"].contains(action) ? .parts : .exchange, [
            "id":.string(UUID().uuidString.lowercased()),"sequence":.number(Double(sequence)),
            "action":.string(action),"payload":payload])
    }

    @MainActor
    func workspace(_ action: String, _ arguments: JSON) async throws -> JSON {
        let allowed: Set<String> = ["directory","topics","tasks","order","order-review-material","frozen-card-page",
            "task-original","report-page","detail","record","questions","chief-briefing","cancel","retry","resume","panel","answer"]
        guard allowed.contains(action), case .object = arguments else { throw ReductionError("手机不支持此工作区操作") }
        let query: JSON = ["protocol":"workspace-control-v1","operation":"task","credential":.string(identity),
                           "action":.string(action),"args":arguments]
        return try await exchange(.control, ["id":.string(UUID().uuidString.lowercased()),
            "expires":.number(Double(nowMilliseconds()+120000)), "payload":query])
    }
}
