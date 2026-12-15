import Charts
import NutriCore
import SwiftUI
import UniformTypeIdentifiers

struct BodyMetric: Identifiable {
    var id: String { key }
    let key: String
    let label: String
    let unit: String
    let category: String
    let max: Double?

    static let derived = [
        BodyMetric(key: "ffm_kg", label: "Masa libre de grasa", unit: "kg", category: "Derivadas", max: nil),
        BodyMetric(key: "imc", label: "IMC", unit: "kg/m²", category: "Derivadas", max: nil),
        BodyMetric(key: "ffmi", label: "FFMI sin normalizar", unit: "kg/m²", category: "Derivadas", max: nil)
    ]
    static let fields = [
        BodyMetric(key: "peso_kg", label: "Peso", unit: "kg", category: "Composición", max: 500),
        BodyMetric(key: "sueno_corto", label: "Sueño", unit: "h", category: "Composición", max: nil),
        BodyMetric(key: "grasa_pct", label: "Grasa corporal", unit: "%", category: "Composición", max: 80),
        BodyMetric(key: "musculo_kg", label: "Masa muscular", unit: "kg", category: "Composición", max: 120),
        BodyMetric(key: "agua_pct", label: "Agua corporal", unit: "%", category: "Composición", max: 90),
        BodyMetric(key: "agua_l", label: "Agua corporal (L)", unit: "L", category: "Composición", max: 80),
        BodyMetric(key: "hueso_kg", label: "Masa ósea", unit: "kg", category: "Composición", max: 12),
        BodyMetric(key: "grasa_visceral", label: "Grasa visceral", unit: "nivel", category: "Composición", max: 60),
        BodyMetric(key: "metabolismo_basal_kcal", label: "Metabolismo basal", unit: "kcal", category: "Composición", max: 6000),
        BodyMetric(key: "cintura_cm", label: "Cintura", unit: "cm", category: "Circunferencias", max: 300),
        BodyMetric(key: "cadera_cm", label: "Cadera", unit: "cm", category: "Circunferencias", max: 300),
        BodyMetric(key: "pecho_cm", label: "Pecho", unit: "cm", category: "Circunferencias", max: 300),
        BodyMetric(key: "cuello_cm", label: "Cuello", unit: "cm", category: "Circunferencias", max: 120),
        BodyMetric(key: "biceps_der_cm", label: "Bíceps derecho", unit: "cm", category: "Circunferencias", max: 120),
        BodyMetric(key: "biceps_izq_cm", label: "Bíceps izquierdo", unit: "cm", category: "Circunferencias", max: 120),
        BodyMetric(key: "pierna_izq_cm", label: "Pierna izquierda", unit: "cm", category: "Circunferencias", max: 150),
        BodyMetric(key: "pierna_der_cm", label: "Pierna derecha", unit: "cm", category: "Circunferencias", max: 150),
        BodyMetric(key: "pantorrilla_izq_cm", label: "Pantorrilla izquierda", unit: "cm", category: "Circunferencias", max: 100),
        BodyMetric(key: "pantorrilla_der_cm", label: "Pantorrilla derecha", unit: "cm", category: "Circunferencias", max: 100),
        BodyMetric(key: "magra_tronco_kg", label: "Magra tronco", unit: "kg", category: "Segmental", max: 60),
        BodyMetric(key: "magra_brazo_izq_kg", label: "Magra brazo izq.", unit: "kg", category: "Segmental", max: 30),
        BodyMetric(key: "magra_brazo_der_kg", label: "Magra brazo der.", unit: "kg", category: "Segmental", max: 30),
        BodyMetric(key: "magra_pierna_izq_kg", label: "Magra pierna izq.", unit: "kg", category: "Segmental", max: 30),
        BodyMetric(key: "magra_pierna_der_kg", label: "Magra pierna der.", unit: "kg", category: "Segmental", max: 30),
        BodyMetric(key: "grasa_tronco_kg", label: "Grasa tronco", unit: "kg", category: "Segmental", max: 40),
        BodyMetric(key: "grasa_brazo_izq_kg", label: "Grasa brazo izq.", unit: "kg", category: "Segmental", max: 20),
        BodyMetric(key: "grasa_brazo_der_kg", label: "Grasa brazo der.", unit: "kg", category: "Segmental", max: 20),
        BodyMetric(key: "grasa_pierna_izq_kg", label: "Grasa pierna izq.", unit: "kg", category: "Segmental", max: 20),
        BodyMetric(key: "grasa_pierna_der_kg", label: "Grasa pierna der.", unit: "kg", category: "Segmental", max: 20),
    ]

    static let englishHeaders = [
        "day": "day", "note": "note",
        "peso_kg": "weight", "grasa_pct": "body_fat", "musculo_kg": "muscle", "agua_pct": "body_water",
        "agua_l": "body_water_l",
        "hueso_kg": "bone_mass", "grasa_visceral": "visceral_fat", "metabolismo_basal_kcal": "bmr",
        "cintura_cm": "waist", "cadera_cm": "hip", "pecho_cm": "chest", "cuello_cm": "neck",
        "biceps_der_cm": "right_biceps", "biceps_izq_cm": "left_biceps",
        "pierna_izq_cm": "left_leg", "pierna_der_cm": "right_leg",
        "pantorrilla_izq_cm": "left_calf", "pantorrilla_der_cm": "right_calf",
        "magra_tronco_kg": "ffm_trunk", "magra_brazo_izq_kg": "ffm_arm_l", "magra_brazo_der_kg": "ffm_arm_r",
        "magra_pierna_izq_kg": "ffm_leg_l", "magra_pierna_der_kg": "ffm_leg_r",
        "grasa_tronco_kg": "fat_trunk", "grasa_brazo_izq_kg": "fat_arm_l", "grasa_brazo_der_kg": "fat_arm_r",
        "grasa_pierna_izq_kg": "fat_leg_l", "grasa_pierna_der_kg": "fat_leg_r",
    ]

    static let aliases = [
        "weight": "peso_kg",
        "peso": "peso_kg",
        "body_fat": "grasa_pct",
        "bodyfat": "grasa_pct",
        "body_fat_pct": "grasa_pct",
        "fat": "grasa_pct",
        "grasa": "grasa_pct",
        "muscle": "musculo_kg",
        "muscle_mass": "musculo_kg",
        "musculo": "musculo_kg",
        "water": "agua_pct",
        "body_water": "agua_pct",
        "body_water_l": "agua_l",
        "water_l": "agua_l",
        "tbw_l": "agua_l",
        "bone": "hueso_kg",
        "bone_mass": "hueso_kg",
        "visceral": "grasa_visceral",
        "visceral_fat": "grasa_visceral",
        "bmr": "metabolismo_basal_kcal",
        "waist": "cintura_cm",
        "hip": "cadera_cm",
        "hips": "cadera_cm",
        "chest": "pecho_cm",
        "neck": "cuello_cm",
        "right_biceps": "biceps_der_cm",
        "left_biceps": "biceps_izq_cm",
        "right_arm": "biceps_der_cm",
        "left_arm": "biceps_izq_cm",
        "left_leg": "pierna_izq_cm",
        "right_leg": "pierna_der_cm",
        "left_thigh": "pierna_izq_cm",
        "right_thigh": "pierna_der_cm",
        "left_calf": "pantorrilla_izq_cm",
        "right_calf": "pantorrilla_der_cm",
        "ffm_trunk": "magra_tronco_kg",
        "ffm_arm_l": "magra_brazo_izq_kg",
        "ffm_arm_r": "magra_brazo_der_kg",
        "ffm_leg_l": "magra_pierna_izq_kg",
        "ffm_leg_r": "magra_pierna_der_kg",
        "fat_trunk": "grasa_tronco_kg",
        "fat_arm_l": "grasa_brazo_izq_kg",
        "fat_arm_r": "grasa_brazo_der_kg",
        "fat_leg_l": "grasa_pierna_izq_kg",
        "fat_leg_r": "grasa_pierna_der_kg",
    ]
}

