import CryptoKit
import Foundation

struct RemovedCard: Codable, Equatable {
    let card: PhoneCard
    let deletedAt: Int
}

struct CardReceipt: Codable, Equatable {
    let signature: String
    let result: JSON
}

func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

extension PhoneCard {
    var id: String { stableID! }
    var revision: String {
        digest(Data([id, name, purpose, String(at), text].joined(separator: "\u{0}").utf8))
    }
}

extension PhoneStore {
    func suggestion(_ method: String, _ args: JSON) throws -> JSON {
        guard let card = card(args[0].text) else { throw ReductionError("找不到卡片") }
        let id = JSON.string(card.id)
        if method == "cardSuggestions" {
            let rows = (state.suggestions ?? [:]).filter { $0.value[0] == id && !$0.value[5].flag }
            let list: [JSON] = rows.sorted { $0.value[6].integer < $1.value[6].integer }.map { key, row in
                ["id":.string(key),"card":id,"quote":row[1],"before":row[2],"after":row[3],"note":row[4],"resolved":row[5],"updated":row[6]]
            }
            return .string(try JSON.array(list).encoded())
        }
        let time = JSON.number(Double(nowMilliseconds()))
        if method == "resolveCardSuggestion" {
            let key = args[1].text
            guard let row = state.suggestions?[key], row[0] == id else { return false }
            try change { $0.suggestions?[key] = [id,row[1],row[2],row[3],row[4],true,time] }
            return true
        }
        let item = try JSON(text:args[1].text)
        let key = item["id"].text
        guard UUID(uuidString:key) != nil, (1...2000).contains(item["note"].text.utf16.count),
              (1...2000).contains(item["quote"].text.utf16.count), item["before"].text.utf16.count <= 64,
              item["after"].text.utf16.count <= 64 else { throw ReductionError("建议内容无效") }
        let row: JSON = [id,item["quote"],.string(item["before"].text),.string(item["after"].text),item["note"],false,time]
        if let previous = state.suggestions?[key] {
            guard previous.values.prefix(5) == row.values.prefix(5) else { throw ReductionError("建议编号已占用") }
        } else {
            try change {
                if $0.suggestions == nil { $0.suggestions = [:] }
                $0.suggestions?[key] = row
            }
        }
        return .string(key)
    }

    func stageFile(_ args: JSON) throws -> String {
        let name = args[0].text
        guard !name.isEmpty, !name.contains("/"), !name.contains("\\"),
              let bytes = Data(base64Encoded: args[2].text), !bytes.isEmpty, bytes.count <= Self.maximumAttachment
        else { throw ReductionError("附件无效或超过 20 MB") }
        let id = UUID().uuidString.lowercased().replacingOccurrences(of:"-",with:"")
        let url = media.appendingPathComponent(id)
        try bytes.write(to:url,options:[.withoutOverwriting,.completeFileProtectionUntilFirstUserAuthentication])
        do {
            try change {
                if $0.attachments == nil { $0.attachments = [:] }
                $0.attachments?[id] = ["name":args[0],"type":args[1]]
            }
        } catch {
            try FileManager.default.removeItem(at:url)
            throw error
        }
        return id
    }

    func releaseFile(_ id: String) throws -> Bool {
        guard state.attachments?[id] != nil, let url = mediaURL(id),
              !state.cards.values.contains(where: { $0.text.contains(id) }),
              state.trash?.values.contains(where: { $0.card.text.contains(id) }) != true else { return false }
        try change { $0.attachments?.removeValue(forKey:id) }
        try FileManager.default.removeItem(at:url)
        return true
    }

    var cardScope: String { digest(Data(state.libraryID!.utf8)) }

    func card(_ reference: String) -> PhoneCard? {
        state.cards.values.first { $0.id == reference } ?? state.cards[reference]
    }

    func editorSnapshot(_ id: String) throws -> String {
        guard let row = card(id), !row.prompt else { return "" }
        return try JSON.object(["cardId": .string(row.id), "scope": .string(cardScope), "path": .string(row.name),
                                "revision": .string(row.revision), "content": .string(row.text)]).encoded()
    }

    func trashList() throws -> String {
        try JSON.array((state.trash ?? [:]).sorted { $0.value.deletedAt > $1.value.deletedAt }.map { key, value in
            ["trashId": .string(key), "id": .string(value.card.id), "path": .string(value.card.name),
             "deletedAt": .number(Double(value.deletedAt))]
        }).encoded()
    }

    func deleteFolder(_ request: JSON) throws -> JSON {
        var fields = request.fields
        fields["action"] = "delete-folder"
        return try writeCard(.object(fields))
    }

