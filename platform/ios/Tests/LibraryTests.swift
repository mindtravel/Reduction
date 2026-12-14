import Foundation
import XCTest
@testable import Reduction

final class LibraryTests: XCTestCase {
    private let assets = Bundle.main.bundleURL.appendingPathComponent("WebAssets")
    private var root: URL { URL.cachesDirectory.appendingPathComponent("ReductionLibraryTests") }
    override func tearDownWithError() throws {
        if FileManager.default.fileExists(atPath:root.path) { try FileManager.default.removeItem(at:root) }
    }

    func testCardActions() throws {
        let store = try PhoneStore(directory:root)
        let text = try String(contentsOf:assets.appendingPathComponent("article/template.html"),encoding:.utf8)
        let content = try String(contentsOf:assets.appendingPathComponent("article/host.html"),encoding:.utf8)
        func request(_ action: String,_ fields: [String:JSON]) -> JSON {
            var values = fields
            values["action"] = .string(action)
            values["scope"] = .string(store.cardScope)
            values["operationId"] = .string(UUID().uuidString.lowercased())
            return .object(values)
        }
        func check(_ event:String,_ op:JSON,_ expected:String) throws -> JSON {
            let receipt = try store.writeCard(op)
            XCTAssertEqual(receipt["status"].text,expected)
            let reopened = try PhoneStore(directory:root)
            XCTAssertEqual(store.state,reopened.state)
            let state = reopened.state.cards.count == 1 ? "Live" : reopened.state.trash?.count == 1 ? "Trash" : "Empty"
            print("REDUCTION_CARD_TRACE \(event) \(state)")
            return receipt
        }
        let first = try check("IOS1",request("create",["path":"article/template.html","content":.string(text),"purpose":"文章模板"]),"created")
        let id = first["cardId"]
        let save = request("save",["cardId":id,"content":.string(content),"revision":first["revision"]])
        let update = try check("IOS2",save,"saved")
        _ = try check("IOS3",request("delete",["cardId":id,"revision":first["revision"]]),"version_conflict")
        XCTAssertEqual(try check("IOS4",save,"saved"),update)
        let moved = try check("IOS7",request("move",["cardId":id,"path":"article/host.html","revision":update["revision"]]),"moved")
        let other = try PhoneStore(directory:root.appendingPathComponent("Independent"))
        var wrong = request("delete",["cardId":id,"revision":moved["revision"]]).fields
        wrong["scope"] = .string(other.cardScope)
        _ = try check("IOS8",.object(wrong),"scope_changed")
        let deleted = try check("IOS5",request("delete",["cardId":id,"revision":moved["revision"]]),"deleted")
        let restored = try check("IOS6",request("restore",["trashId":deleted["trashId"]]),"restored")
        XCTAssertEqual(restored["cardId"],id)
        XCTAssertEqual(store.card(id.text)?.text,content)
        XCTAssertEqual(store.card(id.text)?.purpose,"文章模板")
    }

    func testFolderDeleteUsesOneReceipt() throws {
        let store = try PhoneStore(directory:root)
        for name in ["template.html","host.html"] {
            let file = assets.appendingPathComponent("article/"+name)
            try store.saveCard("article/"+name,purpose:"文章",content:String(contentsOf:file,encoding:.utf8))
        }
        let request:JSON = ["folder":"article","scope":.string(store.cardScope),"operationId":.string(UUID().uuidString)]
        var editing = request.fields
        editing["editing"] = "article/template.html"
        editing["operationId"] = .string(UUID().uuidString)
        XCTAssertEqual(try store.deleteFolder(.object(editing))["status"],"editing")
        XCTAssertEqual(store.state.cards.count,2)
        let deleted = try store.deleteFolder(request)
        XCTAssertEqual(deleted["count"].integer,2)
        XCTAssertEqual(try PhoneStore(directory:root).deleteFolder(request),deleted)
        XCTAssertEqual(store.state.trash?.count,2)
        XCTAssertTrue(store.state.cards.isEmpty)
    }

