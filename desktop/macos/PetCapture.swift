import Foundation

/// 桌宠和面板共用桌面服务的录音协议。每次按键只注册一个所有者，松开时只提交一次。
@MainActor
final class PetCapture {
    private let service: LocalService
    private let owner = UUID().uuidString.lowercased()
    private let id = UUID().uuidString.lowercased()
    private var credentials: [String: String] = [:]
    private var sequence = 0
    private var decision: String?
    private var listening = false
    private var wake: CheckedContinuation<Void, Never>?
    private var renewal: Task<Void, Never>?

    init(service: LocalService) { self.service = service }

    func finish(cancel: Bool) {
        decision = cancel || !listening ? "Discard" : "PrepareSend"
        resume()
    }

    private func resume() {
        wake?.resume()
        wake = nil
    }

    func record(dictation: Bool, onReady: () -> Void) async throws {
        let registration = try await post("owners", ["protocol": 2, "ownerId": owner, "kind": "Pet"])
        guard let token = registration["token"] as? String, let epoch = registration["epoch"] as? String else {
            throw CaptureError("录音服务返回了无效的连接信息。")
        }
        credentials = ["token": token, "epoch": epoch]
        do {
            if decision == nil {
                let response = try await command("Begin", fields: ["source": "HostMicrophone",
                                                                    "purpose": dictation ? "Dictation" : "Chat"])
                try await wait(for: "Recording", response: response)
                if decision == nil {
                    listening = true
                    onReady()
                    try await hold()
                }
                listening = false
                if decision == "PrepareSend" {
                    try await wait(for: "Released", response: command("PrepareSend"))
                    _ = try await command("CommitSend")
                } else {
                    _ = try await command("Discard")
                }
            }
        } catch {
            // 即使提交结果因断线未知，也只释放同一位所有者。
            do { _ = try await command("CloseOwner") }
            catch { NSLog("Reduction: 录音连接关闭未确认，将由服务在租期结束时释放") }
            throw error
        }
        _ = try await command("CloseOwner")
    }

    private func hold() async throws {
        while decision == nil {
            await withCheckedContinuation { continuation in
                wake = continuation
                renewal = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(1))
                    if !Task.isCancelled { self?.resume() }
                }
            }
            renewal?.cancel()
            renewal = nil
            if decision == nil {
                let current = try await renew()
                guard current["state"] as? String == "Recording" else { throw CaptureError("录音已中断。") }
            }
        }
    }

    private func wait(for state: String, response: [String: Any]) async throws {
        var current = response["capture"] as? [String: Any] ?? [:]
        let deadline = ContinuousClock.now + .seconds(5)
        while current["state"] as? String != state {
            if state == "Recording" && decision != nil { return }
            guard ContinuousClock.now < deadline, current["state"] as? String != "ReleaseFailed",
                  current["decision"] as? String != "Discarded" else {
                throw CaptureError("录音设备未就绪，请检查麦克风。")
            }
            try await Task.sleep(for: .milliseconds(80))
            current = try await renew()
        }
    }

    private func renew() async throws -> [String: Any] {
        let result = try await post("owners/\(owner)/renew", credentials)
        guard let captures = result["captures"] as? [[String: Any]],
              let current = captures.first(where: { $0["id"] as? String == id }) else {
            throw CaptureError("录音连接已结束。")
        }
        return current
    }

    private func command(_ action: String, fields: [String: Any] = [:]) async throws -> [String: Any] {
        sequence += 1
        var body: [String: Any] = credentials
        body["ownerId"] = owner
        body["commandId"] = UUID().uuidString.lowercased()
        body["sequence"] = sequence
        body["action"] = action
        if action != "CloseOwner" { body["captureId"] = id }
        body.merge(fields) { _, new in new }
        return try await post("commands", body)
    }

    private func post(_ route: String, _ object: [String: Any]) async throws -> [String: Any] {
        var request = URLRequest(url: service.url.appendingPathComponent("capture/v2/" + route), timeoutInterval: 3)
        request.httpMethod = "POST"
        request.setValue("1", forHTTPHeaderField: "X-Reduction")
        request.setValue(service.microphoneToken, forHTTPHeaderField: "X-Reduction-Microphone")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: object)
        let (data, reply) = try await URLSession.shared.data(for: request)
        guard let result = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              (reply as? HTTPURLResponse)?.statusCode == 200 else {
            throw CaptureError("录音服务未能完成操作，请检查设备和语音设置。")
        }
        return result
    }

    private struct CaptureError: LocalizedError {
        let errorDescription: String?
        init(_ text: String) { errorDescription = text }
    }
}
