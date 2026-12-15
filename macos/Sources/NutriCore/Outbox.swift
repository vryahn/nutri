import Foundation

public struct EntryOperation: Codable, Equatable, Identifiable, Sendable {
    public enum Kind: String, Codable, Sendable { case insert, update, delete, clearDay, reorder }
    public let id: UUID
    public let owner: String
    public let entryID: String
    public let kind: Kind
    public var payload: Record
    public var row: Record?
    public var clearedIDs: [String]?
    public var expectedEdit: Record?
    public var attempted: Bool

    public init(owner: String, entryID: String, kind: Kind, payload: Record, row: Record?) {
        id = UUID()
        self.owner = owner
        self.entryID = entryID
        self.kind = kind
        self.payload = payload
        self.row = row
        attempted = false
    }

    fileprivate var orderChanges: [Record] { payload.array("changes").compactMap(\.object) }

    private var editRevision: JSONValue { .string(id.uuidString.lowercased()) }

    public var editRequest: Record? {
        expectedEdit.map { ["p_id": .string(entryID), "p_edit_id": editRevision,
                            "p_expected": .object($0), "p_changes": .object(payload)] }
    }

    fileprivate mutating func setEditRow(_ row: Record) {
        self.row = expectedEdit == nil ? row : row.merging(["edit_revision": editRevision]) { _, new in new }
    }

    public var orderRequest: Record {
        ["p_day": .string(payload.text("day")), "p_changes": .array(orderChanges.map { change in
            .object(change.filter { ["id", "sort_order", "meal_label_id"].contains($0.key) })
        })]
    }

    public func applyingOrder(to rows: [Record], day: String, pending: Bool) -> [Record] {
        guard kind == .reorder, payload.text("day") == day else { return rows }
        let changes = orderChanges
        return rows.map { row in
            guard row.text("day") == day,
                  let change = changes.first(where: { $0.text("id") == row.text("id") }) else { return row }
            var updated = row.merging(change) { _, new in new }
            if pending { updated["_pending"] = .bool(true) }
            return updated
        }
    }
}

public struct EntryOutbox {
    private let file: URL?
    private let owner: String
    public private(set) var operations: [EntryOperation]

    public init(directory: URL?, owner: String) throws {
        guard UUID(uuidString: owner) != nil else { throw NutriError("Identidad de cuenta inválida.") }
        self.owner = owner
        file = directory?.appendingPathComponent(owner, isDirectory: true).appendingPathComponent("entries-outbox.json")
        operations = []
        if let file, FileManager.default.fileExists(atPath: file.path) {
            let restored = try JSONDecoder().decode([EntryOperation].self, from: Data(contentsOf: file))
            guard restored.allSatisfy({ $0.owner == owner }) else { throw NutriError("La cola pertenece a otra cuenta.") }
            operations = restored
        }
    }

    public mutating func insert(_ payload: Record, row: Record) throws {
        let id = payload.text("id")
        let prior = operations.last { $0.entryID == id }
        guard UUID(uuidString: id) != nil, prior == nil || prior?.kind == .delete else {
            throw NutriError("Identificador de registro inválido o repetido.")
        }
        try persist(operations + [EntryOperation(owner: owner, entryID: id, kind: .insert, payload: payload, row: row)])
    }

    public mutating func update(_ id: String, patch: Record, row: Record, base: Record? = nil) throws {
        var next = operations
        // Merge only if a later reorder will not overwrite the edit.
        if let last = next.lastIndex(where: { $0.entryID == id || $0.orderChanges.contains { $0.text("id") == id } }),
           !next[last].attempted,
           next[last].kind == .insert || (next[last].kind == .update && (base == nil
              ? next[last].expectedEdit == nil : next[last].expectedEdit != nil && next[last].row?["edit_revision"] == base?["edit_revision"])) {
            next[last].payload.merge(patch) { _, new in new }
            next[last].setEditRow(row)
        } else {
            var edit = EntryOperation(owner: owner, entryID: id, kind: .update, payload: patch, row: row)
            if let base {
                edit.expectedEdit = ["grams": base["grams"] ?? .null, "meal_label_id": base["meal_label_id"] ?? .null,
                                     "edit_revision": base["edit_revision"] ?? .null]
                edit.setEditRow(row)
            }
            next.append(edit)
        }
        try persist(next)
    }

