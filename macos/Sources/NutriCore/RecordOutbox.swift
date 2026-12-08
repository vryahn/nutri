import Foundation

public struct RecordMutation: Codable, Identifiable, Sendable {
    public enum Kind: String, Codable, Sendable { case insert, update, delete, upsert, rpc }

    public let id: UUID
    public let owner: String
    public let kind: Kind
    public let resource: String
    public var body: JSONValue?
    public var filter: [String: String]
    public var expected: Record?
    public var expectedRows: [Record]?
    public let onConflict: String?
    public var changes: [RecordChange]
    public var failure: String?
    public var attempted = false
    public var avatar: Avatar?
    public var uncachedBodyCapture: Bool?

    public struct Avatar: Codable, Sendable {
        public let path: String
        public let jpeg: Data?
        public let previous: String?
        public init(path: String, jpeg: Data?, previous: String?) {
            self.path = path
            self.jpeg = jpeg
            self.previous = previous
        }
    }

    public init(id: UUID = UUID(), owner: String, kind: Kind, resource: String, body: JSONValue? = nil,
                filter: [String: String] = [:], expected: Record? = nil, onConflict: String? = nil, changes: [RecordChange] = []) {
        self.id = id
        self.owner = owner
        self.kind = kind
        self.resource = resource
        self.body = body
        self.filter = filter
        self.expected = expected
        self.onConflict = onConflict
        self.changes = changes
    }

    public var bodyCaptureRequest: Record? {
        guard uncachedBodyCapture == true, let row = body?.object else { return nil }
        return ["p_id": .string(id.uuidString.lowercased()), "p_day": .string(row.text("day")),
                "p_metrics": .object(row.object("metrics")), "p_note": row["note"] ?? .null]
    }

    public var request: Record {
        ["p_id": .string(id.uuidString.lowercased()), "p_kind": .string(kind.rawValue), "p_resource": .string(resource),
         "p_body": body ?? .null, "p_filter": .object(filter.mapValues(JSONValue.string)),
         "p_expected": expectedRows.map { .array($0.map(JSONValue.object)) } ?? expected.map(JSONValue.object) ?? .null, "p_on_conflict": onConflict.map(JSONValue.string) ?? .null]
    }
}

public struct RecordOutbox {
    private let file: URL?
    private let owner: String
    public private(set) var operations: [RecordMutation] = []

    public init(directory: URL?, owner: String) throws {
        guard UUID(uuidString: owner) != nil else { throw NutriError("Identidad de cuenta inválida.") }
        self.owner = owner
        file = directory?.appendingPathComponent(owner, isDirectory: true).appendingPathComponent("records-outbox.json")
        guard let file else { return }
        do { operations = try JSONDecoder().decode([RecordMutation].self, from: Data(contentsOf: file)) }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile { return }
        guard operations.allSatisfy({ $0.owner == owner }), Set(operations.map(\.id)).count == operations.count else {
            throw NutriError("No se pudo verificar la cola de esta cuenta.")
        }
    }

    public mutating func save(_ operation: RecordMutation) throws {
        guard operation.owner == owner else { throw NutriError("La cola pertenece a otra cuenta.") }
        var rows = operations
        if let existing = rows.firstIndex(where: { $0.id == operation.id }) { rows[existing] = operation }
        else { rows.append(operation) }
        try replace(rows)
    }

    public mutating func replace(_ rows: [RecordMutation]) throws {
        guard rows.allSatisfy({ $0.owner == owner }) else { throw NutriError("La cola pertenece a otra cuenta.") }
        if let file {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true,
                                                   attributes: [.posixPermissions: 0o700])
            #if os(iOS)
            let options: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]
            #else
            let options: Data.WritingOptions = [.atomic]
            #endif
            try JSONEncoder().encode(rows).write(to: file, options: options)
            try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
        }
        operations = rows
    }
}

/// A local row delta projected through each cached query. Previous values identify rows
/// in narrow selects and allow a rename, move or archive to enter or leave a filter.
public struct RecordChange: Codable, Sendable {
    public let table: String
    public let keys: [String]
    public let before: Record?
    public let after: Record?
    public init(_ table: String, keys: [String] = ["id"], before: Record? = nil, after: Record? = nil) {
        self.table = table
        self.keys = keys
        self.before = before
        self.after = after
    }

