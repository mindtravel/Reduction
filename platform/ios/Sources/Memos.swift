import Foundation
import OSLog
import UserNotifications

enum MemoRepeat: String, Codable, CaseIterable {
    case daily = "DAILY", weekdays = "WEEKDAYS", weekly = "WEEKLY", monthly = "MONTHLY"

    var label: String {
        switch self {
        case .daily: return "每天"
        case .weekdays: return "工作日"
        case .weekly: return "每周"
        case .monthly: return "每月"
        }
    }

    static func parse(_ raw:String) throws -> Self? {
        if raw.isEmpty || raw.lowercased() == "none" { return nil }
        guard let rule = allCases.first(where: { $0.label == raw || $0.rawValue == raw.uppercased() }) else {
            throw ReductionError("不支持的待办周期")
        }
        return rule
    }

    func occurrence(from today:String, completing due:String? = nil) throws -> String {
        guard let current = MemoDays.date(today), let original = MemoDays.date(due ?? today) else {
            throw ReductionError("周期待办日期无效")
        }
        let cal = Calendar(identifier:.gregorian)
        var day = current
        if due != nil {
            guard let tomorrow = cal.date(byAdding:.day,value:1,to:current) else { throw ReductionError("日期越界") }
            day = tomorrow
        }
        for _ in 0...31 {
            let weekday = cal.component(.weekday,from:day)
            switch self {
            case .daily: return MemoDays.name(day)
            case .weekdays where (2...6).contains(weekday): return MemoDays.name(day)
            case .weekly where weekday == cal.component(.weekday,from:original): return MemoDays.name(day)
            case .monthly:
                guard let days = cal.range(of:.day,in:.month,for:day) else { throw ReductionError("月份无效") }
                if cal.component(.day,from:day) == min(days.count,cal.component(.day,from:original)) { return MemoDays.name(day) }
            default: break
            }
            guard let next = cal.date(byAdding:.day,value:1,to:day) else { throw ReductionError("日期越界") }
            day = next
        }
        throw ReductionError("无法计算下次待办日期")
    }
}

enum MemoDays {
    static let parts = ["EARLY": "早上", "MORNING": "上午", "AFTERNOON": "下午", "EVENING": "晚上"]

    private static func formatter(timeZone: TimeZone) -> DateFormatter {
        let date = DateFormatter()
        date.locale = Locale(identifier: "en_US_POSIX")
        date.calendar = Calendar(identifier: .gregorian)
        date.timeZone = timeZone
        date.dateFormat = "yyyy-MM-dd"
        return date
    }

    static func name(_ date: Date = Date(), timeZone: TimeZone = .current) -> String {
        formatter(timeZone: timeZone).string(from: date)
    }

    static func date(_ name: String, timeZone: TimeZone = .current) -> Date? {
        let format = formatter(timeZone: timeZone)
        guard let day = format.date(from: name), format.string(from: day) == name else { return nil }
        return day
    }

    static func parse(_ raw: String, referenceDate: String = name()) throws -> String? {
        let value = raw.trimmed
        if value.isEmpty || value.lowercased() == "empty" { return nil }
        if let day = RelativeDates.dayOf(value, referenceDate: referenceDate) { return day }
        guard date(value) != nil else { throw ReductionError("请用 yyyy-MM-dd 指定待办日期") }
        return value
    }

    static func part(_ raw: String) throws -> String? {
        let value = raw.trimmed
        if value.isEmpty || value == "none" { return nil }
        if parts[value.uppercased()] != nil { return value.uppercased() }
        guard let key = parts.first(where: { $0.value == value })?.key else { throw ReductionError("待办时段无效") }
        return key
    }

    static func label(_ memo: PhoneMemo, today: String? = nil) -> String {
        let part = memo.part.flatMap { parts[$0] } ?? ""
        guard let due = memo.due else { return part.isEmpty ? "没有标记时间" : part }
        let date = today.map { RelativeDates.display(due, relativeTo: $0) } ?? due
        return date + (part.isEmpty ? "" : " \(part)")
    }

    static func groups(_ memos: [PhoneMemo], today: String = name()) -> (today: [PhoneMemo], future: [PhoneMemo], undated: [PhoneMemo]) {
        let order = ["EARLY": 0, "MORNING": 1, "AFTERNOON": 2, "EVENING": 3]
        let sorted = memos.sorted {
            let asc = ($0.due ?? "9999", order[$0.part ?? "", default: 4], $0.id)
            let desc = ($1.due ?? "9999", order[$1.part ?? "", default: 4], $1.id)
            return asc < desc
        }
        return (sorted.filter { $0.due == today || (!$0.done && ($0.due.map { $0 < today } ?? false)) },
                sorted.filter { $0.due.map { $0 > today } ?? false }, sorted.filter { $0.due == nil })
    }
}

