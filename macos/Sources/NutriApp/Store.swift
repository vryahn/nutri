import Foundation
import Network
import SwiftUI
import NutriCore

@MainActor
final class Store: ObservableObject {
    @Published private(set) var owner: String?
    @Published private(set) var email = ""
    @Published private(set) var anonymous = false
    @Published private(set) var offline = false
    @Published private(set) var networkAvailable = true
    @Published private(set) var prefs: Record = [:]
    @Published private(set) var pending = 0
    @Published private(set) var syncProblems: [RecordMutation] = []
    @Published private(set) var queueUnavailable = false
    @Published private(set) var bodyPhotoOperations: [BodyPhotoOperation] = []
    @Published private(set) var bodyPhotosSyncing = false
    @Published private(set) var bodyPhotoVersion = 0
    @Published private(set) var bodyRecordVersion = 0
    @Published private(set) var entryVersion = 0
    @Published private(set) var journalCatalog = JournalCatalog()
    @Published private(set) var journalCatalogLoading = false
    @Published private(set) var catalogNutritionVersion = 0
    @Published private(set) var copiedDay: String?
    @Published private(set) var signingOut = false
    @Published var errorMessage: String?
    @Published private(set) var outdated = false
    @Published var notice: String?
    @Published var undoTitle: String?
    @Published var logFood: Record?
    @Published var newFood: Record?
    @Published var loginLanguage = UserDefaults.standard.string(forKey: "nutri.loginLanguage") ?? (Locale.preferredLanguages.first?.hasPrefix("es") == true ? "es" : "en") {
        didSet { if !usesUITestFixture { UserDefaults.standard.set(loginLanguage, forKey: "nutri.loginLanguage") } }
    }
    @Published var theme = UserDefaults.standard.string(forKey: "nutri.theme") ?? "system" {
        didSet { if !anonymous && !demoActive { UserDefaults.standard.set(theme, forKey: "nutri.theme") } }
    }

    var lang: String {
        let language = prefs["lang"]?.string ?? loginLanguage
        return language == "en" ? "en" : "es"
    }
    var units: String {
        let local = UserDefaults.standard.string(forKey: "nutri.units")
            ?? (["en", "en-US"].contains(Locale.preferredLanguages.first ?? "") ? "us" : "metric")
        return (prefs["units"]?.string ?? local) == "us" ? "us" : "metric"
    }
    private var usesUITestFixture: Bool {
        #if DEBUG && os(iOS)
        return ProcessInfo.processInfo.arguments.contains("--ios-ui-demo")
        #else
        return false
        #endif
    }

    var demoActive: Bool {
        #if DEBUG
        return demo != nil
        #else
        return false
        #endif
    }

    static let dayOrder = "sort_order.asc.nullslast,created_at.asc"
    static let catalogQuery = ["select": "id,owner,name,brand,kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml,source,reviewed_at,created_at", "order": "name.asc,id.asc"]
    static let journalRecipesQuery = ["select": "id,owner,name,portions,cooked_weight_g,source,created_at"]
    private static let journalCatalogKey = "today.catalog.v1"
    private let api: Supabase?
    private let root: URL
    private var cache: AccountCache?
    private(set) var identity = UUID()
    private var dayCacheVersion: [String: Int] = [:]
    private var outbox: EntryOutbox?
    private var recordOutbox: RecordOutbox?
    private var mutationWaiters: [UUID: CheckedContinuation<JSONValue, Error>] = [:]
    private var confirmedCatalog = JournalCatalog()
    private var recordCacheVersion = 0
    private var knownRows: [String: [String: Record]] = [:]
    private var knownRPC: [String: JSONValue] = [:]
    private var confirmedReferences: [String: String] = [:]
    private var bodyPhotoOutbox: BodyPhotoOutbox?
    private var bodyPrefetchTask: Task<Void, Never>?
    private var bodyPhotoTask: Task<Void, Never>?
    private var bodyPhotoRetry: Task<Void, Never>?
    private var bodyPhotoFailures = 0
    private let network = NWPathMonitor()
    private var drainTask: Task<Void, Never>?
    private var catalogTask: Task<Void, Never>?
    private var retryTask: Task<Void, Never>?
    private var drainFailures = 0
    private var undoAction: (() async throws -> Void)?
    private var undoTask: Task<Void, Never>?
    private var noticeTask: Task<Void, Never>?
    #if DEBUG
    private var demo: DemoData?
    var snapshotScenario = ""
    #endif

    init() {
        root = URL.applicationSupportDirectory.appendingPathComponent("NutriNative", isDirectory: true)
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("--demo") {
            api = nil
            activateDemo()
            return
        }
        #endif
        let info = Bundle.main.infoDictionary ?? [:]
        guard let url = (info["NutriSupabaseURL"] as? String).flatMap(URL.init(string:)), url.host != nil,
              let key = info["NutriSupabasePublishableKey"] as? String, !cleanText(key).isEmpty,
              let ai = (info["NutriAIURL"] as? String).flatMap(URL.init(string:)), ai.host != nil else {
            api = nil
            #if os(iOS)
            errorMessage = tr("Falta la configuración de Nutri en esta versión.")
            #else
            errorMessage = "Falta la configuración de Nutri. Compila el paquete con macos/scripts/build-app.sh."
            #endif
            return
        }
        let identifier = Bundle.main.bundleIdentifier ?? "com.vryahn.nutri.native"
        let keychain = SessionKeychain(service: "\(identifier).session.\(url.host ?? "default")")
        var restored: StoredSession?
        do { restored = try keychain.read() }
        catch { errorMessage = error.localizedDescription }
        api = Supabase(configuration: NutriConfiguration(database: url, publishableKey: key, ai: ai), session: restored, keychain: keychain)
        if let restored { activate(restored.auth) }
        network.pathUpdateHandler = { [weak self] path in
            let online = path.status == .satisfied
            Task { @MainActor [weak self] in
                guard let self, !demoActive else { return }
                let reconnected = online && !networkAvailable
                if networkAvailable != online { networkAvailable = online }
                offline = !online
                if online { resume(reconnected: reconnected) }
            }
        }
        network.start(queue: DispatchQueue(label: "com.vryahn.nutri.network"))
    }

    deinit { network.cancel() }

    #if DEBUG
    init(snapshot: DemoData?) {
        root = URL.applicationSupportDirectory.appendingPathComponent("NutriNative", isDirectory: true)
        api = nil
        if let snapshot { activateDemo(snapshot) }
    }

    init(offlineFixture auth: AuthSession, root: URL) {
        self.root = root
        let url = URL(string: "https://nutri-offline-fixture.invalid")!
        api = Supabase(configuration: NutriConfiguration(database: url, publishableKey: "fixture", ai: url), session: StoredSession(auth))
        offline = true
        networkAvailable = false
        activate(auth)
    }

    func acknowledgeRecordFixture(_ operation: RecordMutation, value: JSONValue, snapshots: Record = [:]) throws {
        try acknowledgeRecord(operation, value: value, snapshots: snapshots)
    }

    #if os(iOS)
    init(catalogFixture arguments: [String]) {
        let journalRoot = DemoCatalogHTTP.journalRoot
        let root = DemoCatalogHTTP.bodyPhotoRoot ?? journalRoot?.appendingPathComponent(
            arguments.contains("--ios-ui-catalog-order-readback") ? "readback" : "local", isDirectory: true)
            ?? URL.temporaryDirectory.appendingPathComponent("nutri.ios-ui-catalog", isDirectory: true)
        self.root = root
        if arguments.contains("--ios-ui-catalog-reset") { try? FileManager.default.removeItem(at: journalRoot ?? root) }
        let url = URL(string: "https://nutri-ui-catalog.invalid")!
        let options = URLSessionConfiguration.ephemeral
        options.protocolClasses = [DemoCatalogHTTP.self]
        let auth = DemoCatalogHTTP.auth
        api = Supabase(configuration: NutriConfiguration(database: url, publishableKey: "fixture", ai: url),
                       session: StoredSession(auth), http: URLSession(configuration: options))
        offline = arguments.contains("--ios-ui-catalog-offline")
        networkAvailable = !offline
        activate(auth)
    }
    #endif

    func activateDemo(_ fixture: DemoData = DemoData()) {
        guard owner == nil else { return }
        let demo = fixture
        self.demo = demo
        owner = demo.owner
        anonymous = demo.isAnonymous
        email = "demo@nutri.invalid"
        prefs = demo.prefs
        offline = false
        outbox = try? EntryOutbox(directory: nil, owner: demo.owner)
        recordOutbox = try? RecordOutbox(directory: nil, owner: demo.owner)
        journalCatalog = JournalCatalog(foods: demo.read("foods", ["limit": String(Int.max)]),
                                        recipes: demo.read("recipes", ["limit": String(Int.max)]),
                                        nutrients: demo.read("recipe_per_100g", ["limit": String(Int.max)]))
        confirmedCatalog = journalCatalog
    }
    #endif

    func signIn(_ email: String, _ password: String) async throws {
        guard let api else { throw NutriError("Falta la configuración de Nutri.") }
        let auth = try await api.signIn(email: email.trimmingCharacters(in: .whitespacesAndNewlines), password: password)
        activate(auth)
        await bootstrap()
    }

    func activateRemoteDemo() async throws {
        guard owner == nil, let api else { throw NutriError("No se pudo abrir la demo — intenta más tarde.") }
        let auth = try await api.signInAnonymously()
        do {
            _ = try await api.rpc("seed_demo", ["lang": .string(loginLanguage), "demo_day": .string(Day.key(Date()))], owner: auth.user.id)
            activate(auth)
            await bootstrap()
        } catch {
            _ = try? await api.signOut(owner: auth.user.id)
            throw error
        }
    }

    func signOut() async throws {
        guard let owner, !signingOut else { return }
        signingOut = true
        bodyPhotoTask?.cancel()
        bodyPhotoRetry?.cancel()
        for continuation in mutationWaiters.values { continuation.resume(throwing: CancellationError()) }
        mutationWaiters.removeAll()
        defer {
            signingOut = false
            flushBodyPhotos()
            flush()
        }
        #if DEBUG
        if demo != nil {
            demo = nil
            reset()
            return
        }
        #endif
        let wasAnonymous = anonymous
        if let api { try await api.signOut(owner: owner) }
        let previousCache = pending == 0 && bodyPhotoOperations.isEmpty && !queueUnavailable ? cache : nil
        reset()
        do { try previousCache?.clear() } catch { report(error) }
        // Demo users are deleted server-side (pg_cron): their whole local folder (cache + outbox) is dead weight.
        if wasAnonymous { try? FileManager.default.removeItem(at: root.appendingPathComponent(owner, isDirectory: true)) }
    }

    func changePassword(_ password: String) async throws {
        guard let owner, let api else { throw NutriError("Se requiere una sesión real.") }
        try await api.changePassword(password, owner: owner)
    }

    private func activate(_ auth: AuthSession) {
        identity = UUID()
        owner = auth.user.id
        email = auth.user.email ?? ""
        anonymous = auth.user.is_anonymous ?? false
        if anonymous { theme = "dark" }
        do {
            cache = try AccountCache(root: root, owner: auth.user.id, retainedKeys: [Self.journalCatalogKey])
            if let snapshot = cache?.read(Self.journalCatalogKey)?.first {
                confirmedCatalog = JournalCatalog(snapshot: snapshot)
            } else {
                confirmedCatalog = legacyJournalCatalog()
            }
            copiedDay = cache?.read("today.copiedDay")?.first?["day"]?.string
        } catch { report(error) }
        do { outbox = try EntryOutbox(directory: root, owner: auth.user.id) }
        catch { queueUnavailable = true; report(error, as: "No se pudo abrir la cola de cambios de esta cuenta.") }
        do {
            var queue = try RecordOutbox(directory: root, owner: auth.user.id)
            try recoverSearchIndexConflicts(&queue)
            recordOutbox = queue
        }
        catch { queueUnavailable = true; report(error, as: "No se pudo abrir la cola de cambios de esta cuenta.") }
        changedRecords()
        prefs = cached("prefs", ["select": "data"])?.first?.object("data") ?? [:]
        if !anonymous {
            do {
                bodyPhotoOutbox = try BodyPhotoOutbox(root: root, owner: auth.user.id)
                bodyPhotoOperations = bodyPhotoOutbox?.operations ?? []
            } catch { report(error, as: "No se pudieron abrir las fotos pendientes.") }
        }
    }