func derivedBody(_ values: Record, heightCm: Double?) -> Record {
    let weight = values.number("peso_kg").flatMap { $0 >= 0 ? $0 : nil }
    let fat = values.number("grasa_pct").flatMap { $0 >= 0 ? $0 : nil }
    let height = heightCm.flatMap { $0.isFinite && $0 > 0 ? $0 / 100 : nil }
    let lean = weight.flatMap { w in fat.map { w * (1 - $0 / 100) } }
    var result: Record = [:]
    if let lean { result["ffm_kg"] = .number((lean * 100).rounded() / 100) }
    if let height, let weight {
        result["imc"] = .number((weight / (height * height) * 10).rounded() / 10)
    }
    if let height, let lean {
        result["ffmi"] = .number((lean / (height * height) * 10).rounded() / 10)
    }
    return result
}

struct BodyImportRow: Identifiable {
    var id: String { day }
    let day: String
    let metrics: Record
    let note: String
    let warnings: [String]

    static func preview(_ text: String) throws -> [(value: Self?, preview: CatalogCSVRow)] {
        var days = Set<String>()
        return try CSV.parse(text).map { row in
            let date = ["day", "date", "fecha"].compactMap { row[$0].map(cleanText) }.first { !$0.isEmpty } ?? ""
            var warnings: [String] = []
            var metrics: Record = [:]
            for column in row.keys.sorted() {
                let normalized = column.lowercased()
                let key = BodyMetric.aliases[normalized] ?? normalized
                guard let metric = BodyMetric.fields.first(where: { $0.key == key }), let number = decimal(row[column] ?? ""), number >= 0 else { continue }
                if let max = metric.max, number > max, !warnings.contains("fuera de rango") { warnings.append("fuera de rango") }
                if let previous = metrics[key]?.number, previous != number {
                    warnings.append("Dos columnas para \(metric.label)")
                }
                metrics[key] = .number(number)
            }
            let count = metrics.count
            if isoDate(date) == nil { warnings.append("fecha") }
            else if count == 0 { warnings.append("sin medidas") }
            let valid = isoDate(date) != nil && count > 0 && !warnings.contains(where: { $0.hasPrefix("Dos columnas") })
            let note = cleanText(row["note"] ?? "").isEmpty ? cleanText(row["nota"] ?? "") : cleanText(row["note"] ?? "")
            let unique = !valid || days.insert(date).inserted
            if !unique { warnings.append("Fecha repetida") }
            let value = valid && unique ? Self(day: date, metrics: metrics, note: note, warnings: warnings) : nil
            return (value, CatalogCSVRow(label: date.isEmpty ? "—" : date, suffix: "%n medidas", count: count, warnings: warnings, valid: value != nil))
        }
    }

}

private struct BodyDraft: Codable, Equatable {
    var metrics: [String: String] = [:]
    var note: String?
    var startedWithoutBaseline: Bool?

    var isEmpty: Bool { metrics.isEmpty && note == nil }

    func requiresColdCapture(_ row: Record?) -> Bool {
        startedWithoutBaseline == true && row?["_uncached_capture"] != .bool(true)
    }

    func applying(to row: Record?) throws -> (metrics: Record, note: JSONValue) {
        var next = row?.object("metrics") ?? [:]
        for (key, value) in metrics {
            let label = BodyMetric.fields.first { $0.key == key }?.label ?? key
            next[key] = try featureNumber(value, label: label).map(JSONValue.number)
        }
        let nextNote = note.map(optionalText) ?? row?["note"] ?? .null
        return (next, nextNote)
    }

    mutating func acknowledge(_ confirmed: Self) {
        for (key, value) in confirmed.metrics where metrics[key] == value { metrics[key] = nil }
        if note == confirmed.note { note = nil }
    }
}

private struct BodyDraftFile {
    let url: URL

    init(directory: URL, owner: String, day: String) throws {
        guard UUID(uuidString: owner) != nil, let date = Day.date(day), Day.key(date) == day else {
            throw FeatureError("Registro no disponible.")
        }
        url = directory.appendingPathComponent(owner, isDirectory: true)
            .appendingPathComponent("body-drafts", isDirectory: true)
            .appendingPathComponent(day + ".json")
    }

    func read() throws -> BodyDraft {
        do { return try JSONDecoder().decode(BodyDraft.self, from: Data(contentsOf: url)) }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile { return BodyDraft() }
    }

    func write(_ draft: BodyDraft) throws {
        let manager = FileManager.default
        if draft.isEmpty {
            do { try manager.removeItem(at: url) }
            catch let error as CocoaError where error.code == .fileNoSuchFile {}
            return
        }
        var directory = url.deletingLastPathComponent()
        if !manager.fileExists(atPath: directory.path) {
            try manager.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try directory.setResourceValues(flags)
        }
        #if os(iOS)
        let options: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]
        #else
        let options: Data.WritingOptions = [.atomic]
        #endif
        try JSONEncoder().encode(draft).write(to: url, options: options)
        try manager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}

@MainActor
private enum BodyDraftWrites {
    private static var tasks: [URL: (id: UUID, task: Task<Void, Never>)] = [:]

    static func enqueue(_ file: BodyDraftFile, _ save: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let previous = tasks[file.url]?.task
        let id = UUID()
        let task = Task {
            await previous?.value
            await save()
            if tasks[file.url]?.id == id { tasks[file.url] = nil }
        }
        tasks[file.url] = (id, task)
        return task
    }

    static func wait(for file: BodyDraftFile) async { await tasks[file.url]?.task.value }
}