extension PhoneStore {
    func memoView(authorized: Bool) throws -> String {
        let now = MemoDays.name()
        let groups = MemoDays.groups(state.memos, today: now)
        func items(_ memos: [PhoneMemo]) -> JSON {
            .array(memos.map { memo in
                ["id": .number(Double(memo.id)), "text": .string(memo.text), "done": .bool(memo.done),
                 "due": .string(MemoDays.label(memo, today: now)), "part": .string(memo.part.flatMap { MemoDays.parts[$0] } ?? ""),
                 "repeat":.string(memo.recurrence?.label ?? ""),
                 "empty": .bool(memo.due == nil), "overdue": .bool(!memo.done && (memo.due.map { $0 < now } ?? false))]
            })
        }
        return try JSON.object(["today": items(groups.today), "future": items(groups.future), "undated": items(groups.undated),
                               "reminders": ["exact": true, "notify": .bool(authorized)]]).encoded()
    }

    func memoText(absoluteDates: Bool = false) -> String {
        let today = MemoDays.name()
        let groups = MemoDays.groups(state.memos, today: today)
        let title = absoluteDates ? "到期日截至 \(today)" : "今天"
        var sections = [(title, groups.today), ("未来", groups.future)]
        if absoluteDates || !groups.undated.isEmpty { sections.append(("没日期", groups.undated)) }
        return sections.map { title, memos in
            let lines = memos.map { memo in
                let label = MemoDays.label(memo, today: absoluteDates ? nil : today)
                let cycle = memo.recurrence.map { " · " + $0.label } ?? ""
                return "- #\(memo.id) \(memo.text) · \(label)\(cycle)\(memo.done ? " · 已完成" : "")"
            }
            return "# \(title)\n" + (lines.isEmpty ? "（没有）" : lines.joined(separator: "\n"))
        }.joined(separator: "\n\n")
    }

    @discardableResult
    func memoDone(_ id: Int, done: Bool, today:String = MemoDays.name()) throws -> PhoneMemo {
        guard let index = state.memos.firstIndex(where: { $0.id == id }) else { throw ReductionError("待办不存在") }
        try change { next in
            if let rule = next.memos[index].recurrence {
                guard done else { throw ReductionError("周期待办已排到下一次") }
                let due = next.memos[index].due ?? today
                next.memos[index].due = try rule.occurrence(from:today,completing:due)
                next.memos[index].done = false
                next.memos[index].doneAt = nowMilliseconds()
                next.memos[index].remindedOn = ""
                next.memos[index].updatedAt = max(nowMilliseconds(), next.memos[index].updatedAt + 1)
                return
            }
            next.memos[index].done = done
            next.memos[index].updatedAt = max(nowMilliseconds(), next.memos[index].updatedAt + 1)
            next.memos[index].doneAt = done ? next.memos[index].updatedAt : 0
        }
        return state.memos[index]
    }

    func applyMemo(_ args: JSON, referenceDate: String = MemoDays.name(), allowEditing: Bool = true) throws -> String {
        let action = args["action"].text
        if action == "list" { return memoText(absoluteDates: true) }
        if action == "add" {
            let text = args["text"].text.trimmed
            guard !text.isEmpty else { throw ReductionError("请填写待办内容") }
            let rule = try MemoRepeat.parse(args["repeat"].text.trimmed)
            let due = try MemoDays.parse(args["date"].text, referenceDate: referenceDate) ?? rule?.occurrence(from:referenceDate)
            let part = try MemoDays.part(args["part"].text)
            let at = nowMilliseconds()
            let id = state.nextMemo
            let memo = PhoneMemo(id: id, uid: UUID().uuidString, text: text, due: due, part: part,
                                 done: false, createdAt: at, updatedAt: at, recurrence:rule)
            try change {
                $0.memos.append(memo)
                $0.nextMemo += 1
            }
            return "已登记 #\(id) \(text) · \(MemoDays.label(memo))"
        }
        guard allowEditing else { throw SiriIssue.needsApp }
        let id = args["id"].integer == 0 ? Int(args["id"].text.trimmed) ?? 0 : args["id"].integer
        guard let index = state.memos.firstIndex(where: { $0.id == id }) else { throw ReductionError("待办 #\(id) 不存在") }
        switch action {
        case "done":
            let done = args["done"] != .bool(false) && args["done"].text.lowercased() != "false"
            let memo = try memoDone(id, done: done, today:referenceDate)
            if memo.recurrence != nil { return "已完成本次，下一次 #\(id) \(memo.text) · \(MemoDays.label(memo))" }
            return "\(done ? "已完成" : "已重新打开") #\(id) \(memo.text)"
        case "delete":
            try change { next in
                let memo = next.memos.remove(at: index)
                next.memoDeletions[memo.uid] = max(nowMilliseconds(), memo.updatedAt + 1)
            }
            return "已删除待办 #\(id)"
        case "update":
            let newText = args["text"].text.trimmed
            let newDate = args["date"].text.trimmed
            let newPart = args["part"].text.trimmed
            let cycle = args["repeat"].text.trimmed
            guard !newText.isEmpty || !newDate.isEmpty || !newPart.isEmpty || !cycle.isEmpty else { throw ReductionError("缺少待办改动内容") }
            try change { next in
                var memo = next.memos[index]
                if !newText.isEmpty { memo.text = newText }
                if !newDate.isEmpty {
                    memo.due = try MemoDays.parse(newDate, referenceDate: referenceDate)
                    memo.remindedOn = ""
                }
                if !newPart.isEmpty { memo.part = try MemoDays.part(newPart) }
                if !cycle.isEmpty {
                    memo.recurrence = try MemoRepeat.parse(cycle)
                    if let rule = memo.recurrence {
                        if memo.due == nil { memo.due = try rule.occurrence(from:referenceDate) }
                        memo.done = false
                        memo.doneAt = 0
                    }
                }
                if memo.due == nil { memo.recurrence = nil }
                memo.updatedAt = max(memo.updatedAt + 1, nowMilliseconds())
                next.memos[index] = memo
            }
            let memo = state.memos[index]
            return "已修改待办 #\(id) \(memo.text) · \(MemoDays.label(memo))"
        default:
            throw ReductionError("待办操作无效")
        }
    }
}