    // Older clients compared an omitted search vector to SQL NULL. Only that
    // derived update can be dropped. Preserve the diary operation and its UUID.
    private func recoverSearchIndexConflicts(_ queue: inout RecordOutbox) throws {
        let stale = queue.operations.filter {
            $0.resource == "foods" && $0.kind == .update && $0.attempted
                && $0.failure == "Records changed after review or are unavailable"
                && $0.body?.object?.keys.sorted() == ["embedding"] && $0.expected == ["embedding": .null]
                && $0.filter["id"]?.hasPrefix("eq.") == true
        }
        guard !stale.isEmpty else { return }
        let ids = Set(stale.map(\.id))
        let foods = Set(stale.compactMap { $0.filter["id"] })
        var kept = queue.operations.filter { !ids.contains($0.id) }
        for i in kept.indices {
            let entry = kept[i]
            guard entry.resource == "entries", entry.kind == .insert, !entry.attempted,
                  entry.failure == "Primero revisa el alimento, la receta o la etiqueta de este registro.",
                  let food = entry.body?.object?["food_id"]?.string, foods.contains("eq." + food),
                  !kept.contains(where: { $0.failure != nil && depends(entry, on: $0) }) else { continue }
            kept[i].failure = nil
        }
        try queue.replace(kept)
    }

    private func reset() {
        catalogTask?.cancel()
        catalogTask = nil
        journalCatalog = JournalCatalog()
        confirmedCatalog = JournalCatalog()
        journalCatalogLoading = false
        drainTask?.cancel()
        drainTask = nil
        retryTask?.cancel()
        retryTask = nil
        bodyPrefetchTask?.cancel()
        bodyPrefetchTask = nil
        bodyPhotoTask?.cancel()
        bodyPhotoTask = nil
        bodyPhotoRetry?.cancel()
        bodyPhotoRetry = nil
        bodyPhotoOutbox = nil
        bodyPhotoOperations = []
        bodyPhotosSyncing = false
        bodyPhotoFailures = 0
        undoTask?.cancel()
        undoAction = nil
        undoTitle = nil
        noticeTask?.cancel()
        notice = nil
        errorMessage = nil
        identity = UUID()
        owner = nil
        email = ""
        anonymous = false
        theme = UserDefaults.standard.string(forKey: "nutri.theme") ?? "system"
        prefs = [:]
        cache = nil
        dayCacheVersion = [:]
        outbox = nil
        recordOutbox = nil
        syncProblems = []
        queueUnavailable = false
        mutationWaiters.values.forEach { $0.resume(throwing: CancellationError()) }
        mutationWaiters.removeAll()
        knownRows.removeAll()
        knownRPC.removeAll()
        confirmedReferences.removeAll()
        recordCacheVersion += 1
        pending = 0
        logFood = nil
        newFood = nil
        copiedDay = nil
        entryVersion += 1
    }

    func bootstrap() async {
        guard let uid = owner else { return }
        flushBodyPhotos()
        refreshJournalCatalog()
        prefetchBodyCoverage()
        do {
            let rows = try await read("prefs", ["select": "data"])
            if owner == uid {
                prefs = rows.first?.object("data") ?? [:]
                if !demoActive, !usesUITestFixture {
                    if let language = prefs["lang"]?.string, ["es", "en"].contains(language) { loginLanguage = language }
                    if let unit = prefs["units"]?.string, ["metric", "us"].contains(unit) { UserDefaults.standard.set(unit, forKey: "nutri.units") }
                }
            }
        } catch { report(error) }
        flush()
        guard !demoActive, !usesUITestFixture, !offline, owner == uid else { return }
        await checkContract()
    }

    // Compares the contract baked into this build with the one the deployed web serves.
    private func checkContract() async {
        guard let info = Bundle.main.infoDictionary, let expected = info["NutriContract"] as? String,
              let raw = info["NutriContractURL"] as? String, let url = URL(string: raw) else { return }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.httpMethod = "GET"
        guard let (data, response) = try? await URLSession(configuration: .ephemeral).data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let deployed = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["contract"] as? String else { return }
        outdated = deployed != expected
    }

    func tr(_ s: String) -> String {
        let canonical = Domain.translate(s, language: lang)
        if canonical != s { return canonical }
        if lang == "en", let value = nativeTranslations[s] { return value }
        return canonical
    }

    /// `message` (a web i18n key) replaces the raw error text; session expiry is handled first, unchanged.
    func report(_ error: Error, as message: String? = nil) {
        guard !(error is CancellationError), (error as? URLError)?.code != .cancelled else { return }
        if (error as? NutriError)?.code == Supabase.sessionExpiredCode, owner != nil, !demoActive {
            // reset() keeps the on-disk cache and outbox: pending entries sync after signing in again.
            let message = tr("Tu sesión expiró. Vuelve a iniciar sesión.")
            reset()
            errorMessage = message
            return
        }
        guard (error as? NutriError)?.code != "LOCAL_CACHE_MISS" else { return }
        // A deliberate local NutriError (no status/code) already carries its own message.
        let local = (error as? NutriError).map { $0.status == nil && $0.code == nil } ?? false
        errorMessage = tr(local ? error.localizedDescription : (message ?? error.localizedDescription))
    }

    /// Text for a sheet-level failure, like the web: a fixed message (`key`) for backend/network failures,
    /// while deliberate local messages and session expiry pass through. `networkOnly` maps only URLError
    /// (web shows `e.message || fallback`, so server messages stay).
    func failure(_ error: Error, _ key: String, networkOnly: Bool = false) -> String {
        let local = (error is FeatureError) || ((error as? NutriError).map { $0.status == nil && $0.code == nil } ?? false)
        if local || (error as? NutriError)?.code == Supabase.sessionExpiredCode { return tr(error.localizedDescription) }
        if networkOnly && !(error is URLError) { return error.localizedDescription }
        return tr(key)
    }

    func toast(_ title: String) {
        noticeTask?.cancel()
        notice = title
        noticeTask = Task {
            try? await Task.sleep(for: .seconds(4))
            if !Task.isCancelled { notice = nil }
        }
    }

    func undo(_ title: String, action: @escaping () async throws -> Void) {
        undoTask?.cancel()
        undoTitle = title
        undoAction = action
        undoTask = Task {
            try? await Task.sleep(for: .seconds(5))
            guard !Task.isCancelled else { return }
            undoTitle = nil
            undoAction = nil
        }
    }

    func performUndo() {
        let action = undoAction
        undoTask?.cancel()
        undoTitle = nil
        undoAction = nil
        Task { do { try await action?() } catch { report(error, as: "No se pudo deshacer.") } }
    }

    func cached(_ table: String, _ query: [String: String] = [:]) -> [Record]? {
        if let rows = cache?.read(AccountCache.key(table, query)) { return project(rows, table, query) }
        let complete: [Record]?
        switch table {
        case "foods": complete = confirmedCatalog.foods
        case "recipes": complete = confirmedCatalog.recipes
        case "recipe_per_100g": complete = confirmedCatalog.nutrients
        case "meal_labels": complete = cache?.read(AccountCache.key(table, ["owner": "eq." + (owner ?? "")]))
        case "targets": complete = rpcCache("target_edit_rows", [:])?.array?.compactMap(\.object)
        case "prefs": return pendingChanges.contains { $0.table == "prefs" } ? project([], table, query) : nil
        default:
            let known = pendingChanges.filter { $0.table == table }.contains { change in
                guard let row = change.after ?? change.before else { return false }
                return change.keys.allSatisfy { query[$0] == "eq." + row.text($0) }
                    || (["body_metrics", "entry_nutrients", "entries"].contains(table) && query["day"] == "eq." + row.text("day"))
            }
            if table == "entry_nutrients", let day = query["day"], day.hasPrefix("eq."),
               outbox?.operations.contains(where: { $0.row?.text("day") == String(day.dropFirst(3)) }) == true {
                return project([], table, query)
            }
            if table == "body_metrics", query == Self.bodyHistoryQuery() {
                let localRows = project([], table, query)
                return localRows.isEmpty ? nil : localRows
            }
            return known ? project([], table, query) : nil
        }
        guard let complete else { return nil }
        let result = project(complete, table, [:]).filter { RecordChange.matches($0, query) }
        // Apply ordering and projection to complete snapshots, including queries never opened online.
        let select = query["select"].map { Set($0.components(separatedBy: ",")) }
        let offset = query["offset"].flatMap(Int.init) ?? 0
        let limit = query["limit"].flatMap(Int.init) ?? 1000
        let ordered = RecordChange.ordered(result, query: query)
        return ordered.dropFirst(offset).prefix(limit).map { row in select.map { columns in row.filter { columns.contains($0.key) } } ?? row }
    }

    private var pendingChanges: [RecordChange] {
        (recordOutbox?.operations ?? []).filter { $0.failure == nil }.flatMap(\.changes)
    }

    private func project(_ rows: [Record], _ table: String, _ query: [String: String]) -> [Record] {
        if table == "prefs" {
            let patches = (recordOutbox?.operations ?? []).filter { $0.failure == nil && $0.resource == "merge_prefs" }
            guard !patches.isEmpty else { return rows }
            var data = rows.first?.object("data") ?? [:]
            for patch in patches { data.merge(patch.body?.object?.object("patch") ?? [:]) { _, new in new } }
            return [["data": .object(data)]]
        }
        let rows = RecordChange.apply(pendingChanges, rows, table: table, query: query, pending: true)
        if table == "entry_nutrients" {
            var entries = rows
            if let day = query["day"], day.hasPrefix("eq.") {
                entries = queuedDay(entries, String(day.dropFirst(3)))
            }
            let related = catalogEntryChanges(entries, after: pendingChanges)
            return RecordChange.apply(related, entries, table: table, query: query)
        }
        if table == "daily_totals" {
            let days = Set(pendingChanges.filter { $0.table == "entry_nutrients" }.flatMap { [$0.before?.text("day"), $0.after?.text("day")].compactMap { $0 } })
                .union((outbox?.operations ?? []).compactMap { $0.row?.text("day") ?? $0.payload["day"]?.string })
            let changes = days.compactMap { day -> RecordChange? in
                guard let entries = cached("entry_nutrients", Self.entriesQuery(day)), let owner else { return nil }
                let total = Domain.totals(entries).merging(["owner": .string(owner), "day": .string(day)]) { _, new in new }
                return RecordChange(table, keys: ["day"], before: ["day": .string(day)], after: entries.isEmpty ? nil : total)
            }
            return RecordChange.apply(changes, rows, table: table, query: query)
        }
        return rows
    }

    func rememberBodyDay(_ day: String, row: Record?) throws {
        let key = AccountCache.key("body_metrics", ["day": "eq.\(day)"])
        if !pendingChanges.contains(where: { $0.table == "body_metrics" && ($0.after ?? $0.before)?.text("day") == day }) {
            try cache?.write(key, row.map { [$0] } ?? [])
        }
        dayCacheVersion[key, default: 0] += 1
    }

    var bodyDraftDirectory: URL { root }

    static func isMissingOfflineData(_ error: Error) -> Bool {
        (error as? NutriError)?.code == "LOCAL_CACHE_MISS" || transportFailure(error)
    }

    static func bodyHistoryQuery() -> [String: String] {
        ["select": "day,metrics", "day": "gte.\(Day.key(addingDays(-179, to: Date())))", "order": "day.asc"]
    }

    func captureUncachedBody(_ day: String, metrics: Record, note: JSONValue) async throws -> Record? {
        guard let owner, Day.date(day).map(Day.key) == day else { throw CancellationError() }
        guard !metrics.isEmpty || note.string?.isEmpty == false else { return nil }
        guard metrics.values.allSatisfy({ value in
            if case .number(let number) = value { return number.isFinite && number >= 0 }
            return false
        }) else { throw NutriError("Valor inválido.") }
        let id = UUID()
        var row: Record = ["id": .string(id.uuidString.lowercased()), "owner": .string(owner), "day": .string(day),
                           "metrics": .object(metrics), "_uncached_capture": .bool(true)]
        if let value = note.string { row["note"] = .string(value) }
        var operation = RecordMutation(id: id, owner: owner, kind: .upsert, resource: "body_metrics", body: .object(row),
            onConflict: "owner,day", changes: [RecordChange("body_metrics", keys: ["owner", "day"], after: row)])
        operation.uncachedBodyCapture = true
        let result = try await submit(operation, optimistic: .array([.object(row)]))
        return result.array?.first?.object
    }

    static func bodyRecordFilter(_ row: Record, fields: [String]) throws -> [String: String] {
        let id = row.text("id")
        guard !id.isEmpty else { throw FeatureError("Registro no disponible.") }
        var filter = ["id": "eq.\(id)"]
        for field in fields {
            switch row[field] {
            case nil, .null: filter[field] = "is.null"
            case let .string(value): filter[field] = "eq.\(value)"
            case let value?:
                let data = try JSONEncoder().encode(value)
                filter[field] = "eq." + String(decoding: data, as: UTF8.self)
            }
        }
        return filter
    }

    static func bodyPhotosQuery(_ day: String) -> [String: String] {
        ["day": "eq.\(day)", "select": "photo_paths"]
    }