struct BodyView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    @Environment(\.locale) private var locale
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.nutriWindowWidth) private var windowWidth
    @FocusState private var focus: String?
    @State private var dateOpen = false
    @State private var photoDrag = false
    @State private var preparingPhotos = false
    @State private var trendHover: String?
    @State private var savedFlash = false
    @State private var importText = ""
    @State private var saveTask: Task<Void, Never>?
    @State private var day = Date()
    @State private var requestedDay: Date?
    @State private var loadingDay = true
    @State private var dayLoadFailed = false
    @State private var dayCoverageMissing = false
    @State private var dayRequest = UUID()
    @State private var values: [String: String] = [:]
    @State private var note = ""
    @State private var photos: [String] = []
    @State private var photosDay = ""
    @State private var photoLoadFailed = false
    @State private var edits = BodyDraft()
    @State private var history: [Record] = []
    @AppStorage("nutri.body.trendKey") private var trendKey = "peso_kg"
    @State private var more = false
    @State private var busy = false
    @State private var ready = false
    @State private var fileExport = FeatureFileExport()
    @State private var previewImport = false
    @State private var replace = false
    @State private var confirmDelete = false
    @State private var photoToDelete: String?
    @State private var message = ""
    @State private var selectedPhoto: String?
    @State private var importError = ""
    @State private var existingDays: Set<String> = []
    private let categories = ["Composición", "Circunferencias", "Segmental"]

    private var height: Double? { store.prefs.object("profile").number("height_cm") }
    private var favorites: [String] { store.prefs.array("fav_body").compactMap(\.string) }
    private var threshold: Double { store.prefs.number("sueno_umbral_h") ?? 6 }
    private var dayKey: String { Day.key(day) }
    private var requestedKey: String { Day.key(requestedDay ?? day) }
    private var navigationDay: Date { loadingDay ? requestedDay ?? day : day }
    private var trend: BodyMetric { (BodyMetric.fields + BodyMetric.derived).first { $0.key == trendKey } ?? BodyMetric.fields[0] }
    private var pending: Bool { !edits.isEmpty }

    #if DEBUG && os(iOS)
    private var holdsFixtureSave: Bool {
        store.demoActive && ProcessInfo.processInfo.arguments.contains("--body-draft-hold")
    }
    #endif

    private func draftFile(owner: String, day: String) throws -> BodyDraftFile? {
        var directory = store.bodyDraftDirectory
        if store.demoActive {
            #if DEBUG
            let prefix = "--body-draft-qa="
            guard let argument = ProcessInfo.processInfo.arguments.first(where: { $0.hasPrefix(prefix) }),
                  let fixture = UUID(uuidString: String(argument.dropFirst(prefix.count))) else { return nil }
            directory = directory.appendingPathComponent("BodyDraftQA", isDirectory: true)
                .appendingPathComponent(fixture.uuidString, isDirectory: true)
            #else
            return nil
            #endif
        }
        return try BodyDraftFile(directory: directory, owner: owner, day: day)
    }

    private var inheritedFat: Double? {
        guard cleanText(values["grasa_pct"] ?? "").isEmpty else { return nil }
        return history.reversed().compactMap { $0.object("metrics").number("grasa_pct") }.first { $0 >= 0 }
    }

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    dateNavigation
                    capture(columns: windowWidth < 640 ? 2 : 3).id("measurements")
                        .disabled(!ready || loadingDay)
                    photoPanel
                    trendPanel
                }
                .padding(.horizontal, 16).padding(.top, 16).padding(.bottom, 32)
                .frame(maxWidth: 768)
                .frame(maxWidth: .infinity)
            }
            .scrollDismissesKeyboard(.interactively)
            .nutriDockScrollable()
            .nutriContextAction(.body, enabled: ready && !loadingDay) {
                scroll.scrollTo("measurements", anchor: .top)
                focus = "peso_kg"
            }
        }
        .font(.nutriSans(14)).foregroundStyle(palette.text)
        .task(id: (store.owner ?? "") + ":" + requestedKey) { await loadDay() }
        .task(id: "\(store.identity):\(requestedKey):\(store.bodyPhotoVersion):\(store.networkAvailable)") {
            await loadPhotoPaths(day: requestedKey)
        }
        .task {
            await refreshHistory()
            #if DEBUG
            if store.snapshotScenario == "body-import" {
                let recorded = history.last?.text("day") ?? "2026-07-07"
                importText = "day,weight,body_fat,waist\n" + recorded + ",80.5,22,86\n2026-07-08,75,82,85\n2026-02-30,80,24,90"
                previewImport = true
            }
            #endif
        }
        .onChange(of: focus) { previous, next in if previous != nil, previous != next { autosave() } }
        .onDisappear { autosave() }
        .onChange(of: scenePhase) { _, _ in autosave() }
        .onChange(of: store.networkAvailable) { _, online in
            guard online else { return }
            if dayLoadFailed || dayCoverageMissing {
                Task {
                    await flushEdits()
                    await loadDay()
                    await refreshHistory()
                }
            } else { autosave() }
        }
        .onChange(of: store.bodyRecordVersion) { _, _ in
            guard ready, !loadingDay, !busy, !pending, focus == nil else { return }
            let row = store.cached("body_metrics", ["day": "eq." + dayKey])?.first
            dayCoverageMissing = row?["_uncached_capture"] == .bool(true)
            apply(row)
            Task { await refreshHistory() }
        }
        .nutriSectionActions([.init("importar", label: store.tr("Importar"), icon: "upload", action: openImport)])
        .preference(key: NutriPresentedModalKey.self, value: presentedModal)
        .preference(key: NutriModalVisibleKey.self, value: previewImport || selectedPhoto != nil || confirmDelete)
        .nutriFeatureExport($fileExport) { store.report($0) }
        .nutriOnExitCommand {
            if previewImport, !busy { previewImport = false }
            if confirmDelete { confirmDelete = false; photoToDelete = nil }
            if selectedPhoto != nil { selectedPhoto = nil }
        }
    }

    private var presentedModal: NutriPresentedModal? {
        if previewImport {
            return NutriPresentedModal("body-import", close: closeImport, maxWidth: 512) { importSheet }
        }
        if let selectedPhoto {
            let close = { self.selectedPhoto = nil }
            return NutriPresentedModal("body-photo", close: close, maxWidth: 640) {
                VStack {
                    PrivateBodyPhoto(path: selectedPhoto).frame(maxWidth: .infinity, maxHeight: 420)
                    Button(store.tr("Cerrar"), action: close).buttonStyle(NutriButtonStyle(.secondary, height: 44))
                        .keyboardShortcut(.cancelAction)
                }.padding(16).nutriGlass(modal: true)
            }
        }
        if confirmDelete, let path = photoToDelete {
            let close = { confirmDelete = false; photoToDelete = nil }
            let key = requestedKey
            let current = store.identity
            return NutriPresentedModal("body-delete-photo", close: close, maxWidth: 384) {
                VStack(alignment: .leading, spacing: 12) {
                    Text(store.tr("¿Eliminar la foto?")).font(.nutriDisplay(19))
                    Text(store.tr("Se borra del almacenamiento y no se puede deshacer.")).foregroundStyle(palette.text2)
                    HStack {
                        Button(store.tr("Cancelar"), action: close)
                            .buttonStyle(NutriButtonStyle(.secondary, height: 44)).keyboardShortcut(.cancelAction)
                        Spacer()
                        Button(store.tr("Eliminar foto")) {
                            close()
                            do { try store.queueBodyPhotoDeletion(path, day: key, current: current) }
                            catch { store.report(error) }
                        }.buttonStyle(NutriButtonStyle(.danger, height: 44))
                    }
                }.padding(16).nutriGlass(modal: true)
            }
        }
        return nil
    }

    private func closeImport() {
        if !busy { previewImport = false }
    }

    private var dateNavigation: some View {
        HStack {
            Button { navigate(addingDays(-1, to: navigationDay)) } label: { NutriIcon("chevron-left", size: 22) }
                .accessibilityLabel(store.tr("Día anterior"))
            Spacer()
            Button { dateOpen.toggle() } label: {
                Text(dayKey == Day.key(Date()) ? store.tr("Hoy") : day.formatted(.dateTime.weekday(.abbreviated).day().month(.abbreviated).locale(locale)))
                    .font(.nutriDisplay(18)).foregroundStyle(palette.text).frame(minWidth: 180)
            }
            .accessibilityLabel(store.tr("Elegir fecha"))
            .popover(isPresented: $dateOpen) {
                DatePicker(store.tr("Elegir fecha"), selection: Binding(get: { day }, set: { dateOpen = false; navigate($0) }), displayedComponents: .date)
                    .labelsHidden().datePickerStyle(.graphical).padding(12)
            }
            Spacer()
            Button { navigate(addingDays(1, to: navigationDay)) } label: { NutriIcon("chevron-right", size: 22) }
                .accessibilityLabel(store.tr("Día siguiente"))
        }
        .buttonStyle(NutriButtonStyle(.quiet, height: windowWidth >= 768 ? 38 : 44))
        .overlay(alignment: .trailing) {
            Group {
                if loadingDay {
                    ProgressView().controlSize(.small).accessibilityLabel(store.tr("Cargando…"))
                } else if dayLoadFailed {
                    Button { Task { await loadDay() } } label: { NutriIcon("arrow.clockwise", size: 16).frame(width: 44, height: 44) }
                        .buttonStyle(.plain).foregroundStyle(palette.danger)
                        .accessibilityLabel(store.tr("Reintentar")).help(store.tr("Reintentar"))
                }
            }.padding(.trailing, 48)
        }
    }

    private func capture(columns: Int) -> some View {
        let grid = Array(repeating: GridItem(.flexible(), spacing: 12), count: columns)
        let extra = BodyMetric.fields.dropFirst(2)
        return VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(store.tr("Medidas del día")).foregroundStyle(palette.text3)
                Spacer()
                #if DEBUG && os(iOS)
                if busy && holdsFixtureSave {
                    Text("Guardado en espera de la prueba")
                        .accessibilityIdentifier("body.draft.fixture.inFlight")
                }
                #endif
                if !message.isEmpty {
                    Text(message).font(.nutriSans(12)).foregroundStyle(palette.danger).lineLimit(1).nutriHint(message)
                    if pending {
                        Button(store.tr("Reintentar"), action: autosave)
                            .buttonStyle(NutriButtonStyle(.quiet))
                            .disabled(busy || loadingDay)
                    }
                } else if savedFlash {
                    Text(store.tr("Guardado.")).font(.nutriSans(12)).foregroundStyle(palette.accent)
                } else if dayCoverageMissing {
                    Text(store.tr("Sin conexión")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                }
            }.contentShape(Rectangle()).onTapGesture { focus = nil }
            LazyVGrid(columns: grid, spacing: 12) {
                ForEach(BodyMetric.fields.prefix(2)) { metricField($0) }
                ForEach(extra.filter { favorites.contains($0.key) }) { metricField($0, star: true) }
            }
            if !cleanText(values["peso_kg"] ?? "").isEmpty { derivedFields(grid) }
            if more {
                Text(store.tr("★ = favorito: aparece arriba junto a los principales.")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                ForEach(categories, id: \.self) { category in
                    let fields = extra.filter { $0.category == category && !favorites.contains($0.key) }
                    if !fields.isEmpty {
                        Text(store.tr(category)).font(.nutriSans(12)).foregroundStyle(palette.text3)
                        LazyVGrid(columns: grid, spacing: 12) { ForEach(fields) { metricField($0, star: true) } }
                    }
                }
            }
            Button(store.tr(more ? "Menos medidas ▴" : "Más medidas ▾")) { more.toggle() }
                .buttonStyle(.plain).font(.nutriSans(12)).foregroundStyle(palette.accent).frame(minHeight: 44)
            VStack(alignment: .leading, spacing: 4) {
                Text(store.tr("Nota")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                TextField(store.tr("Contexto del día (opcional)"), text: Binding(
                    get: { note }, set: { setEdit("note", value: $0) }
                ), axis: .vertical)
                    .lineLimit(2...8).textFieldStyle(.plain).focused($focus, equals: "note")
                    .accessibilityIdentifier("body.note")
                    .font(.nutriSans(16)).padding(.horizontal, 12).padding(.vertical, 8).frame(minHeight: 66, alignment: .topLeading)
                    .background(palette.surface2, in: RoundedRectangle(cornerRadius: 12))
                    .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(focus == "note" ? palette.accent : palette.border).allowsHitTesting(false) }
            }
        }.padding(16).nutriCard()
    }

    private func derivedFields(_ grid: [GridItem]) -> some View {
        let draft = values.compactMapValues { decimal($0).map(JSONValue.number) }
        let fat = inheritedFat
        let derived = derivedBody(draft.merging(fat.map { ["grasa_pct": .number($0)] } ?? [:]) { current, _ in current }, heightCm: height)
        let formulas = ["ffm_kg": "peso × (1 − grasa% / 100)", "imc": "peso / altura² (altura del Perfil, en m)", "ffmi": "peso × (1 − grasa% / 100) / altura². Peso y grasa de Medidas, altura del Perfil en m. Anthropometry registra el FFMI normalizado de la BIA."]
        return VStack(alignment: .leading, spacing: 8) {
            Text(store.tr("Derivadas")).font(.nutriSans(12)).foregroundStyle(palette.text3)
            LazyVGrid(columns: grid, spacing: 12) {
                ForEach(BodyMetric.derived) { metric in
                    let value = derived.number(metric.key).map { numberText($0) }
                    VStack(alignment: .leading, spacing: 4) {
                        HStack(spacing: 4) {
                            Text(store.tr(metric.label))
                                .accessibilityHidden(true)
                            NutriHintButton(text: "\(store.tr(metric.label)) = \(store.tr(formulas[metric.key] ?? ""))") {
                                NutriIcon("circle-help", size: 12)
                            }
                        }.font(.nutriSans(12)).foregroundStyle(palette.text3)
                        HStack {
                            Text(value ?? "–").font(.nutriSans(16)).monospacedDigit().foregroundStyle(palette.text2)
                            Spacer()
                            Text(metric.unit).font(.nutriSans(12)).foregroundStyle(palette.text3)
                        }.padding(.horizontal, 12).frame(height: 44)
                            .background(palette.surface2, in: RoundedRectangle(cornerRadius: 12))
                            .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(palette.border, style: StrokeStyle(dash: [4, 3])) }
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel(store.tr(metric.label))
                            .accessibilityValue(value.map { "\($0) \(metric.unit)" } ?? store.tr("Sin datos"))
                            .accessibilityIdentifier("body.derived.\(metric.key)")
                    }
                }
            }
            if let fat {
                Text(store.tr("Se calculan con tu peso del día y tu última %s registrada.")
                    .replacingOccurrences(of: "%s", with: "\(store.tr("grasa")) \(numberText(fat)) %"))
            }
            if (height ?? 0) <= 0 { Text(store.tr("IMC y FFMI sin normalizar requieren la altura del Perfil (menú de usuario).")) }
        }.font(.nutriSans(11)).foregroundStyle(palette.text3)
    }

    private func metricField(_ metric: BodyMetric, star: Bool = false) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 4) {
                Text(store.tr(metric.label))
                if let max = metric.max, let value = decimal(values[metric.key] ?? ""), value > max {
                    NutriIcon("triangle-alert", size: 12).foregroundStyle(palette.danger).nutriHint(store.tr("Valor fuera de rango — revísalo"))
                }
                Spacer(minLength: 0)
                if star {
                    let favorite = favorites.contains(metric.key)
                    Button {
                        focus = nil
                        Task { await toggleFavorite(metric.key) }
                    } label: {
                        Image(systemName: favorite ? "star.fill" : "star").foregroundStyle(favorite ? palette.accent : palette.text3)
                            .frame(minWidth: nutriTouchSize(16), minHeight: nutriTouchSize(16)).contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityLabel(store.tr(favorite ? "Quitar de favoritos" : "Marcar como favorito") + " · " + store.tr(metric.label))
                        .accessibilityIdentifier("body.favorite." + metric.key)
                        .accessibilityAddTraits(favorite ? .isSelected : [])
                }
            }.font(.nutriSans(12)).foregroundStyle(palette.text3)
            if metric.key == "sueno_corto" {
                let recorded = decimal(values[metric.key] ?? "").flatMap { $0 > 0 ? $0 : nil }
                Button {
                    focus = nil
                    setEdit(metric.key, value: recorded == nil ? draftNumber(threshold) : "")
                    autosave()
                } label: {
                    HStack(spacing: 8) {
                        NutriIcon("moon", size: 16).foregroundStyle(recorded != nil ? palette.accent : palette.text3)
                        Text(store.tr("Dormí menos de %n h")
                            .replacingOccurrences(of: "%n", with: numberText(recorded ?? threshold))).font(.nutriSans(12))
                        Spacer(minLength: 0)
                    }.padding(.horizontal, 12).frame(height: 44)
                }.buttonStyle(.plain)
                    .background(recorded != nil ? palette.accentDeep.opacity(0.15) : palette.surface2, in: RoundedRectangle(cornerRadius: 12))
                    .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(recorded != nil ? palette.accentDeep : palette.border) }
                    .accessibilityAddTraits(recorded != nil ? .isSelected : [])
            } else {
                HStack(spacing: 4) {
                    TextField("–", text: Binding(get: { values[metric.key] ?? "" }, set: { setEdit(metric.key, value: $0) }))
                        .textFieldStyle(.plain).font(.nutriSans(16)).monospacedDigit().foregroundStyle(palette.text)
                        .nutriDecimalKeyboard()
                        .focused($focus, equals: metric.key)
                        .onSubmit { focus = nil; autosave() }
                        .accessibilityLabel(store.tr(metric.label))
                        .accessibilityIdentifier("body.metric." + metric.key)
                    Text(metric.unit).font(.nutriSans(12)).foregroundStyle(palette.text3)
                }.padding(.horizontal, 12).frame(height: 44)
                    .background(palette.surface2, in: RoundedRectangle(cornerRadius: 12))
                    .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(focus == metric.key ? palette.accent : palette.border) }
            }
        }
    }

    private var photoPanel: some View {
        let key = requestedKey
        let current = store.identity
        let operations = store.bodyPhotoOperations
        let pendingPaths = Set(operations.filter { $0.day == key }.map(\.path))
        let confirmed = photosDay == key ? photos.filter { !pendingPaths.contains($0) } : []
        let uploads = operations.filter { $0.kind == .upload }.count
        let deletes = operations.count - uploads
        let title = Text(store.tr("Fotos de progreso")).foregroundStyle(palette.text3)
        return VStack(alignment: .leading, spacing: 12) {
            HStack {
                #if DEBUG && os(iOS)
                if DemoCatalogHTTP.bodyPhotoRoot != nil {
                    title.accessibilityIdentifier("body.photos.fixture")
                        .accessibilityValue(DemoCatalogHTTP.bodyPhotoStatus)
                } else {
                    title
                }
                #else
                title
                #endif
                Spacer()
                if preparingPhotos { Text(store.tr("Preparando fotos…")).font(.nutriSans(12)).foregroundStyle(palette.accent) }
            }
            if !operations.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    if uploads > 0 { Text(store.tr("Subidas de fotos pendientes (%n)").replacingOccurrences(of: "%n", with: String(uploads))) }
                    if deletes > 0 { Text(store.tr("Borrados de fotos pendientes (%n)").replacingOccurrences(of: "%n", with: String(deletes))) }
                    if !store.networkAvailable {
                        Text(store.tr("Las fotos se sincronizarán al recuperar la conexión."))
                    } else if store.bodyPhotosSyncing {
                        ProgressView(store.tr("Sincronizando fotos…")).controlSize(.small)
                    } else {
                        Button(store.tr("Reintentar")) { store.flushBodyPhotos() }
                            .buttonStyle(NutriButtonStyle(.secondary, height: 44))
                    }
                }.font(.nutriSans(12)).foregroundStyle(palette.text2)
            }
            if photoLoadFailed {
                Button {
                    Task { await loadPhotoPaths(day: key) }
                } label: {
                    Label(store.tr("No se pudieron cargar las fotos. Reintentar"), systemImage: "exclamationmark.triangle")
                }.buttonStyle(NutriButtonStyle(.secondary, height: 44))
            }
            if !confirmed.isEmpty {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 3), spacing: 8) {
                    ForEach(confirmed, id: \.self) { path in
                        Color.clear.aspectRatio(1, contentMode: .fit).overlay {
                            GeometryReader { region in
                                Button { selectedPhoto = path } label: {
                                    PrivateBodyPhoto(path: path, crop: true).frame(width: region.size.width, height: region.size.height).clipped()
                                }.buttonStyle(.plain).accessibilityLabel(store.tr("Abrir foto"))
                            }
                        }.background(palette.surface2).clipShape(RoundedRectangle(cornerRadius: 12))
                        .overlay(alignment: .topTrailing) {
                            Button {
                                photoToDelete = path
                                confirmDelete = true
                            } label: {
                                NutriIcon("x", size: 16).foregroundStyle(.white).frame(width: 44, height: 44)
                                    .background(.black.opacity(0.55), in: Circle())
                            }.buttonStyle(.plain).padding(4).accessibilityLabel(store.tr("Eliminar foto"))
                        }
                    }
                }
            }
            if store.anonymous || store.demoActive {
                Text(store.tr("En la demo no se pueden subir fotos de progreso.")).font(.nutriSans(12)).foregroundStyle(palette.text3)
            } else {
                photoPicker(day: key, current: current)
                    .buttonStyle(.plain).foregroundStyle(palette.accent).disabled(preparingPhotos)
            }
        }.padding(16).nutriCard()
            .overlay { if photoDrag { RoundedRectangle(cornerRadius: 16).strokeBorder(palette.accentDeep, lineWidth: 2).allowsHitTesting(false) } }
            .dropDestination(for: URL.self) { urls, _ in
                let supported = FeatureImage.files(urls)
                guard !store.anonymous, !store.demoActive, !preparingPhotos, !supported.isEmpty else { return false }
                Task { await uploadPhotos(.success(supported), day: key, current: current) }
                return true
            } isTargeted: { photoDrag = $0 && !store.anonymous && !store.demoActive && !preparingPhotos }
    }

    @ViewBuilder
    private func photoPicker(day: String, current: UUID) -> some View {
        let label = HStack(spacing: 8) { NutriIcon("camera", size: 18); Text(store.tr("Añadir fotos")) }.frame(minHeight: 44)
        let realPicker = FeaturePhotoPicker(onPick: { result in
            Task { await uploadPhotos(result, day: day, current: current) }
        }) { label }
        #if DEBUG && os(iOS)
        if DemoCatalogHTTP.bodyPhotoRoot != nil {
            Button {
                Task { await uploadPhotos(.success([DemoCatalogHTTP.syntheticBodyPhoto()]), day: day, current: current) }
            } label: { label }
        } else {
            realPicker
        }
        #else
        realPicker
        #endif
    }

    private var trendPanel: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(store.tr("Tendencia")).foregroundStyle(palette.text3)
                Spacer()
                NutriSelect(value: trendKey, select: { trendHover = nil; trendKey = $0 }, groups: categories.map { category in
                    NutriSelectGroup(label: store.tr(category), options: BodyMetric.fields
                        .filter { $0.category == category && $0.key != "sueno_corto" }.map { ($0.key, store.tr($0.label)) })
                }, height: 36, currentLabel: store.tr(trend.label))
                    .frame(width: 168).accessibilityLabel(store.tr("Medida a graficar"))

            }
            let points = history.compactMap { row -> (String, Double)? in
                guard let value = row.object("metrics").number(trend.key), value.isFinite else { return nil }
                return (String(row.text("day").suffix(5)), value)
            }
            if points.count < 2 {
                Text(store.tr("Registra esta medida en 2+ días para ver su tendencia."))
                    .foregroundStyle(palette.text2).frame(maxWidth: .infinity).padding(.vertical, 32)
            } else {
                Chart {
                    if let trendHover, let point = points.first(where: { $0.0 == trendHover }) {
                        RuleMark(x: .value("Fecha", point.0)).foregroundStyle(palette.border)
                            .annotation(position: .top, spacing: 4, overflowResolution: .init(x: .fit, y: .disabled)) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(point.0).foregroundStyle(palette.text)
                                    Text(store.tr(trend.label) + ": \(numberText(point.1, digits: 1)) \(trend.unit)").foregroundStyle(palette.protein)
                                }.font(.nutriSans(12)).padding(8).nutriCard(radius: 4, fill: palette.surface3)
                            }
                    }
                    ForEach(points.indices, id: \.self) { index in
                        LineMark(x: .value("Fecha", points[index].0), y: .value(trend.unit, points[index].1))
                            .interpolationMethod(.monotone).lineStyle(StrokeStyle(lineWidth: 2)).foregroundStyle(palette.protein)
                        PointMark(x: .value("Fecha", points[index].0), y: .value(trend.unit, points[index].1))
                            .symbolSize(13).foregroundStyle(palette.protein)
                            .accessibilityValue("\(numberText(points[index].1, digits: 1)) \(trend.unit)")
                    }
                }.chartYScale(domain: .automatic(includesZero: false))
                    .chartXAxis { AxisMarks(values: .automatic(desiredCount: min(points.count, 14))) { value in AxisValueLabel { if let text = value.as(String.self) { Text(text).font(.nutriSans(10)).foregroundStyle(palette.text3) } } } }
                    .chartYAxis { AxisMarks(position: .leading) { value in AxisGridLine().foregroundStyle(palette.border); AxisValueLabel { if let number = value.as(Double.self) { Text(numberText(number, digits: 1)).font(.nutriSans(10)).foregroundStyle(palette.text3) } } } }
                    .chartOverlay { proxy in
                        GeometryReader { geometry in
                            Rectangle().fill(.clear).contentShape(Rectangle()).nutriChartPoint { point in
                                guard let point, let frame = proxy.plotFrame, geometry[frame].contains(point) else {
                                    trendHover = nil
                                    return
                                }
                                let value: String? = proxy.value(atX: point.x - geometry[frame].minX)
                                #if os(iOS)
                                trendHover = trendHover == value ? nil : value
                                #else
                                trendHover = value
                                #endif
                            }
                        }
                    }
                    .frame(height: 220)
            }
        }.padding(16).nutriCard()
    }

    private var importSheet: some View {
        let parsed = Result { try BodyImportRow.preview(importText) }
        let rows = (try? parsed.get()) ?? []
        let valid = rows.compactMap(\.value)
        let collisions = valid.filter { existingDays.contains($0.day) }.count
        let parseError: String = { if case let .failure(error) = parsed { return error.localizedDescription }; return "" }()
        return CatalogCSVSheet(
            title: store.tr("Importar medidas"),
            description: store.tr("Sube o pega un CSV con una fila por día: una columna day (AAAA-MM-DD) y una columna por cada medida (%s…). Descarga la plantilla para ver los nombres exactos de las columnas.")
                .replacingOccurrences(of: "%s", with: store.lang == "en" ? "weight, body_fat, waist" : "peso_kg, grasa_pct, cintura_cm"),
            example: (store.lang == "en" ? "day,weight,body_fat,waist" : "day,peso_kg,grasa_pct,cintura_cm") + "\n2026-07-07,80.5,22,86",
            text: $importText, error: $importError, parseError: parseError, count: valid.count, busy: busy,
            close: closeImport, template: exportTemplate,
            commit: { Task { await commitImport(valid) } }
        ) {
            if collisions > 0 {
                VStack(alignment: .leading, spacing: 6) {
                    Label(store.tr("%n días del CSV ya tienen medidas registradas.").replacingOccurrences(of: "%n", with: String(collisions)), systemImage: "exclamationmark.triangle")
                    HStack {
                        Button(store.tr("Complementar")) { replace = false }.buttonStyle(NutriButtonStyle(replace ? .secondary : .primary, height: 36))
                            .accessibilityAddTraits(replace ? [] : .isSelected)
                        Button(store.tr("Reemplazar")) { replace = true }.buttonStyle(NutriButtonStyle(replace ? .primary : .secondary, height: 36))
                            .accessibilityAddTraits(replace ? .isSelected : [])
                    }
                    Text(store.tr(replace ? "Reemplazar: el CSV sustituye por completo las medidas de esos días." : "Complementar: conserva tus medidas y solo agrega o actualiza las del CSV."))
                        .font(.nutriSans(11)).foregroundStyle(palette.text3)
                }.padding(10).nutriCard(radius: 12)
            }
            CatalogCSVPreview(rows: rows.map(\.preview))
        }.task {
            do { existingDays = Set(try await store.read("body_metrics", ["select": "day"]).map { $0.text("day") }) }
            catch { if !Task.isCancelled { store.report(error) } }
        }
    }

    private func openImport() {
        Task {
            await flushEdits()
            guard !busy, !pending, !loadingDay else { return }
            importText = ""; importError = ""; replace = false
            previewImport = true
        }
    }

    private func navigate(_ date: Date) {
        Task {
            await flushEdits()
            guard !busy else { return }
            if pending, let owner = store.owner, (try? draftFile(owner: owner, day: dayKey)) == nil { return }
            if Day.key(date) == requestedKey {
                if dayLoadFailed { await loadDay() }
            } else {
                dayRequest = UUID()
                loadingDay = true
                requestedDay = date
            }
        }
    }

    private func setEdit(_ field: String, value: String) {
        guard ready, !loadingDay, let owner = store.owner else { return }
        guard value != (field == "note" ? note : values[field] ?? "") else { return }
        do {
            let file = try draftFile(owner: owner, day: dayKey)
            var changed = try file?.read() ?? edits
            if changed.isEmpty, dayCoverageMissing,
               store.cached("body_metrics", ["day": "eq." + dayKey])?.first == nil {
                changed.startedWithoutBaseline = true
            }
            if field == "note" { changed.note = value }
            else { changed.metrics[field] = value }
            try file?.write(changed)
            edits = changed
            if field == "note" { note = value }
            else { values[field] = value }
        } catch { showSaveError(error) }
    }

    private func autosave() {
        guard ready, !loadingDay, pending, let owner = store.owner else { return }
        let key = dayKey
        do {
            if let file = try draftFile(owner: owner, day: key) {
                saveTask = BodyDraftWrites.enqueue(file) { await save(owner: owner, day: key, file: file) }
            } else {
                let previous = saveTask
                saveTask = Task {
                    await previous?.value
                    await save(owner: owner, day: key, file: nil)
                }
            }
        } catch { showSaveError(error) }
    }

    private func flushEdits() async {
        focus = nil
        autosave()
        await saveTask?.value
    }

    private func apply(_ row: Record?) {
        values = (row?.object("metrics") ?? [:]).compactMapValues { $0.number.map(draftNumber) }
        values.merge(edits.metrics) { _, changed in changed }
        note = edits.note ?? row?.text("note") ?? ""
    }

    private func loadPhotoPaths(day key: String) async {
        guard store.owner != nil, key == requestedKey else { return }
        let current = store.identity
        let query = Store.bodyPhotosQuery(key)
        let cached = store.cached("body_metrics", query) ?? store.cached("body_metrics", ["day": "eq.\(key)"])
        if photosDay != key || cached != nil { photos = cached?.first?.array("photo_paths").compactMap(\.string) ?? [] }
        photosDay = key
        photoLoadFailed = false
        do {
            let rows = try await store.read("body_metrics", query)
            guard !Task.isCancelled, store.identity == current, key == requestedKey else { return }
            photos = rows.first?.array("photo_paths").compactMap(\.string) ?? []
        } catch {
            guard !Task.isCancelled, store.identity == current, key == requestedKey else { return }
            photoLoadFailed = !Store.isMissingOfflineData(error)
            if (error as? NutriError)?.code == Supabase.sessionExpiredCode { store.report(error) }
        }
    }

    private func loadDay() async {
        guard let owner = store.owner else { return }
        let date = requestedDay ?? day
        let key = Day.key(date)
        let request = UUID()
        let query = ["day": "eq.\(key)"]
        dayRequest = request
        loadingDay = true
        ready = false
        dayLoadFailed = false
        dayCoverageMissing = false
        defer { if request == dayRequest { loadingDay = false } }
        let cached = store.cached("body_metrics", query)
        do {
            let file = try draftFile(owner: owner, day: key)
            edits = try file?.read() ?? (key == dayKey ? edits : BodyDraft())
            day = date
            apply(cached?.first)
            ready = cached != nil || pending
            if let file { await BodyDraftWrites.wait(for: file) }
            let result = try await store.read("body_metrics", query)
            guard request == dayRequest, key == requestedKey, store.owner == owner, !Task.isCancelled else { return }
            edits = try file?.read() ?? edits
            apply(result.first)
            dayCoverageMissing = result.first?["_uncached_capture"] == .bool(true)
            ready = true
            message = ""
            savedFlash = false
            loadingDay = false
            autosave()
        } catch is CancellationError {
        } catch {
            guard request == dayRequest, key == requestedKey, store.owner == owner, !Task.isCancelled else { return }
            if Store.isMissingOfflineData(error) {
                dayCoverageMissing = true
                ready = true
                message = ""
                savedFlash = false
                loadingDay = false
                autosave()
            } else {
                dayLoadFailed = true
                showSaveError(error)
            }
        }
    }

    private func refreshHistory() async {
        let query = Store.bodyHistoryQuery()
        if history.isEmpty, let cached = store.cached("body_metrics", query) { history = cached }
        do {
            let rows = try await store.read("body_metrics", query)
            if !Task.isCancelled { history = rows }
        } catch {
            if !Task.isCancelled { store.report(error) }
        }
    }

    private func toggleFavorite(_ key: String) async {
        let next = favorites.contains(key) ? favorites.filter { $0 != key } : favorites + [key]
        do { try await store.patchPrefs(["fav_body": .array(next.map(JSONValue.string))]) }
        catch { store.report(error) }
    }

    private func showSaveError(_ error: Error) {
        message = error.localizedDescription
        store.report(error)
    }

    private func save(owner: String, day key: String, file: BodyDraftFile?) async {
        guard store.owner == owner, dayKey == key, !busy else { return }
        busy = true
        defer { busy = false }
        do {
            let snapshot = try file?.read() ?? edits
            guard !snapshot.isEmpty else { return }
            #if DEBUG && os(iOS)
            if holdsFixtureSave {
                let (completion, continuation) = AsyncStream<Void>.makeStream()
                defer { continuation.finish() }
                for await _ in completion {}
                try Task.checkCancellation()
            }
            #endif
            let cached = store.cached("body_metrics", ["day": "eq." + key])?.first
            let baseline: (row: Record?, unavailable: Bool)
            if snapshot.requiresColdCapture(cached) { baseline = (cached, true) }
            else { baseline = try await latestRecord(day: key, owner: owner) }
            let next = try snapshot.applying(to: baseline.unavailable ? nil : baseline.row)
            let confirmed: Record?
            if baseline.unavailable {
                confirmed = try await store.captureUncachedBody(key, metrics: next.metrics, note: next.note) ?? baseline.row
            } else if let latest = baseline.row {
                var patch: Record = [:]
                if next.metrics != latest.object("metrics") { patch["metrics"] = .object(next.metrics) }
                if next.note != (latest["note"] ?? .null) { patch["note"] = next.note }
                if patch.isEmpty { confirmed = latest }
                else if next.metrics.isEmpty, cleanText(next.note.string ?? "").isEmpty,
                        latest.array("photo_paths").isEmpty, latest["_uncached_capture"] != .bool(true) {
                    try await remove(latest)
                    confirmed = nil
                } else {
                    let filter = try Store.bodyRecordFilter(latest, fields: Array(patch.keys))
                    guard let written = try await store.update("body_metrics", filter, patch).first else {
                        throw FeatureError("El registro cambió. Vuelve a salir del campo para reintentar.")
                    }
                    confirmed = written
                }
            } else if !next.metrics.isEmpty || next.note != .null {
                confirmed = try await store.insert("body_metrics", [
                    "owner": .string(owner), "day": .string(key), "metrics": .object(next.metrics), "note": next.note
                ])
            } else { confirmed = nil }
            guard store.owner == owner, dayKey == key else { return }
            if !baseline.unavailable || confirmed != nil { try store.rememberBodyDay(key, row: confirmed) }
            var remainder = try file?.read() ?? edits
            remainder.acknowledge(snapshot)
            try file?.write(remainder)
            edits = remainder
            apply(confirmed)
            dayCoverageMissing = confirmed?["_uncached_capture"] == .bool(true) || (baseline.unavailable && confirmed == nil)
            message = ""
            savedFlash = confirmed != nil || !baseline.unavailable
            Task { try? await Task.sleep(for: .milliseconds(1200)); savedFlash = false }
            await refreshHistory()
        } catch is CancellationError {
        } catch {
            if store.owner == owner, dayKey == key { showSaveError(error) }
        }
    }

    private func latestRecord(day key: String, owner: String) async throws -> (row: Record?, unavailable: Bool) {
        do {
            let result = try await store.read("body_metrics", ["day": "eq.\(key)"])
            guard store.owner == owner, !Task.isCancelled else { throw CancellationError() }
            return (result.first, false)
        } catch {
            guard store.owner == owner, !Task.isCancelled else { throw CancellationError() }
            guard Store.isMissingOfflineData(error) else { throw error }
            return (nil, true)
        }
    }

    private func remove(_ row: Record) async throws {
        guard row.array("photo_paths").isEmpty else {
            throw FeatureError("Elimina primero las fotos del registro.")
        }
        guard let deleted = try await store.delete("body_metrics", Store.bodyRecordFilter(row, fields: ["metrics", "note", "photo_paths"])).first else {
            throw FeatureError("El servidor no confirmó el borrado.")
        }
        store.undo(store.tr("Medida borrada")) {
            guard store.owner == row.text("owner") else { throw CancellationError() }
            let restored = try await store.insert("body_metrics", deleted)
            try store.rememberBodyDay(deleted.text("day"), row: restored)
            if dayKey == deleted.text("day") { apply(restored) }
            await refreshHistory()
        }
    }

    private func uploadPhotos(_ result: Result<[FeatureImage], Error>, day key: String, current: UUID) async {
        guard store.identity == current, !store.signingOut, !preparingPhotos, !store.anonymous, !store.demoActive else { return }
        preparingPhotos = true
        defer { preparingPhotos = false }
        do {
            var failure: Error?
            for image in try result.get() {
                guard store.identity == current, !store.signingOut else { return }
                do {
                    let bytes = try await image.jpeg(quality: 0.8)
                    try store.queueBodyPhoto(bytes, day: key, current: current)
                } catch is CancellationError { return }
                catch { if failure == nil { failure = error } }
            }
            if let failure, store.identity == current { store.report(failure, as: "Alguna foto no se pudo preparar.") }
        } catch {
            if store.identity == current { store.report(error) }
        }
    }

    private func exportTemplate() {
        do {
            let headers = ["day"] + BodyMetric.fields.map { store.lang == "en" ? BodyMetric.englishHeaders[$0.key] ?? $0.key : $0.key } + ["note"]
            try fileExport.save(Data((headers.joined(separator: ",") + "\n").utf8), name: "nutri_medidas_plantilla.csv", type: .commaSeparatedText)
        } catch { store.report(error) }
    }

    private func commitImport(_ importRows: [BodyImportRow]) async {
        guard let owner = store.owner else { return }
        busy = true
        importError = ""
        defer { busy = false }
        do {
            var existingByDay: [String: Record] = [:]
            for start in stride(from: 0, to: importRows.count, by: 75) {
                let dates = importRows[start..<min(start + 75, importRows.count)].map(\.day).joined(separator: ",")
                let rows = try await store.read("body_metrics", ["day": "in.(\(dates))"])
                for row in rows { existingByDay[row.text("day")] = row }
            }
            let payload = importRows.map { item -> Record in
                let previous = existingByDay[item.day] ?? [:]
                let metrics = replace ? item.metrics : previous.object("metrics").merging(item.metrics) { _, new in new }
                let note = !replace && item.note.isEmpty ? (previous["note"] ?? .null) : optionalText(item.note)
                return ["owner": .string(owner), "day": .string(item.day), "metrics": .object(metrics), "note": note]
            }
            _ = try await store.upsert("body_metrics", payload, onConflict: "owner,day")
            previewImport = false
            await loadDay()
            await refreshHistory()
            store.toast(store.tr("%n días importados.").replacingOccurrences(of: "%n", with: String(payload.count)))
        } catch { importError = store.failure(error, "Error al importar.", networkOnly: true) }
    }
}

