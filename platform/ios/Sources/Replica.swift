import Foundation
import UniformTypeIdentifiers

// 与 runtime/api/CanonicalJson.typedDigest 使用同一组类型标记和大端整数。
private extension JSON {
    func fingerprint() throws -> JSON {
        var data = Data()
        func integer<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.bigEndian) { data.append(contentsOf:$0) }
        }
        func append(_ value: JSON) throws {
            switch value {
            case .null: data.append(0)
            case .bool(let b): data.append(1); data.append(b ? 1 : 0)
            case .number(let v):
                guard let n = Int64(exactly:v) else { throw ReductionError("个人库整数无效") }
                data.append(2); integer(n)
            case .string(let s):
                data.append(3); integer(Int32(s.utf8.count)); data.append(contentsOf:s.utf8)
            case .array(let items):
                data.append(4); integer(Int32(items.count))
                for item in items { try append(item) }
            case .object: throw ReductionError("个人库记录类型无效")
            }
        }
        try append(self)
        return .string(digest(data))
    }
}

struct Replica: Codable, Equatable {
    let library: String
    let identity: String
    var sequence = 0
    var acknowledged = 0
    var baseline: [String:JSON] = [:]
    var sharing: JSON = [["个人","实验室"],["Reduction"],["个人知识库","模板","资料"],[],[]]
    var cardIDs: Set<String> = []
    var references: [String:[JSON]] = [:]
    var seenHistory: Set<String> = []

    static func rows(_ catalog: JSON, _ key: String) throws -> [(String,JSON)] {
        guard case .array(let rows) = catalog[key] else { throw ReductionError("电脑未返回完整的个人库") }
        var keys = Set<String>()
        return try rows.map { pair in
            let id = pair[0].text
            guard !id.isEmpty, pair.values.count == 2, keys.insert(id).inserted else { throw ReductionError("个人库编号重复或为空") }
            return (id,pair[1])
        }
    }

    mutating func confirm(_ catalog: JSON) throws {
        baseline = [:]
        cardIDs = []
        references = [:]
        seenHistory = []
        for kind in ["card","memo","message","suggestion"] {
            for (id,row) in try Self.rows(catalog, kind+"s") {
                baseline[kind+"/"+id] = try row.fingerprint()
                if kind == "card" {
                    cardIDs.insert(id)
                    if row != .null {
                        baseline["card-content/"+id] = try JSON.array(Array(row.values.prefix(4))).fingerprint()
                        baseline["card-files/"+id] = try row[5].fingerprint()
                        references["card/"+id] = row[5].values
                    }
                }
                if kind == "message" {
                    seenHistory.insert(id)
                    references["message/"+id] = row[3].values
                }
            }
        }
        sharing = catalog["sharing"]
        for (i,group) in ["privateRoots","annotatedRoots","publicRoots","publicCards","privateCards"].enumerated() {
            for member in sharing[i].values { baseline["sharing/"+group+"/"+member.text] = try JSON.bool(true).fingerprint() }
        }
        acknowledged = sequence
    }
}

@MainActor
extension PhoneStore {
    func checkLibrary(_ library: String) throws {
        if let replica = state.replica, replica.library != library { throw ReductionError("当前手机已配对另一份个人库") }
    }

