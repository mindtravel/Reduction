import Foundation

extension PhoneStore {
    func phoneSettings() throws -> JSON {
        var values = state.configuration?.fields ?? [:]
        let current = try settings()
        for key in ["opencodeEnabled","opencodeWriteEnabled","opencodeSessionId"] { values.removeValue(forKey:key) }
        for (name,value) in current.fields where !["agentEngine","model","pcProject","opencodeEnabled","opencodeWriteEnabled","opencodeSessionId"].contains(name) {
            values[name] = value
        }
        let credentials = try modelKeys()
        let revision = JSON.string(state.settingsRevision ?? state.libraryID!)
        var models = values["roleModels"]?.fields ?? [:]
        var statuses: [String:JSON] = [:], revisions: [String:JSON] = [:]
        for role in ["assistant","orchestrator","worker"] {
            let configured = !(credentials[role]?.text ?? "").isEmpty
            let api = models[role]?["deepseek"] ?? .null
            let model = api["model"].text.isEmpty ? (role == "assistant" ? current["model"] : "deepseek-flash") : api["model"]
            models[role] = ["plugin":"deepseek","deepseek":["baseUrl":"https://api.deepseek.com","model":model,
                "key":.string(configured ? Self.maskedKey : "")]]
            revisions[role] = revision
            statuses[role] = ["role":.string(role),"configured":.bool(configured),"revision":revision,
                              "syncState":"local","confirmationState":"local","confirmedPeers":[],"pendingPeers":[],"conflictIds":[]]
        }
        values["roleModels"] = .object(models)
        values["settingsContext"] = ["libraryId":.string(state.libraryID!),"roleRevisions":.object(revisions)]
        values["modelSettings"] = ["scope":"personal_library","roles":.object(statuses)]
        return .object(values)
    }

    private func modelKeys() throws -> [String:JSON] {
        if let data = try secrets.read("role-keys") { return try JSON(data:data).fields }
        return ["assistant": .string(try apiKey())]
    }

    func assistantKey() throws -> String {
        let key = try modelKeys()["assistant"]?.text ?? ""
        return key.isEmpty ? try apiKey() : key
    }

    func voiceKey() throws -> String {
        let key = try apiKey()
        return key.isEmpty ? try assistantKey() : key
    }

    func savePhoneSettings(_ request: JSON, agent:JSON) throws -> JSON {
        let context = try phoneSettings()["settingsContext"]
        guard request["original"]["settingsContext"] == context else {
            return ["version":1,"ok":false,"code":"revision_conflict","message":"设置已更改，请重新打开。"]
        }
        let input = request["settings"]
        var config = input.fields
        var keys = try modelKeys()
        var models: [String:JSON] = [:]
        for role in ["assistant","orchestrator","worker"] {
            let profile = input["roleModels"][role]
            let api = profile["deepseek"]
            guard profile["plugin"].text == "deepseek",
                  ["","https://api.deepseek.com","https://api.deepseek.com/v1"].contains(api["baseUrl"].text),
                  case .string(let key) = api["key"] else {
                return ["version":1,"ok":false,"code":"invalid_settings","message":"iOS 本机对话支持 DeepSeek 官方地址。"]
            }
            if key != Self.maskedKey { keys[role] = .string(key.trimmed) }
            models[role] = ["deepseek":["model":api["model"]]]
        }
        config["roleModels"] = .object(models)
        for field in ["apiKey","settingsContext","modelSettings"] { config.removeValue(forKey:field) }
        var local = try settings().fields
        local["agentEngine"] = agent["agentEngine"]
        for key in Self.defaults.keys where input[key] != .null { local[key] = input[key] }
        for key in ["opencodeEnabled","opencodeWriteEnabled"] {
            guard case .bool = agent[key] else { throw ReductionError("子代理权限无效") }
            local[key] = agent[key]
        }
        local["model"] = models["assistant"]?["deepseek"]["model"]
        if local["model"]?.text.isEmpty != false { local["model"] = "deepseek-flash" }
        local["apiKey"] = input["apiKey"]
        if let path = input["agentDirectories"].values.first?["path"] { local["pcProject"] = path }
        let previous = try secrets.read("role-keys")
        try secrets.save(JSON.object(keys).data(), for:"role-keys")
        do {
            try saveSettings(.object(local), configuration: .object(config))
        } catch {
            try secrets.save(previous, for:"role-keys")
            throw error
        }
        return ["version":1,"ok":true,"settings":try phoneSettings()]
    }
}