    func queueBodyPhoto(_ jpeg: Data, day: String, current: UUID) throws {
        guard identity == current, !signingOut else { throw CancellationError() }
        guard let bodyPhotoOutbox else { throw NutriError("No se pudieron abrir las fotos pendientes.") }
        try bodyPhotoOutbox.upload(jpeg, day: day)
        bodyPhotoOperations = bodyPhotoOutbox.operations
        flushBodyPhotos()
    }

    func queueBodyPhotoDeletion(_ path: String, day: String, current: UUID) throws {
        guard identity == current, !signingOut else { throw CancellationError() }
        guard let bodyPhotoOutbox else { throw NutriError("No se pudieron abrir las fotos pendientes.") }
        try bodyPhotoOutbox.delete(path, day: day)
        bodyPhotoOperations = bodyPhotoOutbox.operations
        flushBodyPhotos()
    }

    func flushBodyPhotos(resetBackoff: Bool = true) {
        if resetBackoff { bodyPhotoFailures = 0 }
        guard bodyPhotoTask == nil, networkAvailable, !signingOut, !pendingChanges.contains(where: { $0.table == "body_metrics" }), let api, let bodyPhotoOutbox,
              !bodyPhotoOutbox.operations.isEmpty else { return }
        bodyPhotoRetry?.cancel()
        bodyPhotoRetry = nil
        let current = identity
        bodyPhotosSyncing = true
        bodyPhotoTask = Task { await drainBodyPhotos(bodyPhotoOutbox, using: api, current: current) }
    }

    private func drainBodyPhotos(_ outbox: BodyPhotoOutbox, using api: Supabase, current: UUID) async {
        defer {
            if identity == current {
                bodyPhotoTask = nil
                bodyPhotosSyncing = false
            }
        }
        var attempted: Set<UUID> = []
        while identity == current, !Task.isCancelled, !signingOut, networkAvailable,
              let operation = outbox.operations.first(where: { !attempted.contains($0.id) }) {
            attempted.insert(operation.id)
            do {
                let paths = try await outbox.reconcile(operation, using: api)
                guard identity == current else { return }
                let key = AccountCache.key("body_metrics", Self.bodyPhotosQuery(operation.day))
                dayCacheVersion[key, default: 0] += 1
                do { try cache?.write(key, [["photo_paths": .array(paths.map(JSONValue.string))]]) }
                catch { report(error) }
                bodyPhotoOperations = outbox.operations
                bodyPhotoVersion += 1
            } catch {
                guard identity == current, !Task.isCancelled else { return }
                if (error as? NutriError)?.code == Supabase.sessionExpiredCode { report(error); return }
            }
        }
        guard identity == current, !outbox.operations.isEmpty, networkAvailable else { return }
        bodyPhotoFailures += 1
        let delay = min(300.0, 12.0 * pow(2.0, Double(bodyPhotoFailures - 1)))
        bodyPhotoRetry = Task {
            try? await Task.sleep(for: .seconds(delay))
            if !Task.isCancelled { flushBodyPhotos(resetBackoff: false) }
        }
    }

    func read(_ table: String, _ query: [String: String] = [:], allowCached: Bool = true) async throws -> [Record] {
        #if DEBUG
        if let demo {
            if snapshotScenario.hasSuffix("-loading") { try await Task.sleep(for: .seconds(5)) }
            if snapshotScenario.hasSuffix("-error") { throw URLError(.notConnectedToInternet) }
            return demo.read(table, query)
        }
        #endif
        guard let owner, let api else { throw NutriError("Inicia sesión para continuar.") }
        let current = identity
        let key = AccountCache.key(table, query)
        let cachedVersion = dayCacheVersion[key, default: 0]
        let recordVersion = recordCacheVersion
        if allowCached, !networkAvailable {
            guard let rows = cached(table, query) else { throw cacheMiss() }
            return rows
        }
        do {
            let rows = try await api.rows("GET", table, query: query, owner: owner)
            try Task.checkCancellation()
            guard identity == current else { throw CancellationError() }
            offline = false
            if dayCacheVersion[key, default: 0] != cachedVersion || recordVersion != recordCacheVersion {
                if let updated = cached(table, query) { return updated }
                if ["entry_nutrients", "daily_totals", "recipe_per_100g"].contains(table) {
                    return try await read(table, query, allowCached: allowCached)
                }
            }
            rememberRows(table, rows)
            do { try cache?.write(key, rows) } catch { report(error) }
            return project(rows, table, query)
        } catch {
            if allowCached, identity == current, Self.transportFailure(error) {
                offline = true
                if let rows = cached(table, query) { return rows }
                throw cacheMiss()
            }
            throw error
        }
    }

    func insert(_ table: String, _ body: Record) async throws -> Record {
        guard let result = try await mutate("POST", table, body: .object(body)).first else {
            throw NutriError("El servidor no confirmó el registro.")
        }
        return result
    }

    func insert(_ table: String, _ body: [Record]) async throws -> [Record] {
        guard !body.isEmpty else { return [] }
        return try await mutate("POST", table, body: .array(body.map(JSONValue.object)))
    }

    func upsert(_ table: String, _ body: Record, onConflict: String) async throws -> Record {
        guard let row = try await mutate("POST", table, query: ["on_conflict": onConflict], body: .object(body), upsert: true).first else {
            throw NutriError("El servidor no confirmó el registro.")
        }
        return row
    }

    func upsert(_ table: String, _ body: [Record], onConflict: String) async throws -> [Record] {
        guard !body.isEmpty else { return [] }
        return try await mutate("POST", table, query: ["on_conflict": onConflict], body: .array(body.map(JSONValue.object)), upsert: true)
    }

    @discardableResult
    func update(_ table: String, _ query: [String: String], _ body: Record) async throws -> [Record] {
        guard !query.isEmpty else { throw NutriError("Falta el filtro de edición.") }
        // Like the web client, refresh the derived search index outside the
        // diary queue. The name and brand filters guard against a later rename.
        if table == "foods", body.keys.sorted() == ["embedding"],
           query["id"]?.hasPrefix("eq.") == true, query["name"] != nil, query["brand"] != nil {
            guard let owner, let api, !signingOut, networkAvailable, !offline, !demoActive else { return [] }
            var filter = query
            filter["owner"] = "eq." + owner
            filter["select"] = "id"
            return try await api.rows("PATCH", table, query: filter, body: .object(body),
                                      prefer: "return=representation", owner: owner)
        }
        return try await mutate("PATCH", table, query: query, body: .object(body))
    }

    @discardableResult
    func delete(_ table: String, _ query: [String: String]) async throws -> [Record] {
        guard !query.isEmpty else { throw NutriError("Falta el filtro de borrado.") }
        return try await mutate("DELETE", table, query: query)
    }

    private func mutate(_ method: String, _ table: String, query: [String: String] = [:], body: JSONValue? = nil,
                        upsert: Bool = false) async throws -> [Record] {
        #if DEBUG
        if demo != nil {
            let result = demo?.mutate(method, table, query: query, body: body) ?? []
            guard !result.isEmpty else { throw NutriError("Ningún registro cambió.", code: "PGRST116") }
            journalMutation(method, table, body: body, rows: result)
            return result
        }
        #endif
        guard let owner else { throw NutriError("Inicia sesión para continuar.") }
        if method != "POST", matchingRows(table, query).isEmpty {
            guard !(try await read(table, query)).isEmpty else {
                throw NutriError("Ningún registro cambió. Revisa que existe y que tienes acceso.", code: "PGRST116")
            }
        }
        let operation = try tableMutation(method, table, owner: owner, query: query, body: body, upsert: upsert)
        let optimistic = operation.changes.filter { $0.table == table }.compactMap { method == "DELETE" ? $0.before : $0.after }
        let result = try await submit(operation, optimistic: .array(optimistic.map(JSONValue.object)))
        let rows = result.array?.compactMap(\.object) ?? []
        if rows.isEmpty && method != "POST" && query["id"] != nil {
            throw NutriError("Ningún registro cambió. Revisa que existe y que tienes acceso.", code: "PGRST116")
        }
        return rows
    }

    func rpc(_ name: String, _ body: Record = [:]) async throws -> JSONValue {
        #if DEBUG
        if demo != nil, let value = try demo?.rpc(name, body) {
            journalRecipeMutation(name, body: body, result: value)
            return value
        }
        #endif
        guard let owner, let api else { throw NutriError("Inicia sesión para continuar.") }
        if Self.offlineRPCs.contains(name) {
            let (operation, optimistic) = try rpcMutation(name, body: body, owner: owner)
            return try await submit(operation, optimistic: optimistic)
        }
        let current = identity
        let persists = ["recipe_edit_snapshot", "target_edit_rows", "targets_wizard_snapshot"].contains(name)
        if persists, !networkAvailable { return try projectedRPC(name, body, value: rpcCache(name, body)) }
        let version = recordCacheVersion
        do {
            let value = try await api.rpc(name, body, owner: owner)
            guard current == identity else { throw CancellationError() }
            if persists {
                if version == recordCacheVersion { rememberRPC(name, body, value: value) }
                return try projectedRPC(name, body, value: version == recordCacheVersion ? value : rpcCache(name, body) ?? value)
            }
            return value
        } catch {
            guard persists, current == identity, Self.transportFailure(error) else { throw error }
            offline = true
            return try projectedRPC(name, body, value: rpcCache(name, body))
        }
    }

    func setRegion(_ key: String, _ value: String) async throws {
        guard (key == "lang" && ["es", "en"].contains(value)) || (key == "units" && ["metric", "us"].contains(value)) else { return }
        try await patchPrefs([key: .string(value)])
        if key == "lang" { loginLanguage = value }
        else if !usesUITestFixture { UserDefaults.standard.set(value, forKey: "nutri.units") }
    }

    func patchPrefs(_ patch: Record) async throws {
        let current = identity
        let value = try await rpc("merge_prefs", ["patch": .object(patch)])
        guard identity == current else { throw CancellationError() }
        if demoActive {
            prefs = value.object ?? prefs.merging(patch) { _, new in new }
            do { try cache?.write(AccountCache.key("prefs", ["select": "data"]), [["data": .object(prefs)]]) }
            catch { report(error) }
        }
    }

    func ai(_ body: Record) async throws -> JSONValue {
        guard let owner, let api else { throw NutriError("El proxy requiere una sesión real.") }
        return try await api.ai(body, owner: owner)
    }

    func storage(_ method: String, _ path: String, body: Data? = nil, contentType: String? = nil) async throws -> Data {
        #if DEBUG
        if demo != nil { return try demo?.storage(method, path, body) ?? Data() }
        #endif
        guard let owner, let api else { throw NutriError("Inicia sesión para continuar.") }
        if method == "GET", path.hasPrefix("object/authenticated/body-photos/"),
           let avatar = recordOutbox?.operations.last(where: { $0.failure == nil && "object/authenticated/body-photos/" + ($0.avatar?.path ?? "") == path })?.avatar,
           let jpeg = avatar.jpeg { return jpeg }
        return try await api.storage(method, path, body: body, contentType: contentType, owner: owner)
    }

    func catalog(allowCached: Bool = true) async throws -> [Record] {
        if allowCached, offline, let foods = journalCatalog.foods { return foods }
        let limit = 1000
        let current = identity
        var all: [Record] = []
        while true {
            var query = Self.catalogQuery
            query["limit"] = String(limit)
            query["offset"] = String(all.count)
            let page: [Record]
            do { page = try await read("foods", query, allowCached: allowCached) }
            catch {
                let transport = error is URLError && (error as? URLError)?.code != .cancelled
                if allowCached, identity == current, transport || ((error as? NutriError)?.status ?? 0) >= 500,
                   let foods = journalCatalog.foods {
                    offline = true
                    return foods
                }
                throw error
            }
            all += page
            if page.count < limit { return all }
        }
    }

    func resume(reconnected: Bool = false) {
        flush(resetBackoff: true)
        flushBodyPhotos()
        refreshJournalCatalog(restart: reconnected)
        prefetchBodyCoverage()
    }

    private func prefetchBodyCoverage() {
        guard owner != nil, networkAvailable, !demoActive, !usesUITestFixture, bodyPrefetchTask == nil else { return }
        let today = ["day": "eq." + Day.key(.now)]
        let queries = [today, Self.bodyHistoryQuery()].filter { cache?.read(AccountCache.key("body_metrics", $0)) == nil }
        guard !queries.isEmpty else { return }
        let current = identity
        bodyPrefetchTask = Task {
            defer { if identity == current { bodyPrefetchTask = nil } }
            for query in queries where identity == current && !Task.isCancelled {
                do { _ = try await read("body_metrics", query) }
                catch let error as NutriError where error.code == Supabase.sessionExpiredCode { report(error); return }
                catch {}
            }
        }
    }

