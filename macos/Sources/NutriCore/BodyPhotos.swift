import Foundation

public struct BodyPhotoOperation: Codable, Sendable {
    public enum Kind: String, Codable, Sendable { case upload, delete }

    public let id: UUID
    public let day: String
    public let path: String
    public let kind: Kind
    fileprivate let owner: String
    fileprivate var jpeg: Data?
    fileprivate var storageConfirmed = false

    fileprivate init(owner: String, day: String, path: String? = nil, jpeg: Data? = nil) {
        id = UUID()
        self.owner = owner
        self.day = day
        self.path = path ?? "\(owner)/\(id.uuidString.lowercased()).jpg"
        kind = path == nil ? .upload : .delete
        self.jpeg = jpeg
    }

    fileprivate func validate(owner: String) throws {
        let validDay = Day.date(day).map(Day.key) == day
        guard self.owner == owner, validDay, path.hasPrefix(owner + "/"), path.count > owner.count + 1,
              !path.contains(".."), !path.utf8.contains(0),
              kind == .delete || path == "\(owner)/\(id.uuidString.lowercased()).jpg" && !(jpeg?.isEmpty ?? true) else {
            throw NutriError("Operación de foto inválida.")
        }
    }
}

@MainActor
public final class BodyPhotoOutbox {
    private let directory: URL
    private let owner: String
    public private(set) var operations: [BodyPhotoOperation] = []

    public init(root: URL, owner: String) throws {
        guard UUID(uuidString: owner) != nil else { throw NutriError("Identidad de cuenta inválida.") }
        self.owner = owner
        directory = root.appendingPathComponent(owner, isDirectory: true).appendingPathComponent("body-photos", isDirectory: true)
        let files: [URL]
        do { files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) }
        catch {
            let native = error as NSError
            guard native.domain == NSCocoaErrorDomain, native.code == NSFileReadNoSuchFileError else { throw error }
            return
        }
        operations = try files.filter { $0.pathExtension == "json" }.sorted { $0.lastPathComponent < $1.lastPathComponent }.map { file in
            let operation = try JSONDecoder().decode(BodyPhotoOperation.self, from: Data(contentsOf: file))
            try operation.validate(owner: owner)
            guard file.lastPathComponent == self.file(for: operation).lastPathComponent else {
                throw NutriError("Operación de foto inválida.")
            }
            return operation
        }
    }

    public func upload(_ jpeg: Data, day: String) throws {
        try persist(BodyPhotoOperation(owner: owner, day: day, jpeg: jpeg))
    }

    public func delete(_ path: String, day: String) throws {
        // An upload with an ambiguous result must finish before the same path can be deleted.
        guard !operations.contains(where: { $0.path == path }) else { return }
        try persist(BodyPhotoOperation(owner: owner, day: day, path: path))
    }

    public func reconcile(_ pending: BodyPhotoOperation, using api: Supabase) async throws -> [String] {
        try pending.validate(owner: owner)
        guard let operation = operations.first(where: { $0.id == pending.id }) else { throw CancellationError() }
        try Task.checkCancellation()
        if !operation.storageConfirmed {
            try await api.confirmBodyPhotoStorage(operation)
            try Task.checkCancellation()
            var confirmed = operation
            confirmed.storageConfirmed = true
            try persist(confirmed)
        }
        let paths = try await api.setBodyPhotoReference(operation)
        try Task.checkCancellation()
        try FileManager.default.removeItem(at: file(for: operation))
        operations.removeAll { $0.id == operation.id }
        return paths
    }

    private func file(for operation: BodyPhotoOperation) -> URL {
        directory.appendingPathComponent(operation.id.uuidString + ".json")
    }

    private func persist(_ operation: BodyPhotoOperation) throws {
        try operation.validate(owner: owner)
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            var folder = directory
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try folder.setResourceValues(flags)
        }
        #if os(iOS)
        let options: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]
        #else
        let options: Data.WritingOptions = [.atomic]
        #endif
        try JSONEncoder().encode(operation).write(to: file(for: operation), options: options)
        if let index = operations.firstIndex(where: { $0.id == operation.id }) {
            operations[index] = operation
        } else { operations.append(operation) }
    }
}

private extension Supabase {
    func bodyPhotoExists(_ operation: BodyPhotoOperation) async throws -> Bool {
        do {
            _ = try await storage("GET", "object/info/body-photos/\(operation.path)", owner: operation.owner)
            return true
        } catch let error as NutriError where [400, 404].contains(error.status ?? 0) &&
            (["not_found", "nosuchkey"].contains(error.code?.lowercased() ?? "") ||
             error.status == 404 && error.message.lowercased() == "object not found") {
            return false
        }
    }