    public mutating func reorder(day: String, changes: [Record]) throws {
        guard !changes.isEmpty else { return }
        let payload: Record = ["day": .string(day), "changes": .array(changes.map(JSONValue.object))]
        try persist(operations + [EntryOperation(owner: owner, entryID: "", kind: .reorder, payload: payload, row: nil)])
    }

    public mutating func delete(_ id: String, row: Record? = nil) throws {
        var next = operations
        let insert = next.first { $0.entryID == id && $0.kind == .insert }
        next.removeAll { $0.entryID == id && !$0.attempted }
        if insert?.attempted != false {
            next.append(EntryOperation(owner: owner, entryID: id, kind: .delete, payload: [:], row: row))
        }
        try persist(next)
    }

    public mutating func clearDay(_ day: String, ids: [String]) throws {
        guard !ids.isEmpty, ids.allSatisfy({ UUID(uuidString: $0) != nil }) else {
            throw NutriError("Identificador de registro inválido o repetido.")
        }
        var batch = EntryOperation(owner: owner, entryID: "", kind: .clearDay, payload: ["day": .string(day)], row: nil)
        batch.clearedIDs = ids
        // Replay attempted writes first: a timed-out insert may still be committing on the server.
        var next = operations
        let index = next.firstIndex { !$0.attempted && $0.kind != .clearDay } ?? next.endIndex
        next.insert(batch, at: index)
        try persist(next)
    }

    @discardableResult
    public mutating func begin() throws -> EntryOperation? {
        guard !operations.isEmpty else { return nil }
        var next = operations
        next[0].attempted = true
        try persist(next)
        return next[0]
    }

    public mutating func finish(_ operation: EntryOperation, discardDependents: Bool = false, applied: Bool = true) throws {
        let cleared = Set(applied ? operation.clearedIDs ?? [] : [])
        try persist(operations.filter { item in
            item.id != operation.id && !cleared.contains(item.entryID) && !(discardDependents && item.entryID == operation.entryID)
        })
    }

    public func overlay(_ server: [Record], day: String) -> [Record] {
        var result = server
        for operation in operations {
            if operation.kind == .reorder {
                result = operation.applyingOrder(to: result, day: day, pending: true)
                continue
            }
            let index = result.firstIndex { $0.text("id") == operation.entryID }
            if operation.kind == .delete {
                if let index { result.remove(at: index) }
            } else if var row = operation.row {
                row["_pending"] = .bool(true)
                if row.text("day") == day {
                    if let index { result[index] = row }
                    else { result.append(row) }
                } else if let index {
                    result.remove(at: index)
                }
            }
        }
        let cleared = Set(operations.filter { $0.kind == .clearDay && $0.payload.text("day") == day }.flatMap { $0.clearedIDs ?? [] })
        return result.filter { !cleared.contains($0.text("id")) }
    }

    private mutating func persist(_ rows: [EntryOperation]) throws {
        if let file {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700])
            try JSONEncoder().encode(rows).write(to: file, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
        }
        operations = rows
    }
}

public struct AccountCache {
    private let directory: URL
    private let retainedKeys: [String]

    public init(root: URL, owner: String, retainedKeys: [String] = []) throws {
        guard UUID(uuidString: owner) != nil else { throw NutriError("Identidad de cuenta inválida.") }
        directory = root.appendingPathComponent(owner, isDirectory: true).appendingPathComponent("cache", isDirectory: true)
        self.retainedKeys = retainedKeys
    }

    private struct Item: Codable { let key: String; let rows: [Record] }

    public static func key(_ table: String, _ query: [String: String]) -> String {
        ([table] + query.sorted { $0.key < $1.key }.map { "\($0.key.count):\($0.key)\($0.value.count):\($0.value)" }).joined(separator: "|")
    }