    func exchangeLibrary(_ channel: LibraryChannel) async throws -> Bool {
        try checkLibrary(channel.library)
        var replica = state.replica ?? Replica(library:channel.library,identity:channel.identity)
        guard replica.identity == channel.identity else { throw ReductionError("配对身份发生变化，已暂停同步") }
        replica.sequence += 1
        try change { $0.replica = replica }
        let before = state
        let seq = replica.sequence
        var originals: [String:URL] = [:]
        func attachments(_ key: String, _ text: String) throws -> JSON {
            let previous = replica.references[key] ?? []
            var refs = previous
            for id in Self.references(text) where !refs.contains(where: { $0[0].text == id }) {
                guard let url = mediaURL(id) else { throw ReductionError("缺少卡片原件，已暂停同步") }
                let info = before.attachments?[id]
                let filename = info?["name"].text ?? id
                let type = info?["type"].text ?? UTType(filenameExtension:url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
                let hash = digest(try Data(contentsOf:url))
                refs.append([.string(id),.string(filename),.string(type.isEmpty ? "application/octet-stream" : type),.string(hash)])
            }
            for ref in refs {
                guard let url = mediaURL(ref[0].text) else { throw ReductionError("缺少已同步的原件") }
                originals[ref[3].text] = url
            }
            return .array(refs)
        }
        var cards: [JSON] = []
        for row in before.cards.values {
            let path = row.name.components(separatedBy:"/")
            let refs = try attachments("card/"+row.id,row.text)
            cards.append([.string(row.id),[.string(path.last!),.string(path.dropLast().joined(separator:"/")),
                .string(row.text),.string(row.purpose),.number(Double(row.at)),refs]])
        }
        for id in replica.cardIDs.subtracting(before.cards.values.map(\.id)) { cards.append([.string(id),.null]) }
        var memos: [JSON] = before.memos.map { m in
            var fields: [JSON] = [.string(m.text),m.due.map(JSON.string) ?? .null,m.part.map(JSON.string) ?? .null,
                .bool(m.done),.number(Double(m.createdAt)),.number(Double(m.doneAt)),.number(Double(m.updatedAt))]
            if let rule = m.recurrence { fields.append(.string(rule.rawValue)) }
            return [.string(m.uid),.array(fields)]
        }
        for uid in before.memoDeletions.keys where !before.memos.contains(where: { $0.uid == uid }) {
            memos.append([.string(uid),.null])
        }
        var messages: [JSON] = []
        for line in before.history {
            let media = (before.chatAttachments?[line.id] ?? []).map { "media:"+$0 }.joined(separator:" ")
            let refs = try attachments("message/"+line.id,media)
            messages.append([.string(line.id),[.string(line.role),.string(line.content),.number(Double(line.at)),refs]])
        }
        for id in before.clearedMessageIDs ?? [] { messages.append([.string(id),.null]) }
        let suggestions: [JSON] = (before.suggestions ?? [:]).map { [.string($0.key),$0.value] }
        let catalog: JSON = ["library":.string(channel.library),"cards":.array(cards),"memos":.array(memos),
            "messages":.array(messages),"suggestions":.array(suggestions),"preferences":[.null,.null],"sharing":replica.sharing,"conflicts":.object([:])]
        let offer = try await channel.transfer(seq,"offer",["hashes":.array(originals.keys.map(JSON.string))])
        let chunk = 49152
        for (hash,offset) in offer["missing"].fields {
            guard let url = originals[hash] else { throw ReductionError("电脑请求了未声明的原件") }
            let bytes = try Data(contentsOf:url)
            guard digest(bytes) == hash else { throw ReductionError("本机原件已改变") }
            var first = offset.integer
            repeat {
                guard (0...bytes.count/chunk).contains(first) else { throw ReductionError("原件起始位置无效") }
                let end = min(bytes.count,(first+16)*chunk)
                let parts: [JSON] = stride(from:first*chunk,to:end,by:chunk).map { index in
                    .string(bytes[index..<min(end,index+chunk)].base64EncodedString().replacingOccurrences(of:"/",with:"_"))
                }
                let page: JSON = ["first":.number(Double(first)),"parts":.array(parts),"end":.bool(end == bytes.count)]
                let reply = try await channel.transfer(seq,"write",["hash":.string(hash),"page":page])
                first += parts.count
                guard reply["valid"].flag, reply["next"].integer == first else { throw ReductionError("电脑未确认原件") }
            } while first*chunk < bytes.count
        }
        let request: JSON = ["protocol":"personal-library-v3","peer":.string(channel.phone),"sequence":.number(Double(seq)),
            "ack":.number(Double(replica.acknowledged)),"base":.object(replica.baseline),"snapshot":catalog,
            "modelSettings":["version":2,"roles":.object([:]),"conflicts":.object([:]),"resolved":.object([:])],"modelBase":.object([:])]
        let result = try await channel.transfer(seq,"commit",request)
        let remote = result["snapshot"]
        guard result["peer"].text == channel.phone, result["sequence"].integer == seq,
              result["protocol"].text == "personal-library-v3",remote["library"].text == channel.library,
              remote["sharing"].values.count == 5 else { throw ReductionError("个人库回执不匹配") }
        try replica.confirm(remote)
        var incoming = before
        for ref in replica.references.values.joined() {
            let id = ref[0].text, hash = ref[3].text
            guard Self.isMediaID(id), hash.count == 64 else { throw ReductionError("附件编号无效") }
            if let file = mediaURL(id) {
                guard digest(try Data(contentsOf:file)) == hash else { throw ReductionError("同名原件内容不一致") }
            } else {
                var bytes = Data(), first = 0
                while true {
                    let page = try await channel.transfer(seq,"read",["hash":.string(hash),"first":.number(Double(first))])
                    guard page["first"].integer == first, !page["parts"].values.isEmpty || page["end"].flag else {
                        throw ReductionError("原件分页不完整")
                    }
                    for part in page["parts"].values {
                        guard let data = Data(base64Encoded:part.text.replacingOccurrences(of:"_",with:"/")),
                              bytes.count + data.count <= Self.maximumAttachment else { throw ReductionError("原件无效或超过 20 MB") }
                        bytes.append(data)
                        first += 1
                    }
                    if page["end"].flag { break }
                }
                guard digest(bytes) == hash else { throw ReductionError("原件内容校验失败") }
                try bytes.write(to:media.appendingPathComponent(id),options:[.withoutOverwriting,.completeFileProtectionUntilFirstUserAuthentication])
            }
            if incoming.attachments == nil { incoming.attachments = [:] }
            incoming.attachments?[id] = ["name":ref[1],"type":ref[2]]
        }
        let existing = Dictionary(uniqueKeysWithValues:before.cards.values.map { ($0.id,$0) })
        incoming.cards = [:]
        for (id,row) in try Replica.rows(remote,"cards") where row != .null {
            let path = row[1].text.isEmpty ? row[0].text : row[1].text+"/"+row[0].text
            guard !path.isEmpty, row.values.count == 6 else { throw ReductionError("卡片格式无效") }
            var name = path, suffix = 1
            while incoming.cards[name] != nil || Self.managedCards.contains(name) {
                suffix += 1
                name = path+" (\(suffix))"
            }
            incoming.cards[name] = PhoneCard(name:name,text:row[2].text,purpose:row[3].text,prompt:existing[id]?.prompt ?? false,
                                           at:row[4].integer,stableID:id)
        }
        incoming.memos = []
        for (id,row) in try Replica.rows(remote,"memos") where row != .null {
            guard (7...8).contains(row.values.count) else { throw ReductionError("电脑待办格式不兼容") }
            let rule = row.values.count == 8 ? try JSONDecoder().decode(MemoRepeat.self,from:row[7].data()) : nil
            let local = before.memos.first { $0.uid == id }
            if local == nil { incoming.nextMemo += 1 }
            incoming.memos.append(PhoneMemo(id:local?.id ?? incoming.nextMemo-1,uid:id,text:row[0].text,
                due:row[1] == .null ? nil : row[1].text,part:row[2] == .null ? nil : row[2].text,done:row[3].flag,
                createdAt:row[4].integer,updatedAt:row[6].integer,doneAt:row[5].integer,remindedOn:local?.remindedOn ?? "",recurrence:rule))
            incoming.memoDeletions.removeValue(forKey:id)
        }
        incoming.memos.sort { $0.id < $1.id }
        incoming.suggestions = Dictionary(uniqueKeysWithValues:try Replica.rows(remote,"suggestions"))
        incoming.clearedMessageIDs = nil
        var history: [HistoryLine] = []
        for (id,row) in try Replica.rows(remote,"messages") where row != .null && row[2].integer > before.historyClearedAt {
            history.append(HistoryLine(id:id,role:row[0].text,content:row[1].text,at:row[2].integer,
                referenceDate:before.history.first { $0.id == id }?.referenceDate))
        }
        incoming.history = Array(history.sorted { ($0.at,$0.id) < ($1.at,$1.id) }.suffix(100))
        guard state == before else { throw ReductionError("正在编辑，稍后继续同步") }
        let changed = incoming != before
        incoming.replica = replica
        try change { $0 = incoming }
        return changed
    }
}