    func testRecurrenceBoundaries() throws {
        XCTAssertEqual(try MemoRepeat.weekdays.occurrence(from:"2026-12-12"),"2026-12-14")
        XCTAssertEqual(try MemoRepeat.monthly.occurrence(from:"2028-01-31",completing:"2028-01-31"),"2028-02-29")
        XCTAssertEqual(try MemoRepeat.daily.occurrence(from:"2026-12-31",completing:"2025-04-27"),"2027-01-01")
        XCTAssertEqual(try MemoRepeat.weekly.occurrence(from:"2026-12-14",completing:"2026-11-30"),"2026-12-21")
    }

    func testLegacyDirectoryUpgrade() throws {
        let initial = try PhoneStore(directory:root)
        let file = assets.appendingPathComponent("article/template.html")
        let content = try String(contentsOf:file,encoding:.utf8)
        try initial.saveCard(file.lastPathComponent,purpose:"文章模板",content:content)
        var legacy = initial.state
        legacy.libraryID = nil
        legacy.cards[file.lastPathComponent]?.stableID = nil
        let data = try JSONEncoder().encode(legacy)
        let old = root.appendingPathComponent("previous")
        try FileManager.default.createDirectory(at:old,withIntermediateDirectories:true)
        try data.write(to:old.appendingPathComponent("reduction.json"))
        let upgraded = try PhoneStore(directory:old)
        let id = try XCTUnwrap(upgraded.card(file.lastPathComponent)?.stableID)
        let reopened = try PhoneStore(directory:old)
        XCTAssertEqual(reopened.card(id)?.text,content)
        XCTAssertEqual(reopened.cardScope,upgraded.cardScope)
        XCTAssertEqual(try Data(contentsOf:old.appendingPathComponent("reduction-before-beta.json")),data)
    }