    private func legacyJournalCatalog() -> JournalCatalog {
        var foodRows: [Record]?
        while true {
            let query = Self.catalogQuery.merging(["offset": String(foodRows?.count ?? 0), "limit": "1000"]) { _, page in page }
            guard let page = cached("foods", query) else { break }
            foodRows = (foodRows ?? []) + page
            if page.count < 1000 { break }
        }
        return JournalCatalog(foods: foodRows, recipes: cached("recipes", ["order": "name.asc"]),
                              nutrients: cached("recipe_per_100g"), complete: false)
    }

    private func journalMutation(_ method: String, _ table: String, body: JSONValue?, rows: [Record]) {
        guard table == "recipes" || (table == "foods" && body?.object?.keys.sorted() != ["embedding"]) else { return }
        let columns = table == "recipes" ? Self.journalRecipesQuery["select"] : Self.catalogQuery["select"]
        let keys = Set(columns?.components(separatedBy: ",") ?? [])
        let data = rows.map { $0.filter { keys.contains($0.key) } }
        rememberJournalCatalog(confirmedCatalog.applying(data, toRecipes: table == "recipes", deleting: method == "DELETE"))
        refreshJournalCatalog(restart: true)
    }

    private func journalRecipeMutation(_ name: String, body: Record, result: JSONValue) {
        switch name {
        case "save_recipe_atomic", "save_recipe_checked":
            guard let id = result.string else { return }
            let row: Record = ["id": .string(id), "name": .string(cleanText(body.text("p_name"))),
                               "portions": body["p_portions"] ?? .array([])]
            journalMutation("POST", "recipes", body: nil, rows: [row])
            let foods = body.array("p_new_foods").compactMap(\.object)
            if !foods.isEmpty { journalMutation("POST", "foods", body: nil, rows: foods) }
        case "delete_recipe_with_snapshot":
            if let deleted = result.object?["recipe"]?.object {
                journalMutation("DELETE", "recipes", body: nil, rows: [deleted])
            }
        case "restore_recipe":
            if let id = result.string,
               let snapshot = try? JSONDecoder().decode(Record.self, from: Data(body.text("p_snapshot").utf8)),
               let recipe = snapshot["recipe"]?.object, recipe.text("id") == id {
                journalMutation("POST", "recipes", body: nil, rows: [recipe])
            }
        default: break
        }
    }

    func refreshJournalCatalog(restart: Bool = false) {
        guard let owner, networkAvailable else { return }
        #if DEBUG
        if let demo {
            if restart {
                rememberJournalCatalog(JournalCatalog(foods: demo.read("foods", ["limit": String(Int.max)]),
                                                recipes: demo.read("recipes", ["limit": String(Int.max)]),
                                                nutrients: demo.read("recipe_per_100g", ["limit": String(Int.max)])))
            }
            return
        }
        #endif
        guard let api, catalogTask == nil || restart else { return }
        catalogTask?.cancel()
        let current = identity
        journalCatalogLoading = true
        catalogTask = Task {
            defer {
                if current == identity, !Task.isCancelled {
                    catalogTask = nil
                    journalCatalogLoading = false
                }
            }
            do {
                async let foods = Self.catalogPages("foods", Self.catalogQuery, key: "id", api: api, owner: owner)
                async let recipes = Self.catalogPages("recipes", Self.journalRecipesQuery, key: "id", api: api, owner: owner)
                async let nutrients = Self.catalogPages("recipe_per_100g", [:], key: "recipe_id", api: api, owner: owner)
                let foodRows = try await foods
                guard current == identity, !Task.isCancelled else { return }
                if !journalCatalog.isComplete {
                    rememberJournalCatalog(.init(foods: foodRows, recipes: journalCatalog.recipes,
                                                 nutrients: journalCatalog.nutrients, complete: false))
                }
                let recipeRows = try await recipes
                guard current == identity, !Task.isCancelled else { return }
                if !journalCatalog.isComplete {
                    rememberJournalCatalog(.init(foods: foodRows, recipes: recipeRows,
                                                 nutrients: journalCatalog.nutrients, complete: false))
                }
                let nutrientRows = try await nutrients
                guard current == identity, !Task.isCancelled else { return }
                rememberJournalCatalog(.init(foods: foodRows, recipes: recipeRows, nutrients: nutrientRows))
            } catch {
                guard current == identity, !Task.isCancelled else { return }
                if (error as? NutriError)?.code == Supabase.sessionExpiredCode { report(error) }
            }
        }
    }

    private func rememberJournalCatalog(_ snapshot: JournalCatalog) {
        do { try cache?.write(Self.journalCatalogKey, [snapshot.snapshot]) }
        catch { toast(tr("No se pudo guardar el catálogo en este dispositivo.")) }
        confirmedCatalog = snapshot
        if demoActive { journalCatalog = snapshot }
        else { updateProjectedCatalog() }
    }

    private nonisolated static func catalogPages(_ table: String, _ query: [String: String], key: String,
                                                  api: Supabase, owner: String) async throws -> [Record] {
        try await loadJournalPages(query, key: key) { page in
            try await api.rows("GET", table, query: page, owner: owner)
        }
    }

    func copyDay(_ key: String) throws {
        guard owner != nil else { throw CancellationError() }
        try cache?.write("today.copiedDay", [["day": .string(key)]])
        copiedDay = key
    }

    func referencesRejectedCatalogCreation(_ operation: EntryOperation) -> Bool {
        let mutation = legacyMutation(operation, owner: operation.owner)
        return syncProblems.contains { depends(mutation, on: $0) }
    }

    func canRetrySyncProblem(_ operation: RecordMutation) -> Bool {
        let body = operation.body?.object ?? [:]
        switch operation.kind {
        case .insert: return true
        case .upsert: return operation.bodyCaptureRequest != nil
        case .update, .delete:
            return operation.expected?.isEmpty == false || operation.expectedRows?.isEmpty == false
        case .rpc:
            switch operation.resource {
            case "save_recipe_checked", "save_target_phase_checked", "save_target_override_checked", "save_targets_wizard",
                 "restore_recipe", "restore_target_override": return true
            case "edit_entry": return body.object("p_expected").isEmpty == false
            case "merge_prefs", "delete_recipe_with_snapshot", "delete_target_override": return operation.expected?.isEmpty == false
            default: return false
            }
        }
    }

    func resolveSyncProblem(_ id: UUID, account: UUID, retry: Bool) throws {
        guard identity == account, !signingOut, var queue = recordOutbox,
              var operation = queue.operations.first(where: { $0.id == id && $0.failure != nil && $0.owner == owner }) else { return }
        if retry {
            guard canRetrySyncProblem(operation) else {
                throw NutriError(tr("Abre el registro actualizado para aplicar el cambio."))
            }
            guard !syncProblems.contains(where: { depends(operation, on: $0) }) else {
                throw NutriError(tr("Resuelve primero el cambio del que depende esta operación."))
            }
            operation.failure = nil
        } else {
            let legacy = (outbox?.operations ?? []).map { legacyMutation($0, owner: $0.owner) }
            guard !(queue.operations + legacy).contains(where: { depends($0, on: operation) }) else {
                throw NutriError(tr("Resuelve primero los cambios que dependen de esta operación."))
            }
        }
        // A crash can leave a legacy entry in both files after the rejection was saved.
        if let legacy = outbox?.operations.first(where: { $0.id == id }) { try outbox?.finish(legacy, applied: false) }
        if retry { try queue.save(operation) }
        else { try queue.replace(queue.operations.filter { $0.id != id }) }
        recordOutbox = queue
        changedRecords()
        if operation.resource == "body_metrics" { bodyRecordVersion += 1 }
        flush(resetBackoff: true)
    }

    private func depends(_ operation: RecordMutation, on prerequisite: RecordMutation) -> Bool {
        guard operation.id != prerequisite.id, operation.owner == prerequisite.owner else { return false }
        var tokens = Set(prerequisite.changes.compactMap { change -> String? in
            guard let id = change.after?["id"]?.string, !id.isEmpty else { return nil }
            switch change.table {
            case "foods": return change.before == nil && confirmedCatalog.item("f:" + id) == nil ? id : nil
            case "recipes":
                let creation = prerequisite.kind == .rpc
                    ? prerequisite.resource == "restore_recipe" || (prerequisite.resource == "save_recipe_checked" && prerequisite.body?.object?["p_recipe_id"]?.string == nil)
                    : change.before == nil
                return creation && confirmedCatalog.item("r:" + id) == nil ? id : nil
            case "meal_labels":
                return change.before == nil && knownRows["meal_labels"]?[id] == nil
                    && cache?.find("meal_labels", matching: ["id": "eq." + id]).isEmpty != false ? id : nil
            case "body_metrics", "targets": return change.before == nil ? id : nil
            default: return nil
            }
        })
        if prerequisite.resource == "entries", prerequisite.kind == .insert, let body = prerequisite.body {
            tokens.formUnion((body.array ?? [body]).compactMap { $0.object?["id"]?.string })
        }
        if prerequisite.resource == "edit_entry", let revision = prerequisite.body?.object?["p_edit_id"]?.string {
            tokens.insert(revision)
        }
        let revision = "local:" + prerequisite.id.uuidString.lowercased() + ":"
        func matches(_ value: JSONValue) -> Bool {
            switch value {
            case .string(let value): return tokens.contains(value) || value.hasPrefix(revision)
            case .array(let values): return values.contains(where: matches)
            case .object(let fields): return fields.values.contains(where: matches)
            default: return false
            }
        }
        let snapshot = operation.body?.object?["p_snapshot"]?.string.flatMap { try? JSONDecoder().decode(JSONValue.self, from: Data($0.utf8)) }
        let filters = operation.filter.values.flatMap { filter -> [String] in
            if filter.hasPrefix("eq.") { return [String(filter.dropFirst(3))] }
            if filter.hasPrefix("in.(") { return filter.dropFirst(4).dropLast().split(separator: ",").map(String.init) }
            return []
        }
        return (operation.body.map(matches) ?? false) || (snapshot.map(matches) ?? false) || filters.contains(where: tokens.contains)
            || (operation.expected.map { matches(.object($0)) } ?? false)
            || (operation.expectedRows?.contains { matches(.object($0)) } ?? false)
    }

    func queuedDay(_ rows: [Record], _ day: String) -> [Record] {
        (outbox?.overlay(rows, day: day) ?? rows).map { row in
            guard row["_pending"] == .bool(true) else { return row }
            return refreshedEntryNutrition(row, catalog: journalCatalog) ?? row
        }
    }

    func addEntry(_ payload: Record, row: Record) throws {
        guard outbox != nil else { throw NutriError("La cola local no está disponible.") }
        try outbox?.insert(payload, row: row)
        changedEntries()
        flush()
    }

    func editEntry(_ id: String, patch: Record, row: Record, base: Record) throws {
        guard outbox != nil else { throw NutriError("La cola local no está disponible.") }
        try outbox?.update(id, patch: patch, row: row, base: base)
        changedEntries()
        flush()
    }

    func reorderEntries(_ changes: [Record], day: String) throws {
        guard outbox != nil else { throw NutriError("La cola local no está disponible.") }
        try outbox?.reorder(day: day, changes: changes)
        changedEntries()
        flush()
    }

    func removeEntry(_ row: Record) throws {
        guard outbox != nil else { throw NutriError("La cola local no está disponible.") }
        try outbox?.delete(row.text("id"), row: row)
        changedEntries()
        flush()
        let account = identity
        undo(tr("Registro borrado")) {
            guard self.identity == account else { throw CancellationError() }
            let fields = ["id", "day", "grams", "meal_label_id", "food_id", "recipe_id", "created_at", "edit_revision"]
            var payload = row.filter { fields.contains($0.key) }
            payload["sort_order"] = .number(row.number("sort_order") ?? 0)
            try self.addEntry(payload, row: row.merging(payload) { _, restored in restored })
        }
    }

    func clearFoodEntries(_ ids: [String], day: String) throws {
        guard outbox != nil else { throw NutriError("La cola local no está disponible.") }
        try outbox?.clearDay(day, ids: ids)
        changedEntries()
        flush()
    }

    private func changedEntries() {
        pending = (outbox?.operations.count ?? 0) + (recordOutbox?.operations.count ?? 0)
        entryVersion += 1
    }

    /// `resetBackoff`: conexión recuperada o app activa; los reintentos propios conservan el retroceso exponencial.
    func flush(resetBackoff: Bool = false) {
        if resetBackoff { drainFailures = 0 }
        guard drainTask == nil, let uid = owner, pending > 0, !signingOut, networkAvailable,
              outbox?.operations.isEmpty == false || recordOutbox?.operations.contains(where: { $0.failure == nil }) == true else { return }
        retryTask?.cancel()
        retryTask = nil
        let current = identity
        drainTask = Task { await drain(uid, current: current) }
    }