    func writeCard(_ request: JSON) throws -> JSON {
        let op = request["operationId"].text
        guard UUID(uuidString: op) != nil else { return ["status": "invalid"] }
        guard request["scope"].text == cardScope else { return ["status": "scope_changed"] }
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let signature = digest(try encoder.encode(request))
        if let prior = state.cardReceipts?[op] {
            return prior.signature == signature ? prior.result : ["status": "operation_conflict"]
        }
        var result: JSON = .null
        try change { next in
            result = try apply(request, to: &next)
            if next.cardReceipts == nil { next.cardReceipts = [:] }
            next.cardReceipts?[op] = CardReceipt(signature: signature, result: result)
        }
        return result
    }

    private func apply(_ request: JSON, to next: inout PhoneSnapshot) throws -> JSON {
        let action = request["action"].text
        let trashID = request["trashId"].text
        let now = nowMilliseconds()
        var row: PhoneCard
        var status: String
        switch action {
        case "delete-folder":
            guard let path = try? Self.cleanName(request["folder"].text),
                  !path.split(separator:"/").contains(where:{ $0 == "." || $0 == ".." }) else { return ["status":"invalid"] }
            func within(_ name:String) -> Bool { name == path || name.hasPrefix(path+"/") }
            guard !within(request["editing"].text) else { return ["status":"editing"] }
            let rows = next.cards.values.filter { within($0.name) }
            guard !Self.managedCards.contains(where:within), !rows.contains(where:\.prompt) else { return ["status":"locked"] }
            guard !rows.isEmpty else { return ["status":"not_found"] }
            var receipts: [JSON] = []
            for card in rows {
                let deletion:JSON = ["action":"delete","cardId":.string(card.id),"revision":.string(card.revision)]
                let receipt = try apply(deletion,to:&next)
                guard receipt["status"].text == "deleted" else { throw ReductionError("文件夹已发生变化，删除已取消") }
                receipts.append(receipt)
            }
            return ["status":"deleted-folder","folder":.string(path),"count":.number(Double(rows.count)),
                    "cardIds":.array(receipts.map { $0["cardId"] }),"trashIds":.array(receipts.map { $0["trashId"] })]
        case "create":
            row = PhoneCard(name: "", text: "", purpose: "", prompt: false, at: now, stableID: UUID().uuidString.lowercased())
            status = "created"
        case "restore":
            guard let removed = next.trash?[trashID] else { return ["status": "not_found"] }
            row = removed.card
            status = "restored"
        case "move", "save", "delete":
            guard let existing = next.cards.values.first(where: { $0.id == request["cardId"].text }) else {
                return ["status": "not_found"]
            }
            guard !existing.prompt else { return ["status": "invalid"] }
            guard existing.revision == request["revision"].text else { return ["status": "version_conflict"] }
            row = existing
            status = action == "move" ? "moved" : "saved"
        default: return ["status": "invalid"]
        }
        let at = max(now, row.at + 1)
        if action == "delete" {
            let key = UUID().uuidString.lowercased()
            if next.trash == nil { next.trash = [:] }
            next.trash?[key] = RemovedCard(card: row, deletedAt: at)
            next.cards.removeValue(forKey: row.name)
            next.cardDeletions[row.name] = at
            return ["status": "deleted", "cardId": .string(row.id), "path": .string(row.name), "trashId": .string(key)]
        }
        let raw = request.fields["path"] ?? .string(row.name)
        guard let path = try? Self.cleanName(raw.text), !Self.managedCards.contains(path),
              !path.split(separator: "/").contains(where: { $0 == "." || $0 == ".." }) else { return ["status": "invalid"] }
        if action == "save" || action == "create" {
            guard case .string(let content) = request["content"] else { return ["status": "invalid"] }
            if content.utf16.count > 60_000 { return ["status": "limit"] }
            try validateContent(content)
            row.text = content
            if case .string(let purpose) = request["purpose"] { row.purpose = Self.cleanPurpose(purpose) }
        }
        if let occupied = next.cards[path], occupied.id != row.id {
            guard action == "save" else { return ["status": "path_conflict"] }
            status = "saved-move-rejected"
        } else {
            if path != row.name && action != "create" && action != "restore" {
                next.cards.removeValue(forKey: row.name)
                next.cardDeletions[row.name] = at
            }
            row.name = path
        }
        if action == "restore" { next.trash?.removeValue(forKey: trashID) }
        row.at = max(at, (next.cardDeletions[row.name] ?? 0) + 1)
        next.cards[row.name] = row
        next.cardDeletions.removeValue(forKey: row.name)
        return ["status": .string(status), "cardId": .string(row.id), "path": .string(row.name),
                "revision": .string(row.revision), "attachmentIds": .array(Self.references(row.text).map(JSON.string))]
    }
}