    private func file(_ key: String) -> URL {
        // Stable local filename; the complete key is checked before returning a hit.
        let name = key.utf8.reduce(UInt64(14_695_981_039_346_656_037)) { ($0 ^ UInt64($1)) &* 1_099_511_628_211 }
        return directory.appendingPathComponent(String(name, radix: 16) + ".json")
    }

    public func read(_ key: String) -> [Record]? {
        guard let data = try? Data(contentsOf: file(key)), let item = try? JSONDecoder().decode(Item.self, from: data),
              item.key == key else { return nil }
        return item.rows
    }

    public func write(_ key: String, _ rows: [Record]) throws {
        let manager = FileManager.default
        try manager.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let destination = file(key)
        try JSONEncoder().encode(Item(key: key, rows: rows)).write(to: destination, options: .atomic)
        try manager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: destination.path)
        // Keep the most recently used queries on disk. Never prune the outbox.
        let fields: Set<URLResourceKey> = [.contentModificationDateKey]
        if let children = try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(fields)), children.count > 180 {
            let sorted = children.sorted { a, b in
                let left = (try? a.resourceValues(forKeys: fields).contentModificationDate) ?? .distantPast
                let right = (try? b.resourceValues(forKeys: fields).contentModificationDate) ?? .distantPast
                return left > right
            }
            let retained = Set(retainedKeys.map(file))
            for old in sorted.dropFirst(150) where !retained.contains(old) { try? manager.removeItem(at: old) }
        }
    }

    public func find(_ table: String, matching query: [String: String]) -> [Record] {
        guard let urls = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) else { return [] }
        return urls.flatMap { url -> [Record] in
            guard let data = try? Data(contentsOf: url), let item = try? JSONDecoder().decode(Item.self, from: data),
                  Self.parts(item.key)?.0 == table else { return [] }
            return item.rows.filter { RecordChange.matches($0, query) }
        }
    }

    public func apply(_ changes: [RecordChange]) throws {
        guard !changes.isEmpty, FileManager.default.fileExists(atPath: directory.path) else { return }
        let tables = Set(changes.map(\.table))
        for url in try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) {
            guard let data = try? Data(contentsOf: url), let item = try? JSONDecoder().decode(Item.self, from: data),
                  let (table, query) = Self.parts(item.key), tables.contains(table) else { continue }
            let rows = RecordChange.apply(changes, item.rows, table: table, query: query)
            if rows != item.rows { try write(item.key, rows) }
        }
    }

    /// Return nil to invalidate a cached response that cannot be reconciled.
    public func reconcile(_ table: String, _ update: ([String: String], [Record]) -> [Record]?) throws {
        let manager = FileManager.default
        guard manager.fileExists(atPath: directory.path) else { return }
        for url in try manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) {
            guard let data = try? Data(contentsOf: url), let item = try? JSONDecoder().decode(Item.self, from: data),
                  let (resource, query) = Self.parts(item.key), resource == table else { continue }
            if let rows = update(query, item.rows) {
                if rows != item.rows { try write(item.key, rows) }
            } else {
                try manager.removeItem(at: url)
            }
        }
    }

    private static func parts(_ key: String) -> (String, [String: String])? {
        guard let separator = key.firstIndex(of: "|") else { return (key, [:]) }
        var source = key[separator...]
        func readPart() -> String? {
            guard let colon = source.firstIndex(of: ":"), let size = Int(source[..<colon]), size >= 0 else { return nil }
            source.removeFirst(source.distance(from: source.startIndex, to: colon) + 1)
            guard let end = source.index(source.startIndex, offsetBy: size, limitedBy: source.endIndex) else { return nil }
            let part = String(source[..<end])
            source = source[end...]
            return part
        }
        var query: [String: String] = [:]
        while !source.isEmpty {
            guard source.removeFirst() == "|", let field = readPart(), let value = readPart() else { return nil }
            query[field] = value
        }
        return (String(key[..<separator]), query)
    }

    public func clear() throws {
        if FileManager.default.fileExists(atPath: directory.path) { try FileManager.default.removeItem(at: directory) }
    }
}