    private func acknowledge(_ operation: EntryOperation, savedRow: Record? = nil) throws {
        if operation.kind == .reorder {
            let day = operation.payload.text("day")
            let key = AccountCache.key("entry_nutrients", Self.entriesQuery(day))
            if let rows = cache?.read(key) {
                try cache?.write(key, operation.applyingOrder(to: rows, day: day, pending: false))
            }
            dayCacheVersion[key, default: 0] += 1
            return
        }
        if let ids = operation.clearedIDs {
            let key = AccountCache.key("entry_nutrients", Self.entriesQuery(operation.payload.text("day")))
            let cleared = Set(ids)
            if let rows = cache?.read(key) { try cache?.write(key, rows.filter { !cleared.contains($0.text("id")) }) }
            dayCacheVersion[key, default: 0] += 1
            try rememberDayTotals(operation.payload.text("day"))
            return
        }
        guard let row = savedRow ?? operation.row, !row.text("day").isEmpty else { return }
        let day = row.text("day")
        let key = AccountCache.key("entry_nutrients", Self.entriesQuery(day))
        var rows = cache?.read(key) ?? []
        rows.removeAll { $0.text("id") == operation.entryID }
        if operation.kind != .delete {
            let confirmed = savedRow ?? refreshedEntryNutrition(row, catalog: confirmedCatalog) ?? row
            rows.append(confirmed.filter { $0.key != "_pending" })
        }
        try cache?.write(key, rows)
        dayCacheVersion[key, default: 0] += 1
        try rememberDayTotals(day)
    }

    static func entriesQuery(_ day: String) -> [String: String] {
        ["day": "eq." + day, "order": dayOrder]
    }

    private func drain(_ uid: String, current: UUID) async {
        defer { if identity == current { drainTask = nil } }
        while identity == current && !Task.isCancelled && !signingOut && networkAvailable {
            if let operation = recordOutbox?.operations.first(where: { $0.failure == nil }) {
                if !(await drainRecord(operation, current: current)) { return }
                continue
            }
            let candidate: EntryOperation?
            do { candidate = try outbox?.begin() }
            catch { report(error); return }
            guard let operation = candidate else { return }
            do {
                if syncProblems.contains(where: { $0.id == operation.id }) {
                    try outbox?.finish(operation, applied: false)
                    changedEntries()
                    continue
                }
                let saved = try await sendLegacy(operation, owner: uid)
                let savedRow = operation.editRequest == nil ? nil : saved.object
                guard identity == current, !Task.isCancelled else { return }
                try acknowledge(operation, savedRow: savedRow)
                try outbox?.finish(operation)
                drainFailures = 0
                changedEntries()
            } catch {
                guard identity == current, !Task.isCancelled else { return }
                let waitingForEditRPC = (error as? NutriError)?.code == "PGRST202"
                if (error as? NutriError)?.permanentWriteFailure == true && !waitingForEditRPC {
                    do {
                        guard recordOutbox != nil else { throw NutriError("La cola local no está disponible.") }
                        var rejected = legacyMutation(operation, owner: uid)
                        rejected.attempted = true
                        rejected.failure = error.localizedDescription
                        try recordOutbox?.save(rejected)
                        try outbox?.finish(operation, applied: false)
                        changedRecords()
                    }
                    catch { report(error); return }
                    changedEntries()
                    if (error as? NutriError)?.code == "PT409" && operation.editRequest != nil {
                        toast(tr("El registro cambió mientras lo editabas. Ábrelo de nuevo para guardar tu cambio."))
                    } else {
                        report(error, as: operation.kind == .clearDay ? "Error al borrar." : "No se pudo sincronizar un registro. El cambio sigue guardado en este dispositivo.")
                    }
                    continue
                }
                if error is URLError { offline = true }
                // Fallo transitorio: sin alerta (el ⛅ ya lo muestra, como la web); la sesión expirada sí vuelve al login.
                else if (error as? NutriError)?.code == Supabase.sessionExpiredCode { report(error) }
                guard identity == current else { return }
                drainFailures += 1
                let delay = min(300.0, 12.0 * pow(2.0, Double(drainFailures - 1)))
                retryTask = Task {
                    try? await Task.sleep(for: .seconds(delay))
                    if !Task.isCancelled { flush() }
                }
                return
            }
        }
    }
}

// Keep one durable snapshot so a failed refresh cannot mix pages or replace a complete catalog.
struct JournalCatalog {
    let revision = UUID()
    let foods: [Record]?
    let recipes: [Record]?
    let nutrients: [Record]?
    private let items: [String: JournalChoice]
    private let recipeNutrients: [String: Record]

    let isComplete: Bool

    init(foods: [Record]? = nil, recipes: [Record]? = nil, nutrients: [Record]? = nil, complete: Bool = true) {
        self.foods = foods
        self.recipes = recipes
        self.nutrients = nutrients
        isComplete = complete && foods != nil && recipes != nil && nutrients != nil
        let choices = (foods ?? []).map { JournalChoice($0, isRecipe: false) }
            + (recipes ?? []).map { JournalChoice($0, isRecipe: true) }
        items = Dictionary(choices.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        recipeNutrients = Dictionary((nutrients ?? []).map { ($0.text("recipe_id"), $0) }, uniquingKeysWith: { first, _ in first })
    }

    init(snapshot: Record) {
        self.init(foods: snapshot["foods"]?.array?.compactMap(\.object),
                  recipes: snapshot["recipes"]?.array?.compactMap(\.object),
                  nutrients: snapshot["recipe_per_100g"]?.array?.compactMap(\.object),
                  complete: snapshot["complete"]?.bool == true)
    }

    var snapshot: Record {
        let data: Record = ["foods": foods, "recipes": recipes, "recipe_per_100g": nutrients].compactMapValues {
            $0.map { .array($0.map(JSONValue.object)) }
        }
        return data.merging(["complete": .bool(isComplete)]) { _, value in value }
    }

    func item(_ id: String) -> JournalChoice? { items[id] }
    func recipeMeta(_ id: String) -> Record? { recipeNutrients[id] }

    func applying(_ rows: [Record], toRecipes: Bool, deleting: Bool) -> JournalCatalog {
        let changed = Set(rows.map { $0.text("id") })
        let previous = toRecipes ? recipes : foods
        let remaining = (previous ?? []).filter { !changed.contains($0.text("id")) }
        let next = remaining + (deleting ? [] : rows)
        if toRecipes {
            return .init(foods: foods, recipes: next,
                         nutrients: nutrients?.filter { !changed.contains($0.text("recipe_id")) }, complete: isComplete)
        }
        return .init(foods: next, recipes: recipes, nutrients: nutrients, complete: isComplete)
    }

    func search(_ query: String, frequent: [JournalChoice], water: String) -> [JournalChoice] {
        let term = JournalChoice.normalize(query)
        guard !term.isEmpty else { return [] }
        let uses = Dictionary(frequent.map { ($0.id, $0.row.number("_frequency") ?? 0) }, uniquingKeysWith: max)
        let matches = items.values.compactMap { item -> (JournalChoice, Bool)? in
            guard item.isRecipe || item.key != water, !item.isWater, let rank = item.match(term) else { return nil }
            return (item, rank)
        }
        return matches.sorted { lhs, rhs in
            if lhs.1 != rhs.1 { return lhs.1 }
            let left = uses[lhs.0.id] ?? 0
            let right = uses[rhs.0.id] ?? 0
            if left != right { return left > right }
            if lhs.0.name != rhs.0.name { return lhs.0.name < rhs.0.name }
            if lhs.0.brand != rhs.0.brand { return lhs.0.brand < rhs.0.brand }
            return lhs.0.id < rhs.0.id
        }.map(\.0)
    }
}

struct JournalChoice: Identifiable {
    let row: Record
    let key: String
    let isRecipe: Bool
    let name: String
    let brand: String
    let title: String
    let isWater: Bool
    var id: String { (isRecipe ? "r:" : "f:") + key }

    init(_ row: Record, isRecipe: Bool = false) {
        let recipe = row.text("recipe_id")
        let food = row.text("food_id")
        self.row = row
        self.isRecipe = isRecipe || !recipe.isEmpty
        key = recipe.isEmpty ? (food.isEmpty ? row.text("id") : food) : recipe
        name = Self.normalize(row.text("name").isEmpty ? row.text("item") : row.text("name"))
        brand = Self.normalize(row.text("brand"))
        title = cleanText(name + " " + brand)
        isWater = !self.isRecipe && Domain.water(row)
    }

    static func normalize(_ text: String) -> String {
        cleanText(text).folding(options: [.caseInsensitive, .diacriticInsensitive], locale: Locale(identifier: "en_US_POSIX"))
    }

    func match(_ term: String) -> Bool? {
        if name == term || brand == term || title == term { return true }
        if title.contains(term) { return false }
        return nil
    }
}

func loadJournalPages(_ query: [String: String], key: String,
                      fetch: ([String: String]) async throws -> [Record]) async throws -> [Record] {
    let limit = 500
    var query = query.merging(["order": "\(key).asc", "limit": String(limit)]) { _, page in page }
    var result: [Record] = []
    while true {
        try Task.checkCancellation()
        let page = try await fetch(query)
        guard !page.isEmpty else { return result }
        guard let cursor = page.last?[key]?.string, query[key] != "gt.\(cursor)" else {
            throw NutriError("No se pudo cargar el catálogo completo.")
        }
        result += page
        query[key] = "gt.\(cursor)"
    }
}
private extension Store {
    func reconcileCatalogNutrition(_ changes: [RecordChange], invalidateRecipes: Bool) throws {
        let foodRows = changes.filter { $0.table == "foods" }
        let recipeRows = changes.filter { $0.table == "recipes" }
        let foodIDs = Set(foodRows.compactMap { ($0.after ?? $0.before)?["id"]?.string })
        let recipeIDs = Set(recipeRows.compactMap { ($0.after ?? $0.before)?["id"]?.string })
        guard !foodIDs.isEmpty || !recipeIDs.isEmpty else { return }
        let foods = Dictionary(foodRows.compactMap(\.after).map { ($0.text("id"), $0) }, uniquingKeysWith: { _, last in last })
        let recipes = Dictionary(recipeRows.compactMap(\.after).map { ($0.text("id"), $0) }, uniquingKeysWith: { _, last in last })
        let nutrientRows = changes.filter { $0.table == "recipe_per_100g" }.compactMap(\.after)
        let recipeNutrition = Dictionary(nutrientRows.map { ($0.text("recipe_id"), $0) }, uniquingKeysWith: { _, last in last })
        try cache?.reconcile("entry_nutrients") { query, rows in
            let columns = query["select"].map { Set($0.split(separator: ",").map(String.init)) }
            var updated: [Record] = []
            for row in rows {
                if let columns,
                   (!foodIDs.isEmpty && !columns.contains("food_id")
                    || (!recipeIDs.isEmpty || invalidateRecipes) && !columns.contains("recipe_id")) { return nil }
                let foodID = row.text("food_id"), recipeID = row.text("recipe_id")
                let item: Record
                let meta: Record
                if foodIDs.contains(foodID) {
                    guard let food = foods[foodID] else { return nil }
                    item = food
                    meta = food
                } else if !recipeID.isEmpty, recipeIDs.contains(recipeID) || invalidateRecipes {
                    guard let recipe = recipes[recipeID], let nutrition = recipeNutrition[recipeID] else { return nil }
                    item = recipe
                    meta = nutrition
                } else {
                    updated.append(row)
                    continue
                }
                guard let grams = row.number("grams") else { return nil }
                var next = row.merging(Domain.scaled(meta, grams: grams)) { _, new in new }
                if let name = item["name"] { next["item"] = name }
                if !foodID.isEmpty { next["brand"] = meta["brand"] ?? .null }
                updated.append(columns.map { selected in next.filter { selected.contains($0.key) } } ?? next)
            }
            return updated
        }
        try cache?.reconcile("daily_totals") { query, rows in
            let columns = query["select"].map { Set($0.split(separator: ",").map(String.init)) }
            let totals = rows.compactMap { row -> Record? in
                let day = row.text("day")
                guard !day.isEmpty, let entries = cache?.read(AccountCache.key("entry_nutrients", Self.entriesQuery(day))),
                      !entries.isEmpty, entries.count < 1000 else { return nil }
                var next = Domain.totals(entries)
                next["owner"] = row["owner"]
                next["day"] = row["day"]
                return columns.map { selected in next.filter { selected.contains($0.key) } } ?? next
            }
            return totals.count == rows.count ? totals : nil
        }
    }

    static let offlineRPCs: Set<String> = ["merge_prefs", "save_recipe_checked", "delete_recipe_with_snapshot", "restore_recipe",
        "save_target_phase_checked", "save_target_override_checked", "delete_target_override", "restore_target_override", "save_targets_wizard"]