#if DEBUG
func checkBodyDraftRecovery() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let owner = UUID().uuidString
    let day = "2026-11-23"
    let draft = BodyDraft(metrics: ["peso_kg": "72,8"], note: "")
    let disk = try BodyDraftFile(directory: root, owner: owner, day: day)
    try disk.write(draft)
    let reopened = try BodyDraftFile(directory: root, owner: owner, day: day).read()
    let otherDay = try BodyDraftFile(directory: root, owner: owner, day: "2026-11-22").read()
    let otherAccount = try BodyDraftFile(directory: root, owner: UUID().uuidString, day: day).read()
    let server: Record = ["metrics": .object(["peso_kg": .number(72), "grasa_pct": .number(24)]), "note": .string("old")]
    let recovered = try reopened.applying(to: server)
    guard reopened == draft, otherDay.isEmpty, otherAccount.isEmpty,
          recovered.metrics == ["peso_kg": .number(72.8), "grasa_pct": .number(24)], recovered.note == .null else {
        throw FeatureError("Module check failed · recover and reconcile the correct body draft")
    }
    let invalid = BodyDraft(metrics: ["peso_kg": "-5"])
    guard (try? invalid.applying(to: server)) == nil,
          try BodyDraft(metrics: ["peso_kg": ""]).applying(to: server).metrics == ["grasa_pct": .number(24)] else {
        throw FeatureError("Module check failed · invalid weight must never erase the confirmed weight")
    }
    var latestEdit = BodyDraft(metrics: ["peso_kg": "73.1"], note: "")
    try disk.write(latestEdit)
    latestEdit = try disk.read()
    latestEdit.acknowledge(reopened)
    try disk.write(latestEdit)
    guard try disk.read() == BodyDraft(metrics: ["peso_kg": "73.1"]) else {
        throw FeatureError("Module check failed · confirmation retains newer body edits")
    }
    latestEdit.acknowledge(latestEdit)
    try disk.write(latestEdit)
    guard try disk.read().isEmpty else {
        throw FeatureError("Module check failed · confirmation removes the body draft")
    }
    try disk.write(BodyDraft(metrics: ["peso_kg": "73.1"], startedWithoutBaseline: true))
    let cold = try disk.read()
    guard cold.requiresColdCapture(server), !cold.requiresColdCapture(["_uncached_capture": .bool(true)]) else {
        throw FeatureError("Cold draft must remain guarded after reconnect without overwriting a newly seen row.")
    }
}
#endif

private struct PrivateBodyPhoto: View {
    @EnvironmentObject private var store: Store
    let path: String
    var crop = false
    @State private var image: NutriPlatformImage?
    @State private var error = false

    var body: some View {
        Group {
            if let image {
                Image(nutriImage: image).resizable().aspectRatio(contentMode: crop ? .fill : .fit).accessibilityLabel(store.tr("Foto de progreso"))
            } else if error {
                Label(store.tr("Foto no disponible"), systemImage: "exclamationmark.triangle").foregroundStyle(.secondary)
            } else {
                ProgressView().controlSize(.small)
            }
        }.task(id: "\(store.identity):\(path):\(store.networkAvailable)") {
            image = nil
            error = false
            guard let owner = store.owner, path.hasPrefix("\(owner)/"), !path.contains("..") else { error = true; return }
            do {
                let data = try await store.storage("GET", "object/authenticated/body-photos/\(path)")
                guard !Task.isCancelled else { return }
                image = NutriPlatformImage(data: data)
                error = image == nil
            } catch {
                if !Task.isCancelled { self.error = true }
            }
        }
    }
}