    func bodyPhotoBytesMatch(_ operation: BodyPhotoOperation) async throws -> Bool {
        try Task.checkCancellation()
        let data = try await storage("GET", "object/authenticated/body-photos/\(operation.path)",
                                     query: ["cacheNonce": UUID().uuidString], owner: operation.owner)
        return data == operation.jpeg
    }

    func confirmBodyPhotoStorage(_ operation: BodyPhotoOperation) async throws {
        let path = operation.path
        let owner = operation.owner
        switch operation.kind {
        case .upload:
            guard let jpeg = operation.jpeg else { throw NutriError("Operación de foto inválida.") }
            do {
                _ = try await storage("POST", "object/body-photos/\(path)", body: jpeg, contentType: "image/jpeg", owner: owner)
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                try Task.checkCancellation()
                if (error as? NutriError)?.code == Self.sessionExpiredCode { throw error }
                // Conflict or a lost response can mean the first request stored the object.
                guard try await bodyPhotoExists(operation), try await bodyPhotoBytesMatch(operation) else {
                    throw NutriError("No se pudo verificar el archivo de la foto.")
                }
            }
        case .delete:
            let body = try JSONEncoder().encode(["prefixes": [path]])
            let data = try await storage("DELETE", "object/body-photos", body: body, contentType: "application/json", owner: owner)
            let removed = (try? JSONDecoder().decode([Record].self, from: data)) ?? []
            guard !removed.contains(where: { $0.text("name") == path }) else { return }
            try Task.checkCancellation()
            // A cached download may outlive deletion even when DELETE already applied.
            if try await bodyPhotoExists(operation) {
                throw NutriError("El almacenamiento todavía contiene la foto.")
            }
        }
    }

    func setBodyPhotoReference(_ operation: BodyPhotoOperation) async throws -> [String] {
        let owner = operation.owner
        let key = ["owner": "eq.\(owner)", "day": "eq.\(operation.day)"]
        let path = JSONValue.string(operation.path)
        let present = operation.kind == .upload
        for attempt in 0...1 {
            try Task.checkCancellation()
            let latest = try await rows("GET", "body_metrics", query: key, owner: owner).first
            try Task.checkCancellation()
            let previous = latest?.array("photo_paths") ?? []
            if present, operation.storageConfirmed, !previous.contains(path) {
                // Another client may have deleted the photo after an attachment whose response was lost.
                guard try await bodyPhotoExists(operation) else { return previous.compactMap(\.string) }
                guard try await bodyPhotoBytesMatch(operation) else { throw NutriError("No se pudo verificar el archivo de la foto.") }
                try Task.checkCancellation()
            }
            do {
                if let latest {
                    let next = present ? (previous.contains(path) ? previous : previous + [path]) : previous.filter { $0 != path }
                    guard next != previous else { return previous.compactMap(\.string) }
                    var filter = key
                    filter["id"] = "eq." + latest.text("id")
                    filter["photo_paths"] = "eq." + String(decoding: try JSONEncoder().encode(JSONValue.array(previous)), as: UTF8.self)
                    if next.isEmpty, latest.object("metrics").isEmpty, latest.text("note").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        filter["metrics"] = "eq.{}"
                        filter["note"] = latest["note"]?.string.map { "eq.\($0)" } ?? "is.null"
                        let deleted = try await rows("DELETE", "body_metrics", query: filter, prefer: "return=representation", owner: owner)
                        if !deleted.isEmpty { return [] }
                    } else {
                        let written = try await rows("PATCH", "body_metrics", query: filter, body: .object(["photo_paths": .array(next)]),
                                                     prefer: "return=representation", owner: owner)
                        if !written.isEmpty { return next.compactMap(\.string) }
                    }
                    continue
                }
                guard present else { return [] }
                let created = try await rows("POST", "body_metrics", body: .object([
                    "owner": .string(owner), "day": .string(operation.day), "photo_paths": .array([path])
                ]), prefer: "return=representation,missing=default", owner: owner)
                if !created.isEmpty { return [operation.path] }
            } catch let error as NutriError where attempt == 0 && ["PGRST116", "23505"].contains(error.code ?? "") {
                // Reapply this path to the latest row without replacing concurrent photos or measurements.
            }
        }
        throw NutriError("No se pudo actualizar la referencia de la foto.")
    }
}