    static func transportFailure(_ error: Error) -> Bool {
        if let url = error as? URLError {
            return [.notConnectedToInternet, .networkConnectionLost, .timedOut, .cannotFindHost,
                    .cannotConnectToHost, .dnsLookupFailed, .resourceUnavailable, .dataNotAllowed,
                    .internationalRoamingOff].contains(url.code)
        }
        let status = (error as? NutriError)?.status ?? 0
        return status >= 500 || status == 408 || status == 429
    }

    func cacheMiss() -> NutriError { NutriError(cacheMissMessage, code: "LOCAL_CACHE_MISS") }

    func rememberRows(_ table: String, _ rows: [Record]) {
        for row in rows where !row.text("id").isEmpty {
            knownRows[table, default: [:]][row.text("id"), default: [:]].merge(row) { _, new in new }
        }
    }

    func matchingRows(_ table: String, _ query: [String: String]) -> [Record] {
        let loaded = knownRows[table]?.values.filter { RecordChange.matches($0, query) } ?? []
        let cached = cached(table, query) ?? []
        let rows = loaded + (loaded.isEmpty && cached.isEmpty ? cache?.find(table, matching: query) ?? [] : []) + cached
        var byID: [String: Record] = [:]
        for row in rows where !row.text("id").isEmpty {
            byID[row.text("id"), default: [:]].merge(row) { _, new in new }
        }
        return project(Array(byID.values), table, [:]).filter { RecordChange.matches($0, query) }
    }

    func tableMutation(_ method: String, _ table: String, owner: String, query: [String: String],
                       body: JSONValue?, upsert: Bool) throws -> RecordMutation {
        let kind: RecordMutation.Kind = method == "POST" ? (upsert ? .upsert : .insert) : method == "PATCH" ? .update : .delete
        let id = UUID()
        var body = body
        var changes: [RecordChange] = []
        var expected: Record?
        let filter = query.filter { $0.key != "on_conflict" }
        if kind == .insert || kind == .upsert {
            let rows = body?.object.map { [$0] } ?? body?.array?.compactMap(\.object) ?? []
            let keys = query["on_conflict"]?.components(separatedBy: ",") ?? ["id"]
            let payloads = rows.map { input -> Record in
                var payload = input
                let before: Record?
                if upsert && keys != ["id"] {
                    var match: [String: String] = [:]
                    for key in keys where !payload.text(key).isEmpty { match[key] = "eq." + payload.text(key) }
                    before = match.count == keys.count ? matchingRows(table, match).first : nil
                } else { before = nil }
                if table != "recipe_items", payload["id"] == nil, !upsert || keys == ["id"] {
                    payload["id"] = .string(UUID().uuidString.lowercased())
                }
                var row = (before ?? [:]).merging(payload) { _, new in new }
                if table != "recipe_items", row["id"] == nil { row["id"] = .string(UUID().uuidString.lowercased()) }
                if table != "recipe_items", row["owner"] == nil { row["owner"] = .string(owner) }
                if ["foods", "entries", "recipes", "body_metrics"].contains(table), row["created_at"] == nil {
                    row["created_at"] = .string(Date.ISO8601FormatStyle(includingFractionalSeconds: true).format(.now))
                }
                if table == "entries", row["sort_order"] == nil { row["sort_order"] = .number(0) }
                if table == "body_metrics", row["photo_paths"] == nil { row["photo_paths"] = .array([]) }
                if table == "targets" { row["_revision"] = localRevision(id, row: row) }
                changes.append(RecordChange(table, keys: table == "recipe_items" ? ["recipe_id", "food_id"] : keys, before: before, after: row))
                return payload
            }
            body = body?.object != nil ? payloads.first.map(JSONValue.object) : .array(payloads.map(JSONValue.object))
        } else {
            let rows = matchingRows(table, filter)
            if let first = rows.first, rows.count == 1, filter["id"] != nil {
                if kind == .update {
                    expected = Dictionary(uniqueKeysWithValues: (body?.object ?? [:]).keys.map { ($0, first[$0] ?? .null) })
                } else {
                    let fields = first.filter { !$0.key.hasPrefix("_") && $0.key != "embedding" }
                    expected = fields
                }
            }
            if rows.isEmpty, !networkAvailable { throw cacheMiss() }
            changes = rows.map { before in
                var after = before.merging(body?.object ?? [:]) { _, new in new }
                if table == "targets" { after["_revision"] = localRevision(id, row: after) }
                return RecordChange(table, before: before, after: kind == .delete ? nil : after)
            }
        }
        if table == "entries" {
            changes += changes.compactMap { change in
                let after = change.after.map(entryPreview)
                return RecordChange("entry_nutrients", keys: change.keys, before: change.before, after: after)
            }
        }
        var operation = RecordMutation(id: id, owner: owner, kind: kind, resource: table, body: body, filter: filter,
                                       expected: expected, onConflict: query["on_conflict"], changes: changes)
        if table == "targets", kind == .update || kind == .delete, query["id"] == nil {
            operation.expectedRows = changes.compactMap { $0.before?.filter { !$0.key.hasPrefix("_") } }
            if operation.expectedRows?.isEmpty == true { throw cacheMiss() }
        }
        return operation
    }

    func catalogEntryChanges(_ entries: [Record], after changes: [RecordChange]) -> [RecordChange] {
        let changedFoods = Set(changes.filter { $0.table == "foods" }.compactMap { $0.after?.text("id") })
        let changedRecipes = Set(changes.filter { $0.table == "recipe_per_100g" }.compactMap { $0.after?.text("recipe_id") })
        guard !changedFoods.isEmpty || !changedRecipes.isEmpty else { return [] }
        return entries.compactMap { entry in
            guard changedFoods.contains(entry.text("food_id")) || changedRecipes.contains(entry.text("recipe_id")) else { return nil }
            return RecordChange("entry_nutrients", before: entry, after: entryPreview(entry))
        }
    }

    func entryPreview(_ row: Record) -> Record {
        let foodID = row.text("food_id"), recipeID = row.text("recipe_id")
        let labelID = row.text("meal_label_id")
        let food = journalCatalog.item("f:" + foodID)?.row ?? knownRows["foods"]?[foodID]
        let meta = food ?? journalCatalog.recipeMeta(recipeID) ?? [:]
        let title = food?.text("name") ?? journalCatalog.item("r:" + recipeID)?.row.text("name") ?? ""
        let meal = cached("meal_labels", ["owner": "eq." + (owner ?? "")])?.first { $0.text("id") == labelID }?.text("name")
        return row.merging(Domain.scaled(meta, grams: row.number("grams") ?? 0)) { _, new in new }
            .merging(["item": .string(title), "brand": meta["brand"] ?? .null, "meal": meal.map(JSONValue.string) ?? .null]) { _, new in new }
    }

    func refreshedEntryNutrition(_ row: Record, catalog: JournalCatalog) -> Record? {
        let food = catalog.item("f:" + row.text("food_id"))?.row
        let recipe = catalog.item("r:" + row.text("recipe_id"))?.row
        guard let meta = food ?? catalog.recipeMeta(row.text("recipe_id")), let grams = row.number("grams") else { return nil }
        var next = row.merging(Domain.scaled(meta, grams: grams)) { _, new in new }
        next["item"] = (food ?? recipe)?["name"] ?? row["item"]
        next["brand"] = food?["brand"] ?? .null
        return next
    }

    func snapshotQuery(_ body: Record) -> [String: String] {
        body["p_recipe_id"]?.string.map { ["id": "eq." + $0] } ?? [:]
    }

    func rpcCache(_ name: String, _ body: Record) -> JSONValue? {
        let key = AccountCache.key("rpc." + name, snapshotQuery(body))
        let rows = cache?.read(key)
        if name == "recipe_edit_snapshot", let rows {
            return rows.first.map(JSONValue.object).map { value in
                .object(value.object?.filter { $0.key != "id" } ?? [:])
            } ?? .null
        }
        return rows.map { .array($0.map(JSONValue.object)) } ?? knownRPC[key]
    }

    func rememberRPC(_ name: String, _ body: Record, value: JSONValue) {
        let key = AccountCache.key("rpc." + name, snapshotQuery(body))
        let rows: [Record]
        if name == "recipe_edit_snapshot" {
            rows = value.object.map { [$0.merging(["id": .string(body.text("p_recipe_id"))]) { _, new in new }] } ?? []
        } else { rows = value.array?.compactMap(\.object) ?? [] }
        knownRPC[key] = value
        do { try cache?.write(key, rows) } catch { report(error) }
    }

    func projectedRPC(_ name: String, _ body: Record, value: JSONValue?) throws -> JSONValue {
        if name == "recipe_edit_snapshot" {
            let id = body.text("p_recipe_id")
            if let pending = pendingChanges.last(where: { $0.table == "rpc.recipe_edit_snapshot" && ($0.after ?? $0.before)?.text("id") == id }) {
                return pending.after.map { .object($0.filter { $0.key != "id" }) } ?? .null
            }
        } else if name == "target_edit_rows", let value {
            let rows = value.array?.compactMap(\.object) ?? []
            return .array(project(rows, "targets", [:]).map(JSONValue.object))
        } else if name == "targets_wizard_snapshot", let targetRows = rpcCache("target_edit_rows", [:])?.array?.compactMap(\.object) {
            let rows = project(targetRows, "targets", [:]).map { row -> JSONValue in
                var scope = row.filter { ["dow", "day", "valid_from", "label", "goal"].contains($0.key) }
                scope["revision"] = row["_revision"]
                return .object(scope)
            }
            if !pendingChanges.filter({ $0.table == "targets" }).isEmpty || value == nil { return .array(rows) }
        }
        guard let value else { throw cacheMiss() }
        return value
    }

    func localRevision(_ operation: UUID, row: Record) -> JSONValue {
        .string("local:" + operation.uuidString.lowercased() + ":" + row.text("id"))
    }

    func rpcMutation(_ name: String, body input: Record, owner: String) throws -> (RecordMutation, JSONValue) {
        let id = UUID()
        var changes: [RecordChange] = []
        var body = input
        for key in ["p_expected", "p_id"] {
            if let value = body[key] { body[key] = replaceReferences(value, in: confirmedReferences) }
        }
        var result: JSONValue = .null
        var expected: Record?
        switch name {
        case "merge_prefs":
            let patch = body.object("patch")
            expected = Dictionary(uniqueKeysWithValues: patch.keys.map { ($0, prefs[$0] ?? .null) })
            let row = prefs.merging(patch) { _, new in new }
            result = .object(row)
            changes.append(RecordChange("prefs", keys: ["owner"], before: ["owner": .string(owner)],
                after: ["owner": .string(owner), "data": .object(row)]))
        case "save_recipe_checked", "delete_recipe_with_snapshot", "restore_recipe":
            let recipeID = body["p_recipe_id"]?.string ?? body.text("p_creation_id")
            let query: Record = ["p_recipe_id": .string(recipeID)]
            let before: Record? = (try? projectedRPC("recipe_edit_snapshot", query, value: rpcCache("recipe_edit_snapshot", query)))?.object
            let snapshot: Record?
            if name == "save_recipe_checked" {
                var recipe: Record = before?.object("recipe") ?? ["id": .string(recipeID), "owner": .string(owner),
                    "created_at": .string(Date.ISO8601FormatStyle(includingFractionalSeconds: true).format(.now))]
                for key in ["name", "cooked_weight_g", "portions", "source"] { recipe[key] = body["p_" + key] ?? .null }
                let staged = body.array("p_new_foods").compactMap(\.object)
                changes += staged.map { food in RecordChange("foods", after: food.merging(["owner": .string(owner)]) { _, new in new }) }
                let knownIngredients = before?.array("items").compactMap(\.object) ?? []
                let items = body.array("p_items").compactMap(\.object).map { item -> JSONValue in
                    let foodID = item.text("food_id")
                    let catalogFood = journalCatalog.item("f:" + foodID)?.row
                    let original = knownIngredients.first { $0.text("food_id") == foodID }?.object("foods")
                    let food = staged.first { $0.text("id") == foodID } ?? catalogFood ?? original
                    return .object(item.merging(["recipe_id": .string(recipeID), "foods": food.map(JSONValue.object) ?? .null]) { _, new in new })
                }
                snapshot = ["recipe": .object(recipe), "items": .array(items), "revision": localRevision(id, row: recipe)]
                result = .string(recipeID)
            } else if name == "delete_recipe_with_snapshot" {
                snapshot = nil
                if let before {
                    expected = ["revision": before["revision"] ?? .null]
                    let undo = String(decoding: try JSONEncoder().encode(before), as: UTF8.self)
                    result = .object(before.merging(["undo": .string(undo)]) { _, new in new })
                } else if !networkAvailable { throw cacheMiss() }
            } else {
                let restored = try JSONDecoder().decode(Record.self, from: Data(body.text("p_snapshot").utf8))
                result = .string(restored.object("recipe").text("id"))
                snapshot = restored
            }
            let key = snapshot?.object("recipe").text("id") ?? recipeID
            let identity: Record = ["id": .string(key)]
            changes.append(RecordChange("recipes", before: before?.object("recipe") ?? identity, after: snapshot?.object("recipe")))
            changes.append(RecordChange("rpc.recipe_edit_snapshot", before: identity,
                after: snapshot?.merging(identity) { _, new in new }))
            let nutrients = snapshot.flatMap { Self.recipeNutrients($0, id: key) }
            if nutrients != nil || name == "delete_recipe_with_snapshot" {
                changes.append(RecordChange("recipe_per_100g", keys: ["recipe_id"], before: ["recipe_id": .string(key)], after: nutrients))
            }
        case "delete_target_override":
            if let row = matchingRows("targets", ["id": "eq." + body.text("p_id")]).first {
                changes.append(RecordChange("targets", before: row))
                expected = row.filter { !$0.key.hasPrefix("_") && $0.key != "created_at" }
                result = .string(String(decoding: try JSONEncoder().encode(row.filter { !$0.key.hasPrefix("_") }), as: UTF8.self))
            } else if !networkAvailable { throw cacheMiss() }
        case "restore_target_override":
            let row = try JSONDecoder().decode(Record.self, from: Data(body.text("p_snapshot").utf8))
            changes.append(RecordChange("targets", after: row.merging(["_revision": localRevision(id, row: row)]) { _, new in new }))
        case "save_target_phase_checked", "save_target_override_checked", "save_targets_wizard":
            let original = body.text("p_old_valid_from"), updated = body.text("p_new_valid_from")
            if !original.isEmpty && original != updated {
                changes += matchingRows("targets", ["valid_from": "eq." + original, "dow": "not.is.null"]).map { RecordChange("targets", before: $0) }
            }
            let rows = name == "save_target_override_checked" ? [body.object("p_row")]
                : (body.array("p_rows") + body.array("p_phase") + body.array("p_exceptions")).compactMap(\.object)
            for row in rows {
                let filter = row.number("dow").map { ["dow": "eq." + String(Int($0)), "valid_from": "eq." + row.text("valid_from")] }
                    ?? ["day": "eq." + row.text("day")]
                let expectedID = name == "save_target_override_checked" ? body.object("p_expected").text("id") : ""
                let before = matchingRows("targets", expectedID.isEmpty ? filter : ["id": "eq." + expectedID]).first
                var after = (before ?? ["id": .string(UUID().uuidString.lowercased()), "owner": .string(owner)])
                    .merging(row) { _, new in new }
                after["_revision"] = localRevision(id, row: after)
                changes.append(RecordChange("targets", before: before, after: after))
            }
        default: break
        }
        return (RecordMutation(id: id, owner: owner, kind: .rpc, resource: name, body: .object(body), expected: expected, changes: changes), result)
    }

