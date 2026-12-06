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
    @Published private(set) var bodyPhotoOperations: [BodyPhotoOperation] = []
    @Published private(set) var bodyPhotosSyncing = false
    @Published private(set) var bodyPhotoVersion = 0
    @Published private(set) var entryVersion = 0
    @Published private(set) var journalCatalog = JournalCatalog()
    @Published private(set) var journalCatalogLoading = false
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
    private var bodyPhotoOutbox: BodyPhotoOutbox?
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
        journalCatalog = JournalCatalog(foods: demo.read("foods", ["limit": String(Int.max)]),
                                        recipes: demo.read("recipes", ["limit": String(Int.max)]),
                                        nutrients: demo.read("recipe_per_100g", ["limit": String(Int.max)]))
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
        defer {
            signingOut = false
            flushBodyPhotos()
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
        let previousCache = cache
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
                journalCatalog = JournalCatalog(snapshot: snapshot)
            } else {
                journalCatalog = legacyJournalCatalog()
            }
            prefs = cached("prefs", ["select": "data"])?.first?.object("data") ?? [:]
            copiedDay = cache?.read("today.copiedDay")?.first?["day"]?.string
            outbox = try EntryOutbox(directory: root, owner: auth.user.id)
            pending = outbox?.operations.count ?? 0
        } catch { report(error) }
        if !anonymous {
            do {
                bodyPhotoOutbox = try BodyPhotoOutbox(root: root, owner: auth.user.id)
                bodyPhotoOperations = bodyPhotoOutbox?.operations ?? []
            } catch { report(error, as: "No se pudieron abrir las fotos pendientes.") }
        }
    }

    private func reset() {
        catalogTask?.cancel()
        catalogTask = nil
        journalCatalog = JournalCatalog()
        journalCatalogLoading = false
        drainTask?.cancel()
        drainTask = nil
        retryTask?.cancel()
        retryTask = nil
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
        if journalCatalog.isComplete {
            if table == "recipes", query == ["order": "name.asc"] {
                return journalCatalog.recipes?.sorted { $0.text("name") < $1.text("name") }
            }
            if table == "recipe_per_100g", query.isEmpty || query == ["select": "recipe_id,kcal"] {
                return journalCatalog.nutrients
            }
        }
        return cache?.read(AccountCache.key(table, query))
    }

    func rememberBodyDay(_ day: String, row: Record?) throws {
        let key = AccountCache.key("body_metrics", ["day": "eq.\(day)"])
        try cache?.write(key, row.map { [$0] } ?? [])
        dayCacheVersion[key, default: 0] += 1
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
        guard bodyPhotoTask == nil, networkAvailable, !signingOut, let api, let bodyPhotoOutbox,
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
        if allowCached, offline, network.currentPath.status != .satisfied, let rows = cached(table, query) { return rows }
        do {
            let rows = try await api.rows("GET", table, query: query, owner: owner)
            try Task.checkCancellation()
            guard identity == current else { throw CancellationError() }
            offline = false
            if dayCacheVersion[key, default: 0] != cachedVersion, let updated = cache?.read(key) { return updated }
            do { try cache?.write(key, rows) } catch { report(error) }
            return rows
        } catch {
            let code = (error as? NutriError)?.status ?? 0
            let transport = error is URLError && (error as? URLError)?.code != .cancelled
            if allowCached, identity == current, transport || code >= 500, let rows = cached(table, query) {
                offline = true
                return rows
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
        guard let owner, let api else { throw NutriError("Inicia sesión para continuar.") }
        let current = identity
        let prefer = (upsert ? "resolution=merge-duplicates," : "") + "return=representation,missing=default"
        let rows = try await api.rows(method, table, query: query, body: body, prefer: prefer, owner: owner)
        guard current == identity else { throw CancellationError() }
        guard !rows.isEmpty else { throw NutriError("Ningún registro cambió. Revisa que existe y que tienes acceso.", code: "PGRST116") }
        journalMutation(method, table, body: body, rows: rows)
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
        let current = identity
        let value = try await api.rpc(name, body, owner: owner)
        guard current == identity else { throw CancellationError() }
        journalRecipeMutation(name, body: body, result: value)
        return value
    }

    func setRegion(_ key: String, _ value: String) async throws {
        guard (key == "lang" && ["es", "en"].contains(value)) || (key == "units" && ["metric", "us"].contains(value)) else { return }
        if key == "lang" { loginLanguage = value }
        else if !usesUITestFixture { UserDefaults.standard.set(value, forKey: "nutri.units") }
        prefs[key] = .string(value)
        try cache?.write(AccountCache.key("prefs", ["select": "data"]), [["data": .object(prefs)]])
        try await patchPrefs([key: .string(value)])
    }

    func patchPrefs(_ patch: Record) async throws {
        let current = identity
        let value = try await rpc("merge_prefs", ["patch": .object(patch)])
        guard identity == current else { throw CancellationError() }
        prefs = value.object ?? prefs.merging(patch) { _, new in new }
        do { try cache?.write(AccountCache.key("prefs", ["select": "data"]), [["data": .object(prefs)]]) }
        catch { report(error) }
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
        rememberJournalCatalog(journalCatalog.applying(data, toRecipes: table == "recipes", deleting: method == "DELETE"))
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
                journalCatalog = JournalCatalog(foods: demo.read("foods", ["limit": String(Int.max)]),
                                                recipes: demo.read("recipes", ["limit": String(Int.max)]),
                                                nutrients: demo.read("recipe_per_100g", ["limit": String(Int.max)]))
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
        journalCatalog = snapshot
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

    func queuedDay(_ rows: [Record], _ day: String) -> [Record] {
        outbox?.overlay(rows, day: day) ?? rows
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

    private func applyDayDeletion(_ operation: EntryOperation, owner: String) async throws {
        guard let ids = operation.clearedIDs, !ids.isEmpty else { throw NutriError("Falta el filtro de borrado.") }
        let day = operation.payload.text("day")
        let query = ["owner": "eq." + owner, "day": "eq." + day, "id": "in.(" + ids.joined(separator: ",") + ")"]
        #if DEBUG
        if demo != nil {
            _ = demo?.mutate("DELETE", "entries", query: query, body: nil)
            return
        }
        #endif
        guard let api else { throw NutriError("Inicia sesión para continuar.") }
        // An empty successful response also acknowledges a replay or an unsent local insert.
        _ = try await api.rows("DELETE", "entries", query: query, prefer: "return=representation", owner: owner)
    }

    private func changedEntries() {
        pending = outbox?.operations.count ?? 0
        entryVersion += 1
    }

    /// `resetBackoff`: conexión recuperada o app activa; los reintentos propios conservan el retroceso exponencial.
    func flush(resetBackoff: Bool = false) {
        if resetBackoff { drainFailures = 0 }
        guard drainTask == nil, let uid = owner, pending > 0, !signingOut else { return }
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
            return
        }
        guard let row = savedRow ?? operation.row, !row.text("day").isEmpty else { return }
        let day = row.text("day")
        let key = AccountCache.key("entry_nutrients", Self.entriesQuery(day))
        var rows = cache?.read(key) ?? []
        rows.removeAll { $0.text("id") == operation.entryID }
        if operation.kind != .delete { rows.append(row.filter { $0.key != "_pending" }) }
        try cache?.write(key, rows)
        dayCacheVersion[key, default: 0] += 1
    }

    static func entriesQuery(_ day: String) -> [String: String] {
        ["day": "eq." + day, "order": dayOrder]
    }

    private func drain(_ uid: String, current: UUID) async {
        defer { if identity == current { drainTask = nil } }
        while identity == current && !Task.isCancelled {
            let candidate: EntryOperation?
            do { candidate = try outbox?.begin() }
            catch { report(error); return }
            guard let operation = candidate else { return }
            do {
                let query = ["id": "eq." + operation.entryID]
                var savedRow: Record?
                switch operation.kind {
                case .clearDay: try await applyDayDeletion(operation, owner: uid)
                case .reorder: _ = try await rpc("reorder_entries", operation.orderRequest)
                case .insert:
                    do { _ = try await insert("entries", operation.payload) }
                    catch let error as NutriError where error.code == "23505" {
                        // A replay is successful only when this UUID exists for this owner.
                        guard let api else { throw error }
                        // A cached row cannot establish that this retry reached the server.
                        guard (try await api.rows("GET", "entries", query: query, owner: uid)).contains(where: {
                            $0.text("id") == operation.entryID
                        }) else { throw error }
                    }
                case .update:
                    if let request = operation.editRequest { savedRow = try await rpc("edit_entry", request).object }
                    else { _ = try await update("entries", query, operation.payload) }
                case .delete:
                    do { _ = try await delete("entries", query) }
                    catch let error as NutriError where error.code == "PGRST116" {
                        // A previous attempt may have deleted the UUID before a crash.
                        guard let api, (try await api.rows("GET", "entries", query: query, owner: uid)).isEmpty else {
                            throw error
                        }
                        toast(tr("El registro ya no existe."))
                    }
                }
                guard identity == current, !Task.isCancelled else { return }
                try acknowledge(operation, savedRow: savedRow)
                try outbox?.finish(operation)
                drainFailures = 0
                changedEntries()
            } catch {
                guard identity == current, !Task.isCancelled else { return }
                let waitingForEditRPC = operation.editRequest != nil && (error as? NutriError)?.code == "PGRST202"
                if (error as? NutriError)?.permanentWriteFailure == true && !waitingForEditRPC {
                    do { try outbox?.finish(operation, discardDependents: operation.kind == .insert, applied: false) }
                    catch { report(error); return }
                    changedEntries()
                    if (error as? NutriError)?.code == "PT409" && operation.editRequest != nil {
                        toast(tr("El registro cambió mientras lo editabas. Ábrelo de nuevo para guardar tu cambio."))
                    } else {
                        report(error, as: operation.kind == .clearDay ? "Error al borrar." : "No se pudo guardar un registro — se descartó.")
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