    #if targetEnvironment(simulator)
    @MainActor
    func testDesktopExchange() async throws {
        let send: LibraryChannel.Send = { route, body in
            let url = URL(string:"http://127.0.0.1:18780"+route.rawValue)!
            var request = URLRequest(url:url,timeoutInterval:10)
            request.setValue("1",forHTTPHeaderField:"X-Reduction")
            request.setValue("application/json",forHTTPHeaderField:"Content-Type")
            if let body { request.httpMethod = "POST"; request.httpBody = try body.data() }
            let (data,response) = try await URLSession.shared.data(for:request)
            let code = (response as? HTTPURLResponse)?.statusCode
            guard code == 200 else { throw ReductionError("\(route.rawValue) HTTP \(code ?? 0)") }
            return try JSON(data:data)
        }
        let health: JSON
        do { health = try await send(.health,nil) }
        catch let error as URLError where error.code == .cannotConnectToHost {
            throw XCTSkip("完整联调请先运行 dev/checks/platform/ios/desktop.sh")
        }
        let library = health["library"].text
        let store = try PhoneStore(directory:root)
        let phone = digest(Data(store.cardScope.utf8))
        let paired = try await send(.pair,["phone":.string(phone),"library":.string(library)])
        let channel = try LibraryChannel(phone:phone,library:library,reply:paired,send:send)
        print("REDUCTION_CARD_TRACE LIB1 Paired")
        let asset = assets.appendingPathComponent("skins/handwritten_letter/letter-hand.woff2")
        let bytes = try Data(contentsOf:asset)
        let attachment = try store.stageFile([.string(asset.lastPathComponent),"font/woff2",.string(bytes.base64EncodedString())])
        let title = "Reduction/"+asset.lastPathComponent
        let text = "<!doctype html><html><body><a data-asset=\"a_\(attachment)\">\(asset.lastPathComponent)</a></body></html>"
        try store.saveCard(title,purpose:"应用字体",content:text)
        let id = try XCTUnwrap(store.card(title)?.id)
        let suggestion:JSON = ["id":.string(UUID().uuidString),"note":.string(asset.pathExtension),"quote":.string(asset.lastPathComponent)]
        let note = try store.suggestion("addCardSuggestion",[.string(id),.string(suggestion.encoded())])
        _ = try store.applyMemo(["action":"add","text":.string(title),"date":"明天","repeat":"每周"])
        let memo = try XCTUnwrap(store.state.memos.first)
        _ = try await store.exchangeLibrary(channel)
        XCTAssertEqual(store.state.replica?.acknowledged,1)
        XCTAssertEqual(store.card(id)?.text,text)
        print("REDUCTION_CARD_TRACE LIB2 Synced")
        func desktop(_ method:String, _ args:JSON = []) async throws -> JSON {
            var request = URLRequest(url:URL(string:"http://127.0.0.1:18780/bridge/"+method)!)
            request.httpMethod = "POST"
            request.setValue("1",forHTTPHeaderField:"X-Reduction")
            request.setValue("application/json",forHTTPHeaderField:"Content-Type")
            request.httpBody = try args.data()
            let (data,response) = try await URLSession.shared.data(for:request)
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw ReductionError(method) }
            return try JSON(data:data)["result"]
        }
        let actual = try await desktop("readCard",[.string(id)])
        XCTAssertEqual(actual.text,text)
        let icon = try Data(contentsOf:assets.appendingPathComponent("skin-logos/handwritten_letter.svg"))
        let key = try await desktop("stageCardAttachment",["handwritten_letter.svg","image/svg+xml",.string(icon.base64EncodedString())])
        let snapshot = try JSON(text:await desktop("cardEditorSnapshot",[.string(id)]).text)
        let document = text.replacingOccurrences(of:"</body>",with:"<img data-asset=\"a_\(key.text)\"></body>")
        let save: JSON = ["scope":snapshot["scope"],"action":"save","operationId":.string(UUID().uuidString.lowercased()),
                          "cardId":.string(id),"revision":snapshot["revision"],"content":.string(document)]
        let receipt = try JSON(text:await desktop("submitCardWrite",[.string(save.encoded())]).text)
        XCTAssertEqual(receipt["status"].text,"saved")
        let reader = try PhoneStore(directory:root)
        _ = try await reader.exchangeLibrary(channel)
        XCTAssertEqual(reader.card(id)?.text,document)
        XCTAssertEqual(try Data(contentsOf:XCTUnwrap(reader.mediaURL(key.text))),icon)
        XCTAssertEqual(reader.state.memos.first?.due,memo.due)
        XCTAssertEqual(reader.state.memos.first?.recurrence,.weekly)
        let done = try reader.memoDone(try XCTUnwrap(reader.state.memos.first?.id),done:true,today:XCTUnwrap(memo.due))
        XCTAssertFalse(done.done)
        XCTAssertEqual(done.due,try MemoDays.parse("七天后",referenceDate:XCTUnwrap(memo.due)))
        XCTAssertEqual(try Data(contentsOf:XCTUnwrap(reader.mediaURL(attachment))),bytes)
        XCTAssertEqual(try JSON(text:reader.suggestion("cardSuggestions",[.string(id)]).text)[0]["quote"],suggestion["quote"])
        XCTAssertEqual(try reader.suggestion("resolveCardSuggestion",[.string(id),note]),true)
        try reader.renameCard(title,to:"模板/"+asset.lastPathComponent)
        _ = try await reader.exchangeLibrary(channel)
        XCTAssertEqual(reader.card(id)?.name,"模板/"+asset.lastPathComponent)
        XCTAssertEqual(reader.state.cards.count,1)
        let notes = try await desktop("cardSuggestions",[.string(id)])
        XCTAssertTrue(try JSON(text:notes.text).values.isEmpty)
        print("REDUCTION_CARD_TRACE LIB3 Synced")
        XCTAssertThrowsError(try reader.checkLibrary(store.state.libraryID!))
        XCTAssertEqual(reader.state.replica?.acknowledged,3)
        print("REDUCTION_CARD_TRACE LIB4 Synced")
    }
    #endif
}