    static func recipeNutrients(_ snapshot: Record, id: String) -> Record? {
        guard let items = snapshot["items"]?.array, !items.isEmpty else { return nil }
        let ingredients = items.compactMap { item -> (food: Record, grams: Double)? in
            guard let row = item.object, let food = row["foods"]?.object, let grams = row.number("grams") else { return nil }
            return (food, grams)
        }
        guard ingredients.count == items.count else { return nil }
        return Domain.recipePer100g(ingredients, cookedWeight: snapshot.object("recipe").number("cooked_weight_g"))?
            .merging(["recipe_id": .string(id)]) { _, new in new }
    }

    func updateProjectedCatalog() {
        guard !demoActive else { return }
        let changes = pendingChanges
        func projected(_ rows: [Record]?, _ table: String) -> [Record]? {
            guard rows != nil || changes.contains(where: { $0.table == table }) else { return nil }
            return RecordChange.apply(changes, rows ?? [], table: table, query: [:])
        }
        journalCatalog = JournalCatalog(foods: projected(confirmedCatalog.foods, "foods"), recipes: projected(confirmedCatalog.recipes, "recipes"),
            nutrients: projected(confirmedCatalog.nutrients, "recipe_per_100g"), complete: confirmedCatalog.isComplete)
    }

    func changedRecords() {
        syncProblems = recordOutbox?.operations.filter { $0.failure != nil } ?? []
        changedEntries()
        updateProjectedCatalog()
        if let data = cached("prefs", ["select": "data"])?.first?.object("data") { prefs = data }
        else if !demoActive { prefs = [:] }
    }

    func submit(_ operation: RecordMutation, optimistic: JSONValue) async throws -> JSONValue {
        guard !signingOut, owner == operation.owner, recordOutbox != nil else { throw NutriError("La cola local no está disponible.") }
        let awaitResult = networkAvailable && !offline && drainTask == nil
            && recordOutbox?.operations.contains { $0.failure == nil } == false && outbox?.operations.isEmpty != false
        do { try recordOutbox?.save(operation) }
        catch { queueUnavailable = true; throw NutriError(tr("No se pudo guardar el cambio en este dispositivo. Tu borrador sigue abierto.")) }
        queueUnavailable = outbox == nil
        changedRecords()
        guard awaitResult else { flush(); return optimistic }
        do {
            return try await withCheckedThrowingContinuation { continuation in
                mutationWaiters[operation.id] = continuation
                flush()
            }
        } catch let error as NutriError where error.code == "LOCAL_PENDING" { return optimistic }
    }

    func drainRecord(_ staged: RecordMutation, current: UUID) async -> Bool {
        guard let api else { return false }
        var operation = staged
        do {
            if syncProblems.contains(where: { depends(operation, on: $0) }) {
                throw NutriError("Resuelve primero el cambio del que depende esta operación.", code: "PT409")
            }
            operation.attempted = true
            try recordOutbox?.save(operation)
            try await uploadAvatar(operation, using: api)
            let response: JSONValue
            if let capture = operation.bodyCaptureRequest {
                response = try await api.rpc("offline_body_capture", capture, owner: operation.owner)
            } else {
                response = try await api.rpc("offline_mutation", operation.request, owner: operation.owner)
            }
            guard identity == current, !Task.isCancelled, !signingOut else { return false }
            let value = response.object?["value"] ?? response
            let snapshots = response.object?.object("snapshots") ?? [:]
            try await cleanAvatar(operation, using: api)
            guard identity == current, !Task.isCancelled, !signingOut else { return false }
            try acknowledgeRecord(operation, value: value, snapshots: snapshots)
            mutationWaiters.removeValue(forKey: operation.id)?.resume(returning: value)
            drainFailures = 0
            return true
        } catch {
            guard identity == current, !Task.isCancelled, !signingOut else { return false }
            let code = (error as? NutriError)?.code
            let retryable = ["PGRST202", "40001", "40P01"].contains(code ?? "")
            if !retryable && ((error as? NutriError)?.permanentWriteFailure == true || code == "42501") {
                do {
                    operation.failure = tr(error.localizedDescription)
                    try recordOutbox?.save(operation)
                    changedRecords()
                    if operation.resource == "body_metrics" { bodyRecordVersion += 1 }
                    mutationWaiters.removeValue(forKey: operation.id)?.resume(throwing: error)
                    toast(tr("Un cambio requiere revisión. Sigue guardado en este dispositivo."))
                    return true
                } catch { report(error) }
            }
            mutationWaiters.removeValue(forKey: operation.id)?.resume(throwing: NutriError("Pendiente", code: "LOCAL_PENDING"))
            if error is URLError { offline = true }
            if code == Supabase.sessionExpiredCode { report(error) }
            if identity == current { scheduleRecordRetry() }
            return false
        }
    }

    func scheduleRecordRetry() {
        drainFailures += 1
        let delay = min(300.0, 12.0 * pow(2.0, Double(drainFailures - 1)))
        retryTask = Task {
            try? await Task.sleep(for: .seconds(delay))
            if !Task.isCancelled { flush() }
        }
    }
}
private extension Store {
    func rememberDayTotals(_ day: String) throws {
        guard let owner, let entries = cache?.read(AccountCache.key("entry_nutrients", Self.entriesQuery(day))) else { return }
        let key: Record = ["day": .string(day), "owner": .string(owner)]
        let total = entries.isEmpty ? nil : Domain.totals(entries).merging(key) { _, new in new }
        try cache?.apply([RecordChange("daily_totals", keys: ["day"], before: key, after: total)])
    }