    public static func apply(_ changes: [Self], _ rows: [Record], table: String, query: [String: String], pending: Bool = false) -> [Record] {
        let changes = changes.filter { $0.table == table }
        guard !changes.isEmpty else { return rows }
        let offset = Int(query["offset"] ?? "") ?? 0
        var result = rows
        for change in changes {
            guard let identity = change.before ?? change.after else { continue }
            let select = query["select"].map { Set($0.components(separatedBy: ",")) }
            let matchKeys = change.keys.filter { key in select == nil || select?.contains(key) == true }
            let index = result.firstIndex { row in
                if !matchKeys.isEmpty { return matchKeys.allSatisfy { identity[$0] != nil && row[$0] == identity[$0] } }
                if table == "prefs" { return result.count == 1 }
                guard let before = change.before, let select else { return false }
                // Use a selected natural key when this endpoint omits the primary key.
                for key in ["day", "recipe_id"] where select.contains(key) && before[key] != nil {
                    return row[key] == before[key]
                }
                return result.count == 1 && !before.text("day").isEmpty && query["day"] == "eq." + before.text("day")
            }
            if let index, change.after == nil { result.remove(at: index); continue }
            guard let after = change.after else { continue }
            let previous = index.map { result[$0] } ?? [:]
            var merged = previous.merging(after) { _, new in new }
            if table == "body_metrics", change.before == nil, after["_uncached_capture"] == .bool(true) {
                merged["metrics"] = .object(previous.object("metrics").merging(after.object("metrics")) { _, new in new })
            }
            guard matches(merged, query, unknownMatches: index != nil) else {
                if let index { result.remove(at: index) }
                continue
            }
            var row = select.map { columns in merged.filter { columns.contains($0.key) } } ?? merged
            if pending && table == "entry_nutrients" { row["_pending"] = .bool(true) }
            if let index { result[index] = row }
            else if offset == 0 {
                if matchKeys.isEmpty, result.contains(row) { continue }
                result.append(row)
            }
        }
        let sorted = ordered(result, query: query)
        if let limit = query["limit"].flatMap(Int.init) { return Array(sorted.prefix(limit)) }
        return sorted
    }

    public static func ordered(_ rows: [Record], query: [String: String]) -> [Record] {
        var result = rows
        if let order = query["order"] {
            let ordering = order.components(separatedBy: ",").map { $0.components(separatedBy: ".") }
            result.sort { a, b in
                for rule in ordering {
                    guard let key = rule.first, let left = a[key], let right = b[key], left != right else { continue }
                    if left == .null || right == .null { return rule.contains("nullslast") ? right == .null : left == .null }
                    let descending = rule.contains("desc")
                    if let x = left.number, let y = right.number, x != y { return descending ? x > y : x < y }
                    if let x = left.string, let y = right.string {
                        let compare = key == "name" || key == "brand" ? x.localizedStandardCompare(y) : x.compare(y)
                        if compare != .orderedSame { return compare == (descending ? .orderedDescending : .orderedAscending) }
                    }
                }
                return false
            }
        }
        return result
    }

    public static func matches(_ row: Record, _ query: [String: String], unknownMatches: Bool = false) -> Bool {
        query.allSatisfy { key, expression in
            if ["select", "order", "limit", "offset", "on_conflict"].contains(key) { return true }
            if key == "and", expression.hasPrefix("("), expression.hasSuffix(")") {
                return expression.dropFirst().dropLast().split(separator: ",").allSatisfy { term in
                    let parts = term.split(separator: ".", maxSplits: 1)
                    return parts.count == 2 && matches(row, [String(parts[0]): String(parts[1])], unknownMatches: unknownMatches)
                }
            }
            if expression == "is.null" { return row[key] == nil || row[key] == .null }
            if expression == "not.is.null" { return row[key].map { $0 != .null } ?? unknownMatches }
            guard let value = row[key] else { return unknownMatches }
            let parts = expression.split(separator: ".", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2 else { return unknownMatches }
            let operand = String(parts[1])
            let text = value.string ?? value.number.map { $0.formatted(.number.locale(Locale(identifier: "en_US_POSIX")).grouping(.never)) } ?? ""
            switch parts[0] {
            case "eq":
                if let string = value.string { return string == operand }
                if let json = try? JSONDecoder().decode(JSONValue.self, from: Data(operand.utf8)) { return value == json }
                return false
            case "gte": return text >= operand
            case "gt": return text > operand
            case "lte": return text <= operand
            case "lt": return text < operand
            case "in": return operand.dropFirst().dropLast().split(separator: ",").contains(Substring(text))
            case "ilike", "like":
                let pattern = NSRegularExpression.escapedPattern(for: operand)
                    .replacingOccurrences(of: "%", with: ".*").replacingOccurrences(of: "_", with: ".")
                return text.range(of: (parts[0] == "ilike" ? "(?i)" : "") + "^" + pattern + "$", options: .regularExpression) != nil
            default: return unknownMatches
            }
        }
    }
}