@MainActor
final class MemoNotifications {
    private let center = UNUserNotificationCenter.current()
    private let enabled: Bool
    private let log = Logger(subsystem: "com.mindtravel.reduction.ios", category: "Reminders")
    private var wanted: [PhoneMemo]?
    private var task: Task<Void, Never>?

    init(enabled: Bool) { self.enabled = enabled }

    func authorized() async -> Bool {
        let status = await center.notificationSettings().authorizationStatus
        return status == .authorized || status == .provisional || status == .ephemeral
    }

    func request() async throws -> Bool { try await center.requestAuthorization(options: [.alert, .sound, .badge]) }

    func update(_ items: [PhoneMemo]) {
        guard enabled else { return }
        wanted = items
        guard task == nil else { return }
        task = Task {
            while let items = wanted {
                wanted = nil
                do { try await schedule(items) }
                catch { log.error("安排待办提醒失败 \(error.localizedDescription, privacy: .public)") }
            }
            task = nil
        }
    }

    private func schedule(_ items: [PhoneMemo]) async throws {
        let existing = await center.pendingNotificationRequests().map(\.identifier).filter { $0.hasPrefix("reduction-memo-") }
        center.removePendingNotificationRequests(withIdentifiers: existing)
        guard await authorized() else { return }
        let calendar = Calendar.current
        let pending = items.filter { !$0.done }
        let now = Date()
        let near = (0..<45).compactMap { calendar.date(byAdding: .day, value: $0, to: now) }
        let horizon = near.last.map { MemoDays.name($0) } ?? MemoDays.name(now)
        let distantNames = Set(pending.compactMap(\.due).filter { $0 > horizon }).sorted().prefix(16)
        let dates = near + distantNames.compactMap { MemoDays.date($0) }
        for date in dates {
            guard let alarm = calendar.date(bySettingHour: 9, minute: 0, second: 0, of: date), alarm > now else { continue }
            let day = MemoDays.name(date)
            let today = pending.filter { $0.due.map { $0 <= day } == true }
            let undated = pending.filter { $0.due == nil }.count
            let isFuture = !calendar.isDate(date, inSameDayAs: now)
            guard !today.isEmpty || (isFuture && undated > 0) else { continue }
            let content = UNMutableNotificationContent()
            content.title = today.isEmpty ? "为待办补日期" : "Reduction 待办"
            var lines = today.prefix(4).map(\.text)
            if today.count > 4 { lines.append("另外还有 \(today.count - 4) 项") }
            if undated > 0 && isFuture { lines.append("有 \(undated) 项待办还未设置日期") }
            content.body = lines.joined(separator: "\n")
            content.sound = .default
            var components = calendar.dateComponents([.year, .month, .day, .hour, .minute], from: alarm)
            components.calendar = calendar
            let trigger = UNCalendarNotificationTrigger(dateMatching: components, repeats: false)
            try await center.add(UNNotificationRequest(identifier: "reduction-memo-\(day)", content: content, trigger: trigger))
        }
    }
}