    func acknowledgeRecord(_ operation: RecordMutation, value: JSONValue, snapshots: Record) throws {
        var changes = operation.changes
        if operation.kind != .rpc {
            let written = value.array?.compactMap(\.object) ?? []
            let applied = written.map { row -> RecordChange in
                let original = operation.changes.first { change in
                    change.table == operation.resource && change.keys.allSatisfy { key in
                        (change.after ?? change.before)?[key] == row[key]
                    }
                }
                return RecordChange(operation.resource, keys: original?.keys ?? ["id"], before: original?.before ?? (operation.kind == .delete ? row : nil),
                                    after: operation.kind == .delete ? nil : row)
            }
            changes.removeAll { $0.table == operation.resource }
            changes += applied
            if operation.resource == "entries", operation.kind == .insert {
                changes.removeAll { $0.table == "entry_nutrients" }
                changes += written.map { RecordChange("entry_nutrients", after: entryPreview($0)) }
            }
        } else if operation.resource == "edit_entry", let row = value.object {
            changes = [RecordChange("entry_nutrients", after: row)]
        } else if operation.resource == "merge_prefs", let data = value.object {
            changes = [RecordChange("prefs", keys: ["owner"], before: ["owner": .string(operation.owner)],
                after: ["owner": .string(operation.owner), "data": .object(data)])]
        }
        var replacements: [String: String] = [:]
        if let snapshot = snapshots["recipe"]?.object, let recipe = snapshot["recipe"]?.object {
            let recipeID = recipe.text("id")
            changes.removeAll { ["recipes", "rpc.recipe_edit_snapshot", "recipe_per_100g"].contains($0.table) }
            changes.append(RecordChange("recipes", after: recipe))
            changes.append(RecordChange("recipe_per_100g", keys: ["recipe_id"], before: ["recipe_id": .string(recipeID)],
                                        after: Self.recipeNutrients(snapshot, id: recipeID)))
            changes.append(RecordChange("rpc.recipe_edit_snapshot", after: snapshot.merging(["id": .string(recipeID)]) { _, new in new }))
            replacements[localRevision(operation.id, row: recipe).string ?? ""] = snapshot.text("revision")
            rememberRPC("recipe_edit_snapshot", ["p_recipe_id": .string(recipeID)], value: .object(snapshot))
        }
        if let targets = snapshots["targets"]?.array?.compactMap(\.object) {
            let local = changes.filter { $0.table == "targets" && $0.after != nil }
            changes.removeAll { $0.table == "targets" && $0.after != nil }
            for row in targets {
                let match = local.first { change in
                    guard let after = change.after else { return false }
                    if let dow = row.number("dow") { return after.number("dow") == dow && after.text("valid_from") == row.text("valid_from") }
                    return after.text("day") == row.text("day")
                }
                if let projected = match?.after {
                    if let revision = projected["_revision"]?.string { replacements[revision] = row.text("_revision") }
                    if projected.text("id") != row.text("id") { replacements[projected.text("id")] = row.text("id") }
                }
                changes.append(RecordChange("targets", before: match?.before, after: row))
            }
        }
        if operation.resource == "body_metrics" {
            let local = operation.changes.filter { $0.table == "body_metrics" }
            for written in changes.compactMap(\.after) {
                if let projected = local.compactMap(\.after).first(where: { $0.text("day") == written.text("day") }),
                   projected.text("id") != written.text("id") { replacements[projected.text("id")] = written.text("id") }
            }
        }
        if let undo = value.object?["undo"]?.string ?? (operation.resource == "delete_target_override" ? value.string : nil),
           let before = operation.changes.first?.before {
            // A queued restore uses the exact server-side undo representation when it becomes available.
            for queued in recordOutbox?.operations ?? [] where !queued.attempted && ["restore_recipe", "restore_target_override"].contains(queued.resource) {
                let old = queued.body?.object?.text("p_snapshot") ?? ""
                guard let item = try? JSONDecoder().decode(Record.self, from: Data(old.utf8)),
                      item.text("id") == before.text("id") || item.object("recipe").text("id") == before.text("id") else { continue }
                replacements[old] = undo
            }
        }
        changes += changes.filter { $0.table == "targets" }.map { RecordChange("rpc.target_edit_rows", before: $0.before, after: $0.after) }
        try cache?.apply(changes)
        let entryDays = Set(changes.filter { $0.table == "entry_nutrients" }.compactMap { ($0.after ?? $0.before)?.text("day") })
        for day in entryDays where !day.isEmpty { try rememberDayTotals(day) }
        for change in changes {
            if let row = change.after { rememberRows(change.table, [row]) }
            else if let removed = change.before { knownRows[change.table]?.removeValue(forKey: removed.text("id")) }
        }
        let catalogChanged = changes.contains { ["foods", "recipes", "recipe_per_100g"].contains($0.table) }
        if catalogChanged {
            let base = confirmedCatalog
            // ponytail: ingredient membership is not downloaded with the catalog. Refresh recipe
            // nutrition after ingredient edits instead of guessing which recipes still match SQL.
            let invalidateRecipes = changes.contains { change in
                guard change.table == "foods", operation.kind == .update || operation.kind == .upsert else { return false }
                return (Domain.macroKeys + ["micros"]).contains { change.before?[$0] != change.after?[$0] }
            }
            if invalidateRecipes {
                try cache?.reconcile("recipe_per_100g") { _, _ in nil }
            }
            try reconcileCatalogNutrition(changes, invalidateRecipes: invalidateRecipes)
            let confirmed = JournalCatalog(foods: RecordChange.apply(changes, base.foods ?? [], table: "foods", query: [:]),
                recipes: RecordChange.apply(changes, base.recipes ?? [], table: "recipes", query: [:]),
                nutrients: invalidateRecipes ? nil : RecordChange.apply(changes, base.nutrients ?? [], table: "recipe_per_100g", query: [:]),
                complete: base.isComplete && !invalidateRecipes)
            try cache?.write(Self.journalCatalogKey, [confirmed.snapshot])
            confirmedCatalog = confirmed
            refreshJournalCatalog(restart: true)
        }
        for change in changes where change.table == "body_metrics" {
            let day = (change.after ?? change.before)?.text("day") ?? ""
            let key = AccountCache.key("body_metrics", ["day": "eq." + day])
            if !day.isEmpty, cache?.read(key) == nil { try cache?.write(key, change.after.map { [$0] } ?? []) }
        }
        if let data = changes.last(where: { $0.table == "prefs" })?.after?.object("data") {
            try cache?.write(AccountCache.key("prefs", ["select": "data"]), [["data": .object(data)]])
        }
        let stagedOperations: [RecordMutation] = recordOutbox?.operations ?? []
        var confirmedBody = operation.uncachedBodyCapture == true ? changes.first?.after : nil
        let remaining = try stagedOperations.filter { $0.id != operation.id }.map { staged -> RecordMutation in
            guard !staged.attempted else { return staged }
            if let baseline = confirmedBody,
               let rebased = try rebaseBodyEdit(staged, onto: baseline) {
                if rebased.failure == nil { confirmedBody = rebased.changes.first?.after }
                return rebased
            }
            var next = staged
            if let expected = staged.expected,
               let local = operation.changes.first(where: { change in
                   guard let after = change.after, let first = staged.changes.first, let before = first.before else { return false }
                   return after.text("id") == before.text("id") && change.table == first.table
               })?.after,
               let remote = changes.compactMap(\.after).first(where: { $0.text("id") == (replacements[local.text("id")] ?? local.text("id")) }) {
                next.expected = expected
                for (key, value) in expected where value == (local[key] ?? .null) { next.expected?[key] = remote[key] ?? .null }
            }
            next.expected = next.expected.flatMap { replaceReferences(.object($0), in: replacements).object }
            next.expectedRows = staged.expectedRows?.map { baseline in
                guard let local = operation.changes.compactMap(\.after).first(where: { $0.text("id") == baseline.text("id") }),
                      let remote = changes.compactMap(\.after).first(where: { $0.text("id") == (replacements[baseline.text("id")] ?? baseline.text("id")) }) else { return baseline }
                return baseline.map { key, value in (key, value == local[key] ? remote[key] ?? .null : value) }
                    .reduce(into: Record()) { $0[$1.0] = $1.1 }
            }
            next.body = staged.body.map { replaceReferences($0, in: replacements) }
            next.filter = staged.filter.mapValues { filter in
                guard filter.hasPrefix("eq."), let id = replacements[String(filter.dropFirst(3))] else { return filter }
                return "eq." + id
            }
            next.changes = staged.changes.map { change in
                let before = change.before.flatMap { replaceReferences(.object($0), in: replacements).object }
                let after = change.after.flatMap { replaceReferences(.object($0), in: replacements).object }
                return RecordChange(change.table, keys: change.keys, before: before, after: after)
            }
            return next
        }
        try recordOutbox?.replace(remaining)
        confirmedReferences.merge(replacements.filter { $0.key.hasPrefix("local:") || UUID(uuidString: $0.key) != nil }) { _, new in new }
        recordCacheVersion += 1
        changedRecords()
        if catalogChanged { catalogNutritionVersion += 1 }
        if operation.resource == "body_metrics" { bodyRecordVersion += 1 }
        flushBodyPhotos(resetBackoff: false)
    }

    func rebaseBodyEdit(_ operation: RecordMutation, onto baseline: Record) throws -> RecordMutation? {
        guard operation.resource == "body_metrics", operation.kind == .update, let change = operation.changes.first,
              let before = change.before, let after = change.after, before["_uncached_capture"] == .bool(true),
              before.text("day") == baseline.text("day"), var patch = operation.body?.object else { return nil }
        var result = operation
        let conflict = tr("La medida cambió en otra sesión. Revisa tu cambio guardado en este dispositivo.")
        if patch["metrics"] != nil {
            let previous = before.object("metrics"), edited = after.object("metrics")
            var metrics = baseline.object("metrics")
            for key in Set(previous.keys).union(edited.keys) where previous[key] != edited[key] {
                guard metrics[key] == previous[key] || metrics[key] == edited[key] else {
                    result.failure = conflict
                    return result
                }
                metrics[key] = edited[key]
            }
            patch["metrics"] = .object(metrics)
        }
        if let note = patch["note"], (baseline["note"] ?? .null) != (before["note"] ?? .null), (baseline["note"] ?? .null) != note {
            result.failure = conflict
            return result
        }
        result.body = .object(patch)
        result.filter = try Self.bodyRecordFilter(baseline, fields: Array(patch.keys))
        result.expected = Dictionary(uniqueKeysWithValues: patch.keys.map { ($0, baseline[$0] ?? .null) })
        result.changes = [RecordChange("body_metrics", before: baseline, after: baseline.merging(patch) { _, new in new })]
        return result
    }

    func replaceReferences(_ value: JSONValue, in replacements: [String: String]) -> JSONValue {
        switch value {
        case .string(let text): return replacements[text].map(JSONValue.string) ?? value
        case .object(let fields): return .object(fields.mapValues { replaceReferences($0, in: replacements) })
        case .array(let values): return .array(values.map { replaceReferences($0, in: replacements) })
        default: return value
        }
    }

    func uploadAvatar(_ operation: RecordMutation, using api: Supabase) async throws {
        guard let avatar = operation.avatar, let jpeg = avatar.jpeg else { return }
        guard avatar.path.hasPrefix(operation.owner + "/avatar/") else { throw NutriError("Foto de perfil inválida.", code: "22023") }
        do {
            _ = try await api.storage("POST", "object/body-photos/" + avatar.path, body: jpeg, contentType: "image/jpeg", owner: operation.owner)
        } catch {
            try Task.checkCancellation()
            guard (error as? NutriError)?.code != Supabase.sessionExpiredCode else { throw error }
            let data = try? await api.storage("GET", "object/authenticated/body-photos/" + avatar.path, owner: operation.owner)
            guard data == jpeg else { throw error }
        }
    }

    func cleanAvatar(_ operation: RecordMutation, using api: Supabase) async throws {
        guard let avatar = operation.avatar, let previous = avatar.previous, previous.hasPrefix(operation.owner + "/avatar/"),
              previous != avatar.path else { return }
        let body = try JSONEncoder().encode(["prefixes": [previous]])
        _ = try await api.storage("DELETE", "object/body-photos", body: body, contentType: "application/json", owner: operation.owner)
    }

    func legacyMutation(_ operation: EntryOperation, owner: String) -> RecordMutation {
        let filter = ["id": "eq." + operation.entryID]
        switch operation.kind {
        case .insert:
            return RecordMutation(id: operation.id, owner: owner, kind: .insert, resource: "entries", body: .object(operation.payload))
        case .update:
            if let body = operation.editRequest { return RecordMutation(id: operation.id, owner: owner, kind: .rpc, resource: "edit_entry", body: .object(body)) }
            return RecordMutation(id: operation.id, owner: owner, kind: .update, resource: "entries", body: .object(operation.payload), filter: filter)
        case .delete:
            return RecordMutation(id: operation.id, owner: owner, kind: .delete, resource: "entries", filter: filter)
        case .clearDay:
            let query = ["owner": "eq." + owner, "day": "eq." + operation.payload.text("day"),
                         "id": "in.(" + (operation.clearedIDs ?? []).joined(separator: ",") + ")"]
            return RecordMutation(id: operation.id, owner: owner, kind: .delete, resource: "entries", filter: query)
        case .reorder:
            return RecordMutation(id: operation.id, owner: owner, kind: .rpc, resource: "reorder_entries", body: .object(operation.orderRequest))
        }
    }

    func sendLegacy(_ operation: EntryOperation, owner: String) async throws -> JSONValue {
        let mutation = legacyMutation(operation, owner: owner)
        #if DEBUG
        if demo != nil {
            if mutation.kind == .rpc { return try demo?.rpc(mutation.resource, mutation.body?.object ?? [:]) ?? .null }
            let method = mutation.kind == .insert ? "POST" : mutation.kind == .update ? "PATCH" : "DELETE"
            return .array((demo?.mutate(method, "entries", query: mutation.filter, body: mutation.body) ?? []).map(JSONValue.object))
        }
        #endif
        guard let api else { throw NutriError("Inicia sesión para continuar.") }
        if referencesRejectedCatalogCreation(operation) {
            throw NutriError("Primero revisa el alimento, la receta o la etiqueta de este registro.", code: "PT409")
        }
        do {
            let result = try await api.rpc("offline_mutation", mutation.request, owner: owner)
            return result.object?["value"] ?? result
        } catch let error as NutriError where error.code == "23505" && operation.kind == .insert {
            // Older app versions could have committed the UUID before creating a server receipt.
            let filter = ["id": "eq." + operation.entryID, "owner": "eq." + owner]
            guard let row = try await api.rows("GET", "entries", query: filter, owner: owner).first,
                  ["day", "grams", "food_id", "recipe_id"].allSatisfy({ (row[$0] ?? .null) == (operation.payload[$0] ?? .null) }) else { throw error }
            return .array([.object(row)])
        }
    }
}

extension Store {
    func patchProfile(_ profile: Record, jpeg: Data?, previous: String) async throws {
        guard let owner else { throw CancellationError() }
        var profile = profile
        if let jpeg {
            let path = owner + "/avatar/" + UUID().uuidString.lowercased() + ".jpg"
            if demoActive { _ = try await storage("POST", "object/body-photos/" + path, body: jpeg, contentType: "image/jpeg") }
            profile["avatar_path"] = .string(path)
        }
        if demoActive {
            try await patchPrefs(["profile": .object(profile)])
            if previous.hasPrefix(owner + "/avatar/"), previous != profile.text("avatar_path") {
                let body = try JSONEncoder().encode(["prefixes": [previous]])
                _ = try await storage("DELETE", "object/body-photos", body: body, contentType: "application/json")
            }
            return
        }
        var (operation, optimistic) = try rpcMutation("merge_prefs", body: ["patch": .object(["profile": .object(profile)])], owner: owner)
        if jpeg != nil || !previous.isEmpty && previous != profile.text("avatar_path") {
            operation.avatar = .init(path: profile.text("avatar_path"), jpeg: jpeg, previous: previous.isEmpty ? nil : previous)
        }
        _ = try await submit(operation, optimistic: optimistic)
    }
}

extension Store {
    func activeLabels() async throws -> [Record] {
        guard let owner else { throw CancellationError() }
        let query = ["archived_at": "is.null", "order": "sort_order.asc,name.asc"]
        do {
            let rows = try await read("meal_labels", ["owner": "eq." + owner])
            return RecordChange.apply(rows.map { RecordChange("meal_labels", after: $0) }, [], table: "meal_labels", query: query)
        } catch {
            if (error as? NutriError)?.code == "LOCAL_CACHE_MISS", let rows = cached("meal_labels", query) { return rows }
            throw error
        }
    }
}

extension Store {
    var cacheMissMessage: String {
        tr("Estos datos aún no están guardados en el dispositivo. Abre esta sección con conexión e inténtalo de nuevo.")
    }

    func readFailure(_ error: Error, as message: String) -> String {
        (error as? NutriError)?.code == "LOCAL_CACHE_MISS" ? cacheMissMessage : tr(message)
    }
}
