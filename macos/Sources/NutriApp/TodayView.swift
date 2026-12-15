import Foundation
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
#endif
import NutriCore
import SwiftUI
import UniformTypeIdentifiers

struct TodayView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    @Environment(\.nutriWindowWidth) private var width
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.nutriHasAccountOverlay) private var accountOverlay
    #if os(iOS)
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var showSummarySettings = false
    @State private var showWaterSettings = false
    #endif
    @AppStorage("nutri.today.collapsed") private var collapsedSections = "[]"
    @State private var date = Date()
    @State private var todayKey = Day.key(Date())
    @State private var serverRows: [Record] = []
    @State private var loadedDay = ""
    @State private var labels: [Record] = []
    @State private var targets: [Record] = []
    @State private var history: [Record] = []
    @State private var historyVersion = 0
    @State private var focusQuickAdd = 0
    @State private var proposal: PhaseProposal?
    @State private var editor: Sheet?
    @State private var dirtyEditor: String?
    @State private var confirmDiscard = false
    @State private var failedDay = ""
    @State private var confirmingDeleteDay = false
    @State private var busy = false
    @State private var waterAmount = ""
    @State private var splashWater: Double?
    @State private var energy = ""
    @State private var quickLabel = ""
    @State private var quickFood: Record?
    @State private var quickKey = 0
    @State private var preview: Record?
    @State private var previewedID: String?
    @State private var scrollDestination: String?
    @State private var summaryScrolledOffscreen = false
    @State private var showCalendar = false
    @State private var sectionHover: String?
    @State private var rowHover: String?
    #if os(macOS)
    @State private var entryDropAreas = EntryDropAreas()
    @GestureState private var entryDrag: EntryDrag?

    private struct EntryDropTarget: Hashable {
        let label: String
        let entryID: String?
    }

    // La geometría se consulta al arrastrar. Desplazar el diario no requiere redibujarlo para registrarla.
    private final class EntryDropAreas {
        var frames: [EntryDropTarget: CGRect] = [:]
    }

    private struct EntryDrag: Equatable {
        let id: String
        let target: EntryDropTarget?
    }
    #else
    @State private var entryDropActive = false
    #endif

    private enum Sheet: Identifiable {
        case entry(Record?, String, Record?, Double?)
        case labels, templates, summary, water, importing, summaryDetails, waterDetails
        var id: String {
            switch self {
            case let .entry(row, label, food, _): return "entry-" + (row?.text("id") ?? "") + label + (food?.text("id") ?? "")
            case .labels: return "labels"
            case .templates: return "templates"
            case .summary: return "summary"
            case .water: return "water"
            case .importing: return "import"
            case .summaryDetails: return "summary-details"
            case .waterDetails: return "water-details"
            }
        }

        var isEntry: Bool {
            if case .entry = self { return true }
            return false
        }

        var usesPhoneSheet: Bool {
            switch self {
            case .entry, .summaryDetails, .waterDetails, .summary: true
            default: false
            }
        }
    }

    private var day: String { Day.key(date) }
    private var rows: [Record] { store.queuedDay(loadedDay == day ? serverRows : [], day) }
    private var waterID: String { store.prefs.text("water_food_id") }
    private var foodRows: [Record] { journalFoods(rows, waterID: waterID) }
    private var waterRows: [Record] { rows.filter { Domain.waterEntry($0, waterID: waterID) } }
    private var targetResolution: (target: Record?, expiredUntil: String?) { Domain.targetResolution(targets, day) }
    private var currentTarget: Record? { targetResolution.target }
    private var totals: Record {
        let dayRows = rows.filter { $0.text("id") != previewedID } + (preview.map { [$0] } ?? [])
        return journalTotals(dayRows, foodRows: journalFoods(dayRows, waterID: waterID))
    }
    private var hasFood: Bool { !foodRows.isEmpty || preview != nil }
    private var desktop: Bool { !nutriPhoneLayout && width >= 1024 }
    private var viewMode: String {
        #if DEBUG
        if store.snapshotScenario == "today-goals" { return "objetivos" }
        if store.snapshotScenario == "today-mini" { return "mini" }
        #endif
        return journalViews.contains(store.prefs.text("today_view")) ? store.prefs.text("today_view") : "estado"
    }
    private var collapsed: Set<String> {
        Set((try? JSONDecoder().decode([String].self, from: Data(collapsedSections.utf8))) ?? [])
    }
    private var editingInline: Bool {
        guard desktop, case .entry(let row, _, _, _) = editor else { return false }
        return row != nil
    }

    private var hasModal: Bool {
        confirmingDeleteDay || editor != nil && !editingInline && !(nutriPhoneLayout && editor?.usesPhoneSheet == true)
    }

    var body: some View {
        Group {
            if desktop {
                GeometryReader { geometry in
                    HStack(alignment: .top, spacing: 24) {
                        journal.frame(width: max(0, geometry.size.width - 376), height: geometry.size.height)
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 16, pinnedViews: [.sectionHeaders]) {
                                Section {
                                    if editingInline, case let .entry(row, label, food, amount) = editor {
                                        editorForm(row, label: label, food: food, amount: amount, placement: .rail)
                                            .id(row?.text("id"))
                                    } else { waterPanel }
                                } header: {
                                    summary.background(palette.bg, in: RoundedRectangle(cornerRadius: 16))
                                }
                            }
                            .padding(.top, 16).padding(.bottom, 48)
                        }
                        .scrollIndicators(.hidden)
                        .frame(width: 320, height: geometry.size.height)
                    }.padding(.horizontal, 16)
                }
            } else {
                #if os(iOS)
                if nutriPhoneLayout {
                    phoneJournal
                } else {
                    narrowJournal
                }
                #else
                narrowJournal
                #endif
            }
        }
        .preference(key: NutriPresentedModalKey.self, value: presentedModal)
        .preference(key: NutriModalVisibleKey.self, value: hasModal)
        .nutriDiscardAlert(store, isPresented: Binding(
            get: { confirmDiscard && !(nutriPhoneLayout && editor?.usesPhoneSheet == true) },
            set: { if !nutriPhoneLayout || editor?.usesPhoneSheet != true { confirmDiscard = $0 } }
        ), discard: dismissEditor)
        .nutriSectionActions(sectionActions)
        .nutriContextAction(.today) { beginAdd("") }
        .task(id: day) {
            async let entries: Void = loadDay()
            async let reference: Void = loadReference()
            _ = await (entries, reference)
        }
        .task { await loadLabels() }
        #if os(macOS)
        .background {
            JournalKeys { command in
                guard !accountOverlay, !confirmDiscard else { return false }
                if command == .escape, editor != nil || confirmingDeleteDay {
                    if confirmingDeleteDay { confirmingDeleteDay = false }
                    else { requestDismissEditor() }
                    return true
                }
                guard !hasModal else { return false }
                switch command {
                case .previous: date = Day.add(date, -1)
                case .next: date = Day.add(date, 1)
                case .search:
                    guard desktop else { return false }
                    focusQuickAdd += 1
                    scrollDestination = "quick-add"
                case .escape: return false
                }
                return true
            }
        }
        #endif
        #if DEBUG
        .task {
            switch store.snapshotScenario {
            case "today-add":
                editor = .entry(nil, "", nil, nil)
            case "today-summary":
                editor = .summary
            case "today-import":
                editor = .importing
            default: break
            }
        }
        #endif
        .onChange(of: day) { _, _ in
            energy = ""
            preview = nil
            previewedID = nil
        }
        .onChange(of: store.entryVersion) { _, _ in
            if let cached = store.cached("entry_nutrients", Store.entriesQuery(day)) {
                loadedDay = day
                serverRows = cached
            }
            if store.pending == 0 || store.demoActive { Task { await loadDay() } }
        }
        .onChange(of: store.catalogNutritionVersion) { _, _ in
            if store.cached("entry_nutrients", Store.entriesQuery(day)) == nil {
                serverRows = []
                loadedDay = ""
            }
            Task {
                async let entries: Void = loadDay()
                async let reference: Void = loadReference()
                _ = await (entries, reference)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .nutriLabelsChanged)) { _ in Task { await loadLabels() } }
        // Como la web (focus/online): recarga el día al activar la app y al volver la conexión; el cambio de día mueve "hoy".
        .onReceive(NotificationCenter.default.publisher(for: nutriDidBecomeActiveNotification)) { _ in
            rollToday()
            Task { await loadDay() }
        }
        .onReceive(NotificationCenter.default.publisher(for: .NSCalendarDayChanged)) { _ in rollToday() }
        .onChange(of: store.networkAvailable) { old, online in
            if !old && online { Task { await loadDay() } }
        }
        .onAppear { openFromFood() }
        .onChange(of: store.logFood) { _, _ in openFromFood() }
    }

    private var narrowJournal: some View {
        journal.padding(.horizontal, 16)
            .overlay(alignment: .top) { fixedSummary }
    }

    #if os(iOS)
    private var phoneJournal: some View {
        journal.padding(.horizontal, 16)
            .toolbar {
                if !dynamicTypeSize.isAccessibilitySize {
                    ToolbarItem(placement: .topBarLeading) {
                        dateControls(compact: true)
                    }
                }
            }
            .preference(key: NutriPhoneSheetVisibleKey.self, value: editor?.usesPhoneSheet == true)
            .sheet(item: Binding(get: { editor?.usesPhoneSheet == true ? editor : nil },
                                 set: { if $0 == nil, editor?.usesPhoneSheet == true { dismissEditor() } }),
                   onDismiss: { preview = nil; previewedID = nil }) { sheet in
                phoneEditor(sheet)
                    .presentationDetents([.large])
                    .presentationDragIndicator(.visible)
                    .background {
                        if sheet.isEntry {
                            JournalSheetDismissal(isDirty: { dirtyEditor == sheet.id }, requestDismiss: requestDismissEditor)
                        }
                    }
                    .nutriDiscardAlert(store, isPresented: $confirmDiscard, discard: dismissEditor)
                    .nutriKeyboardDismissal(store.tr("Listo"), isActive: !sheet.isEntry && !showWaterSettings && !showSummarySettings)
                    .nutriErrorAlert(store, isActive: !showWaterSettings && !showSummarySettings)
            }
    }

    @ViewBuilder
    private func phoneEditor(_ sheet: Sheet) -> some View {
        switch sheet {
        case let .entry(row, label, food, amount):
            phoneSheet(row?.text("item") ?? store.tr("Añadir registro")) {
                editorForm(row, label: label, food: food, amount: amount, placement: .sheet)
            }
        case .summaryDetails:
            phoneSheet(store.tr("Resumen del día"), closeID: "today.summary.close") {
                ScrollView {
                    summaryCard { showSummarySettings = true }.padding(16)
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .sheet(isPresented: $showSummarySettings) {
                SummarySettingsView { showSummarySettings = false }
                    .nutriErrorAlert(store)
                    .presentationDragIndicator(.visible)
            }
        case .waterDetails:
            phoneSheet(store.tr("Agua")) {
                ScrollView {
                    waterPanel.padding(16)
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .sheet(isPresented: $showWaterSettings) {
                WaterSettingsView { showWaterSettings = false }
                    .nutriKeyboardDismissal(store.tr("Listo"))
                    .nutriErrorAlert(store)
                    .presentationDragIndicator(.visible)
            }
        default:
            editorContent(sheet)
        }
    }

    private func phoneSheet<Content: View>(_ title: String, closeID: String = "sheet.close", @ViewBuilder content: () -> Content) -> some View {
        NavigationStack {
            content()
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if store.undoTitle != nil || store.notice != nil {
                        NutriUndoNotice().padding(.horizontal, 16).padding(.vertical, 4)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                .background(palette.bg)
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        HStack {
                            Button(action: requestDismissEditor) {
                                Image(systemName: "xmark").frame(width: 44, height: 44).contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(store.tr("Cerrar"))
                            .accessibilityIdentifier(closeID)
                        }
                    }
                }
        }
    }
    #endif

    private var presentedModal: NutriPresentedModal? {
        if confirmingDeleteDay {
            let close = { confirmingDeleteDay = false }
            return NutriPresentedModal("delete-" + day, close: close, maxWidth: 384) {
                VStack(alignment: .leading, spacing: 12) {
                    Text(store.tr("Borrar día")).font(.nutriDisplay(19))
                    Text(store.tr("¿Borrar los %n registros de alimentos de este día? No se puede deshacer.")
                        .replacingOccurrences(of: "%n", with: String(foodRows.count)))
                        .font(.nutriSans(14)).foregroundStyle(palette.text2)
                    Button {
                        close()
                        run(as: "Error al borrar.", clearDay)
                    } label: {
                        Text(store.tr("Borrar día")).font(.nutriSans(16, weight: .medium))
                            .foregroundStyle(palette.bg).frame(maxWidth: .infinity, minHeight: 44)
                            .background(palette.danger, in: RoundedRectangle(cornerRadius: 12, style: .circular))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    Button(action: close) {
                        Text(store.tr("Cancelar")).font(.nutriSans(16))
                            .foregroundStyle(palette.text2).frame(maxWidth: .infinity, minHeight: 44)
                            .nutriCard(radius: 12, fill: .clear).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).keyboardShortcut(.cancelAction)
                }
                .padding(16).nutriGlass(modal: true)
            }
        }
        guard let editor, !editingInline, !(nutriPhoneLayout && editor.usesPhoneSheet) else { return nil }
        let modalWidth: CGFloat = editor.id == "import" ? 512 : 384
        let adding: Bool = if case .entry(nil, _, _, _) = editor { true } else { false }
        return NutriPresentedModal(editor.id, close: requestDismissEditor, maxWidth: modalWidth, topAligned: adding) { editorContent(editor) }
    }

    private var journal: some View {
        let duplicateEntryIDs = Domain.potentialDuplicateEntryIDs(rows, waterID: waterID)
        let spacing: CGFloat = nutriPhoneLayout ? 9 : 16
        let bottomPadding: CGFloat = nutriPhoneLayout ? 12 : desktop ? 80 : 88
        let hasUntagged = !entries(in: "").isEmpty
        #if os(macOS)
        let reservesUntagged = !hasUntagged && !foodRows.isEmpty
        let includesUntagged = hasUntagged || reservesUntagged
        let hidesUntagged = reservesUntagged && entryDrag == nil
        // En reposo, el destino vacío ocupa parte del margen existente sin alargar la bitácora.
        let footerPadding = bottomPadding - (hidesUntagged ? spacing + journalSectionMinHeight : 0)
        #else
        let includesUntagged = hasUntagged || entryDropActive
        let hidesUntagged = false
        let footerPadding = bottomPadding
        #endif
        return ScrollViewReader { scroll in
            ScrollView {
                VStack(alignment: .leading, spacing: spacing) {
                    if !nutriPhoneLayout { dayToolbar }
                    #if os(iOS)
                    if nutriPhoneLayout && dynamicTypeSize.isAccessibilitySize {
                        dateControls(compact: false)
                    }
                    if nutriPhoneLayout {
                        JournalSummary(mode: viewMode, totals: totals, target: currentTarget, hasFood: hasFood,
                                       energy: $energy, desktop: false, presentation: .phoneCompact,
                                       customize: { editor = .summaryDetails }, cycle: {})
                        compactWater
                    }
                    #endif
                    if desktop {
                        editorForm(nil, label: quickLabel, food: quickFood, amount: nil, placement: .inline)
                            .id(quickKey)
                            .id("quick-add")
                    } else if !nutriPhoneLayout {
                        summary.id("summary")
                            .onGeometryChange(for: Bool.self) { proxy in
                                proxy.frame(in: .scrollView(axis: .vertical)).maxY <= 0
                            } action: { summaryScrolledOffscreen = $0 }
                    }
                    if let expiredUntil = targetResolution.expiredUntil {
                        Text(store.tr("Referencia vencida. Último día de vigencia %n.").replacingOccurrences(of: "%n", with: expiredUntil))
                            .font(.nutriSans(14)).foregroundStyle(palette.text2)
                            .padding(12).frame(maxWidth: .infinity, alignment: .leading).nutriCard()
                    } else if let proposal { proposalCard(proposal) }
                    if !desktop && !nutriPhoneLayout { waterPanel }
                    if failedDay == day {
                        VStack(spacing: 8) {
                            Text(store.offline ? store.cacheMissMessage : store.tr("No se pudo cargar el día — revisa tu conexión."))
                                .font(.nutriSans(14)).foregroundStyle(palette.text2).multilineTextAlignment(.center)
                            Button(store.tr("Reintentar")) { run { await loadDay() } }
                                .buttonStyle(NutriButtonStyle(.secondary)).disabled(busy)
                        }
                        .padding(16).frame(maxWidth: .infinity).nutriCard()
                    }
                    if loadedDay != day && failedDay != day && rows.isEmpty {
                        VStack(spacing: 8) {
                            ForEach(0..<2) { _ in
                                RoundedRectangle(cornerRadius: 16).fill(palette.surface).frame(height: 56)
                            }
                        }
                        .accessibilityLabel(store.tr("Cargando…"))
                    } else if loadedDay == day || !rows.isEmpty {
                        if labels.isEmpty && foodRows.isEmpty && failedDay != day {
                            Text(store.tr("Sin registros este día")).foregroundStyle(palette.text2)
                                .frame(maxWidth: .infinity).padding(.vertical, 24)
                        }
                        ForEach(labels.map { ($0.text("id"), $0) }, id: \.0) { id, label in
                            section(label, duplicateEntryIDs: duplicateEntryIDs).id(id)
                        }
                        if includesUntagged {
                            section(nil, duplicateEntryIDs: duplicateEntryIDs)
                                .opacity(hidesUntagged ? 0 : 1)
                                .accessibilityHidden(hidesUntagged)
                                .allowsHitTesting(!hidesUntagged)
                                .id("none")
                        }
                    }
                }
                .padding(.top, nutriPhoneLayout ? 8 : 16)
                .padding(.bottom, footerPadding)
            }
            .scrollDismissesKeyboard(.interactively)
            .nutriDockScrollable()
            .onChange(of: scrollDestination) { _, value in
                guard let value else { return }
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.2)) { scroll.scrollTo(value, anchor: .top) }
                scrollDestination = nil
            }
        }
    }

    #if os(iOS)
    private func dateControls(compact: Bool) -> some View {
        HStack(spacing: 0) {
            phoneDayArrow(previous: true)
            datePicker(day == Day.key(.now) ? store.tr("Hoy") : formattedDate(date), phone: true)
                .fixedSize(horizontal: compact, vertical: false)
            phoneDayArrow(previous: false)
        }
    }

    private func phoneDayArrow(previous: Bool) -> some View {
        Button { date = Day.add(date, previous ? -1 : 1) } label: {
            Image(systemName: previous ? "chevron.left" : "chevron.right")
                .frame(width: 44, height: 44).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(store.tr(previous ? "Día anterior" : "Día siguiente"))
    }
    #endif

    private var dayToolbar: some View {
        HStack(spacing: 0) {
            iconButton("chevron-left", "Día anterior", size: 22) { date = Day.add(date, -1) }
            Spacer()
            datePicker(day == Day.key(.now) ? store.tr("Hoy") : formattedDate(date, weekday: true))
                .frame(maxWidth: .infinity)
            Spacer()
            iconButton("chevron-right", "Día siguiente", size: 22) { date = Day.add(date, 1) }
        }
        .frame(height: nutriTouchSize(38))
    }

    private func datePicker(_ selectedDate: String, phone: Bool = false) -> some View {
        Button { showCalendar.toggle() } label: {
            Text(selectedDate)
                .font(phone ? .body.weight(.semibold) : .nutriDisplay(18))
                .foregroundStyle(palette.text)
                .frame(minWidth: phone ? 44 : nil, maxWidth: phone ? nil : .infinity,
                       minHeight: nutriTouchSize(36))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(store.tr("Elegir fecha"))
        .accessibilityValue(selectedDate)
        .accessibilityIdentifier("today.date")
        .popover(isPresented: $showCalendar, arrowEdge: .bottom) {
            DatePicker(store.tr("Elegir fecha"), selection: $date, displayedComponents: .date)
                .datePickerStyle(.graphical).labelsHidden().padding(8)
                .onChange(of: date) { _, _ in showCalendar = false }
        }
    }

    private func formattedDate(_ date: Date, weekday: Bool = false) -> String {
        let locale = Locale(identifier: store.lang == "en" ? "en_US" : "es_MX")
        let style = Date.FormatStyle().day().month(.abbreviated).locale(locale)
        return date.formatted(weekday ? style.weekday(.abbreviated) : style)
    }

    private var sectionActions: [NutriSectionAction] {
        var actions: [NutriSectionAction] = []
        let destination = day
        if destination == Day.key(.now) {
            let yesterday = Day.key(Day.add(date, -1))
            actions.append(.init("yesterday", label: store.tr("Ayer"), icon: "history", enabled: !busy) {
                run(as: "Error al copiar.") { try await copy(from: yesterday, to: destination) }
            })
        }
        actions.append(.init("copy-" + day, label: store.tr("Copiar"), icon: "copy") {
            do {
                try store.copyDay(destination)
                store.toast(store.tr("Día copiado."))
            } catch { store.report(error) }
        })
        if let copiedDay = store.copiedDay, let copiedDate = Day.date(copiedDay) {
            actions.append(.init("paste-" + day + copiedDay,
                                 label: store.tr("Pegar %n").replacingOccurrences(of: "%n", with: formattedDate(copiedDate)),
                                 icon: "clipboard-paste", enabled: !busy) {
                run(as: "Error al copiar.") { try await copy(from: copiedDay, to: destination) }
            })
        }
        actions.append(.init("templates", label: store.tr("Plantillas"), icon: "bookmark") { editor = .templates })
        actions.append(.init("import", label: store.tr("Importar"), icon: "upload") { editor = .importing })
        actions.append(.init("clear-" + day, label: store.tr("Borrar día"), icon: "trash-2", enabled: !busy) {
            if foodRows.isEmpty { store.toast(store.tr("Este día no tiene alimentos.")) }
            else { confirmingDeleteDay = true }
        })
        return actions
    }

    private var summary: some View { summaryCard { editor = .summary } }

    private func summaryCard(customize: @escaping () -> Void) -> some View {
        JournalSummary(mode: viewMode, totals: totals, target: currentTarget, hasFood: hasFood,
                       energy: $energy, desktop: desktop, customize: customize) {
            let next = journalViews[(journalViews.firstIndex(of: viewMode)! + 1) % journalViews.count]
            run { try await store.patchPrefs(["today_view": .string(next)]) }
        }
    }

    @ViewBuilder
    private var fixedSummary: some View {
        if summaryScrolledOffscreen, currentTarget != nil || hasFood {
            Button { scrollDestination = "summary" } label: {
                JournalSummary(mode: "mini", totals: totals, target: currentTarget, hasFood: hasFood,
                               energy: $energy, desktop: false, presentation: .fixed, customize: {}, cycle: {})
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .background(palette.bg)
                    .overlay(alignment: .bottom) { Rectangle().fill(palette.border).frame(height: 1) }
            }
            .buttonStyle(.plain)
            .accessibilityHint(store.tr("Ver resumen"))
            .accessibilityIdentifier("today.fixedSummary")
        }
    }

    private func proposalCard(_ proposal: PhaseProposal) -> some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(store.tr("Regla de fase")).font(.nutriSans(13.5, weight: .medium))
                Text(proposal.reason).font(.nutriSans(12.5)).foregroundStyle(palette.text2)
            }.frame(maxWidth: .infinity, alignment: .leading)
            Text(store.tr("Propuesta pendiente de revisión en el plan maestro. Los objetivos no se modifican automáticamente."))
                .font(.nutriSans(12)).foregroundStyle(palette.text2)
        }.padding(16).nutriCard()
    }

    @ViewBuilder
    private func editorContent(_ sheet: Sheet) -> some View {
        switch sheet {
        case let .entry(row, label, food, amount):
            JournalSheet(row?.text("item") ?? store.tr("Añadir registro"), keepMounted: row == nil, close: requestDismissEditor) {
                VStack(alignment: .leading, spacing: 12) {
                    JournalSummary(mode: "mini", totals: totals, target: currentTarget, hasFood: hasFood,
                                   energy: $energy, desktop: false, presentation: .live, customize: {}, cycle: {})
                    Rectangle().fill(palette.border).frame(height: 1)
                    editorForm(row, label: label, food: food, amount: amount, placement: .sheet)
                }
            }
        case .labels: MealLabelsView(close: dismissEditor)
        case .templates: MealTemplatesView(day: day, entries: foodRows, close: dismissEditor, reload: loadDay)
        case .summary: SummarySettingsView(close: dismissEditor)
        case .water:
            WaterSettingsView(close: dismissEditor)
        case .importing:
            EntryImportView(close: dismissEditor, reload: loadDay)
        case .summaryDetails, .waterDetails:
            EmptyView()
        }
    }

    private func editorForm(_ row: Record?, label: String, food: Record?, amount: Double?, placement: EntryEditor.Placement) -> some View {
        EntryEditor(row: row, day: day, initialLabel: label, initialFood: food, initialAmount: amount,
                    labels: labels, frequent: frequent, historyVersion: historyVersion, placement: placement,
                    focusToken: placement == .inline ? focusQuickAdd : 0,
                    autoFocus: placement == .inline && quickKey > 0, close: dismissEditor, requestClose: requestDismissEditor,
                    onDirty: { dirty in
                        guard placement != .inline else { return }
                        let id = Sheet.entry(row, label, food, amount).id
                        if editor?.id == id { dirtyEditor = dirty ? id : nil }
                    },
                    liveSummary: JournalSummary(mode: "mini", totals: totals, target: currentTarget, hasFood: hasFood,
                                                energy: $energy, desktop: false, presentation: .live, customize: {}, cycle: {}),
                    onPreview: { result in
                        if placement == .inline && editingInline { return }
                        previewedID = result == nil ? nil : row?.text("id")
                        preview = result
                    }, onSave: { label in
                        dismissEditor()
                        if placement == .inline {
                            quickLabel = label
                            quickFood = nil
                            quickKey += 1
                        }
                        scrollDestination = label.isEmpty ? "none" : label
                    })
    }

    private func requestDismissEditor() {
        if let editor, editor.id == dirtyEditor { confirmDiscard = true }
        else { dismissEditor() }
    }

    private func dismissEditor() {
        editor = nil
        dirtyEditor = nil
        confirmDiscard = false
        preview = nil
        previewedID = nil
    }

    private var waterGlass: Double {
        let glass = store.prefs.number("water_glass_ml") ?? 1000
        return glass > 0 ? glass : 1000
    }

    private var waterTotal: Double { waterRows.reduce(0.0) { $0 + ($1.number("grams") ?? 0) } }
    private var waterGoal: Double? { currentTarget.flatMap { Domain.value($0, "agua_ml") } }
    private var waterBounds: Record { currentTarget?.object("bounds").object("agua_ml") ?? [:] }

    #if os(iOS)
    private var compactWater: some View {
        HStack(spacing: 4) {
            Button { editor = .waterDetails } label: {
                HStack(spacing: 8) {
                    Image(systemName: "drop.fill").foregroundStyle(palette.carbs).accessibilityHidden(true)
                    ViewThatFits(in: .horizontal) {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            Text(store.tr("Agua")).font(.subheadline.weight(.medium))
                            compactWaterAmount.fixedSize()
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(store.tr("Agua")).font(.subheadline.weight(.medium))
                            compactWaterAmount
                        }
                    }
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.forward").font(.caption).foregroundStyle(palette.text3)
                }
                .padding(.leading, 10)
                .padding(.vertical, 4)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(store.tr("Agua"))
            .accessibilityValue(waterAccessibility(waterTotal, goal: waterGoal,
                                                   min: waterBounds.number("min"), max: waterBounds.number("max")))
            .accessibilityIdentifier("today.waterTotal")
            Button { registerWater(waterGlass) } label: {
                Image(systemName: "plus").font(.body.weight(.semibold))
                    .foregroundStyle(palette.carbs)
                    .frame(width: 44, height: 44).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(store.tr("Añadir vaso de %n").replacingOccurrences(of: "%n", with: volume(waterGlass)))
            .accessibilityIdentifier("today.waterAddGlass")
            .disabled(busy)
        }
        .nutriCard(radius: 12)
    }

    private var compactWaterAmount: some View {
        let target = waterGoal.flatMap { $0 > 0 ? $0 : nil }
        let goal = target.map(volume) ?? waterBounds.number("min").map { "≥ " + volume($0) }
            ?? waterBounds.number("max").map { "≤ " + volume($0) }
        return Text(volume(waterTotal) + (goal.map { " / " + $0 } ?? ""))
            .font(.subheadline.monospacedDigit())
            .foregroundStyle(palette.text2)
    }
    #endif

    private var waterPanel: some View {
        let glass = waterGlass
        let water = waterTotal
        let filled = floor(water / glass)
        let fraction = water.truncatingRemainder(dividingBy: glass) / glass
        let splashIndex = fraction > 0 ? filled : filled - 1
        let bounds = waterBounds
        let goal = waterGoal
        let end = bounds.number("max") ?? goal ?? bounds.number("min")
        let glasses = Int(min(16, max(end.map { ceil($0 / glass) } ?? 3, filled + 1)))
        return VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 4) {
                NutriFlow(spacing: 6, lineSpacing: 4) {
                    Text(store.tr("Agua")).font(.nutriSans(16, weight: .medium))
                    waterCaption(water, goal: goal, bounds: bounds)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                iconButton("settings", "Ajustes de agua", size: 18, width: 34) {
                    #if os(iOS)
                    if nutriPhoneLayout { showWaterSettings = true; return }
                    #endif
                    editor = .water
                }
                    .accessibilityIdentifier("today.waterSettings")
                    .padding(.trailing, -8)
            }
            NutriFlow(spacing: 8) {
                ForEach(0..<glasses, id: \.self) { index in
                    let full = Double(index) < filled
                    let part = Double(index) == filled ? fraction : 0
                    Button {
                        if full { removeLastWater() }
                        else { registerWater(glass) }
                    } label: {
                        WaterGlass(fraction: full ? 1 : part, full: full, next: Double(index) == filled,
                                   animating: splashWater == water && Double(index) == splashIndex)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(full ? store.tr("Quitar último registro de agua")
                        : store.tr("Añadir vaso de %n").replacingOccurrences(of: "%n", with: volume(glass)))
                    .disabled(busy)
                }
            }
            if !waterRows.isEmpty && (nutriPhoneLayout || filled < 1) {
                Button(role: .destructive, action: removeLastWater) {
                    Label(store.tr("Quitar último registro de agua"), systemImage: "minus.circle")
                        .font(.subheadline)
                        .frame(minHeight: 44)
                }
                .buttonStyle(.plain).foregroundStyle(palette.danger)
                .accessibilityIdentifier("today.waterRemoveLast")
            }
            HStack(spacing: 8) {
                TextField(store.tr(store.units == "us" ? "Cantidad (fl oz)" : "Cantidad (ml)"), text: $waterAmount)
                    .nutriDecimalKeyboard()
                    .font(.nutriMono(16)).nutriInput().onSubmit(addCustomWater)
                    .accessibilityIdentifier("today.waterAmount")
                Button(store.tr("Añadir"), action: addCustomWater)
                    .buttonStyle(NutriButtonStyle(.secondary, horizontal: 16))
                    .accessibilityIdentifier("today.waterAddAmount")
            }
        }
        .padding(16).nutriCard()
    }

    private func removeLastWater() {
        if let row = Domain.lastWaterEntry(waterRows) { remove(row) }
    }

    private func waterCaption(_ water: Double, goal: Double?, bounds: Record) -> some View {
        func show(_ ml: Double, current: Bool = false) -> String {
            if store.units == "us" { return volume(ml) }
            return journalNumber(current && ml >= 1000 ? floor(ml / 100) / 10 : ml / 1000, digits: 3) + "L"
        }
        let min = bounds.number("min")
        let max = bounds.number("max")
        let target = goal.flatMap { $0 > 0 ? $0 : nil }
        return HStack(spacing: 4) {
            Text(show(water, current: true))
            if min != nil || max != nil || target != nil { Text("/") }
            if let min { Text("≥ " + show(min)) }
            if let target {
                if min != nil { Text("–") }
                NutriIcon("target", size: 13)
                Text(show(target)).help(store.tr("Meta de agua"))
            }
            if let max {
                if min != nil || target != nil { Text("–") }
                NutriIcon("arrow-up-to-line", size: 13)
                Text(show(max)).help(store.tr("Máximo de agua"))
            }
        }
        .font(.nutriMono(14)).foregroundStyle(palette.text3)
        .lineLimit(1).minimumScaleFactor(0.7)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(waterAccessibility(water, goal: target, min: min, max: max))
        .accessibilityIdentifier("today.waterTotal")
    }

    private func waterAccessibility(_ water: Double, goal: Double?, min: Double?, max: Double?) -> String {
        [volume(water), min.map { store.tr("Mín.") + " " + volume($0) }, goal.map { store.tr("Meta de agua") + " " + volume($0) },
         max.map { store.tr("Máximo de agua") + " " + volume($0) }].compactMap { $0 }.joined(separator: " · ")
    }

    private func addCustomWater() {
        guard let value = decimal(waterAmount), value >= 1 else { return }
        registerWater(value * (store.units == "us" ? Domain.mlPerFluidOunce : 1), custom: true)
    }

    private func entries(in label: String) -> [Record] {
        let active = Set(labels.map { $0.text("id") })
        return foodRows.filter { row in
            let value = row.text("meal_label_id")
            return label.isEmpty ? !active.contains(value) : label == value
        }.sorted(by: Self.rowOrder)
    }

    private func section(_ label: Record?, duplicateEntryIDs: Set<String>) -> some View {
        let id = label?.text("id") ?? ""
        let name = label?.text("name") ?? store.tr("Sin etiqueta")
        let entries = entries(in: id)
        let totals = Domain.totals(entries)
        let chips = macroChips(totals)
        let key = id.isEmpty ? "none" : id
        let hidden = collapsed.contains(key)
        #if os(macOS)
        let dropTarget = EntryDropTarget(label: id, entryID: nil)
        let targeted = sectionHover == key || entryDrag?.target == dropTarget
        #else
        let targeted = sectionHover == key
        #endif
        return VStack(spacing: 8) {
            HStack(spacing: 8) {
                Button {
                    if !entries.isEmpty { toggleCollapsed(key) }
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 4) {
                            if !entries.isEmpty { NutriIcon(hidden ? "chevron-right" : "chevron-down", size: 13) }
                            Text(name.uppercased()).font(.nutriSans(11, weight: .semibold)).tracking(0.55)
                        }
                        .foregroundStyle(entries.isEmpty ? palette.text2 : palette.accent)
                        if !entries.isEmpty {
                            NutriFlow(spacing: 10, lineSpacing: 2) {
                                ForEach(chips, id: \.key) { chip in
                                    Text(chip.text).font(.nutriMono(13)).foregroundStyle(palette.nutrient(chip.key, fallback: palette.text3))
                                }
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: nutriTouchSize(0), alignment: .leading).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel((hidden ? store.tr("Expandir") : store.tr("Contraer")) + " " + name)
                .accessibilityValue(chips.map(\.text).joined(separator: ", "))
                .modifier(SectionDraggable(id: id, day: day, owner: store.owner, enabled: !busy))
                if !entries.isEmpty {
                    HStack(alignment: .firstTextBaseline, spacing: 2) {
                        Text(totals.number("kcal").map { journalNumber($0, digits: 0) } ?? store.tr("Sin dato"))
                            .font(.nutriMono(20, weight: .semibold))
                        Text("kcal").font(.nutriSans(12)).foregroundStyle(palette.text2)
                    }
                }
                if label != nil {
                    Button { beginAdd(id) } label: {
                        NutriIcon("plus").foregroundStyle(palette.accent)
                            .frame(width: nutriTouchSize(40), height: nutriTouchSize(40)).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                        .accessibilityLabel(store.tr("Añadir a %n").replacingOccurrences(of: "%n", with: name))
                }
            }
            .padding(.leading, 12).padding(.trailing, label == nil ? 12 : 8)
            .padding(.vertical, 10)
            .frame(minHeight: journalSectionMinHeight)
            .background(palette.surface2, in: RoundedRectangle(cornerRadius: 12))
            .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(targeted ? palette.accent.opacity(0.55) : entries.isEmpty ? palette.border : palette.accent.opacity(0.4)).allowsHitTesting(false) }
            #if os(macOS)
            .modifier(entryDropArea(dropTarget))
            #endif
            .dropDestination(for: String.self, action: { items, _ in
                guard let payload = items.first else { return false }
                return move(payload, label: id, over: nil)
            }, isTargeted: { sectionHover = $0 ? key : nil })
            if !hidden {
                ForEach(entries.map { ($0.text("id"), $0) }, id: \.0) { entryID, row in
                    entryCard(row, label: id, possibleDuplicate: duplicateEntryIDs.contains(entryID))
                }
            }
        }
    }

    private func entryCard(_ row: Record, label: String, possibleDuplicate: Bool) -> some View {
        let id = row.text("id")
        let selected = editingInline && editor?.id.contains(id) == true
        #if os(macOS)
        let dropTarget = EntryDropTarget(label: label, entryID: id)
        let targeted = entryDrag?.target == dropTarget
        #else
        let targeted = false
        #endif
        return HStack(spacing: 12) {
            Button { editor = .entry(row, label, nil, nil) } label: {
                HStack(spacing: 8) {
                    VStack(alignment: .leading, spacing: 2) {
                        (Text(row.text("item")).font(.nutriSans(16, weight: .medium))
                         + Text(row.text("brand").isEmpty ? "" : "  " + row.text("brand"))
                            .font(.nutriSans(14)).foregroundColor(palette.text3))
                            .lineLimit(2)
                        NutriFlow(spacing: 6, lineSpacing: 2) {
                            Text(weight(row.number("grams") ?? 0))
                            ForEach(macroChips(row, includeMinerals: false), id: \.key) { chip in
                                Text("|").foregroundStyle(palette.text3).accessibilityHidden(true)
                                Text(chip.text)
                            }
                        }
                        .font(.nutriMono(14)).foregroundStyle(palette.text2)
                        NutriFlow(spacing: 8, lineSpacing: 2) {
                            intakeMineral(row, "sodio_mg", symbol: "Na", name: "Sodio",
                                          threshold: Domain.sodiumHigh, alert: "Alto en sodio", tint: palette.danger)
                            intakeMineral(row, "potasio_mg", symbol: "K", name: "Potasio",
                                          threshold: Domain.potassiumHigh, alert: "Alto en potasio", tint: palette.warn)
                            if desktop, Domain.value(row, "magnesio_mg") != nil {
                                intakeMineral(row, "magnesio_mg", symbol: "Mg", name: "Magnesio")
                            }
                        }
                        .font(.nutriMono(12))
                        if possibleDuplicate {
                            Text(store.tr("Posible repetición. Pueden ser porciones distintas."))
                                .font(.nutriSans(12)).foregroundStyle(palette.text2)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    Spacer(minLength: 0)
                    if row["_pending"]?.bool == true {
                        NutriIcon("cloud-off", size: 14).foregroundStyle(palette.text3)
                            .accessibilityHidden(true)
                    }
                    VStack(alignment: .trailing, spacing: 0) {
                        Text(row.number("kcal").map { journalNumber($0) } ?? "—")
                            .font(.nutriMono(16, weight: .medium))
                        Text("kcal").font(.nutriSans(10))
                    }
                    .foregroundStyle(palette.text2)
                    .fixedSize()
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(row.number("kcal").map { journalNumber($0) + " kcal" }
                                        ?? store.tr("Energía") + ", " + store.tr("Sin dato"))
                }
                .frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
            }
            #if os(iOS)
            .buttonStyle(SwipeCardTapStyle())
            #else
            .buttonStyle(.plain)
            .highPriorityGesture(entryDragGesture(id), including: busy ? .subviews : .all)
            #endif
            .accessibilityValue(row["_pending"]?.bool == true ? store.tr("Pendiente de sincronizar") : "")
            .accessibilityIdentifier("today.intake.\(id)")
        }
        .padding(12)
        .background(selected ? palette.surface2 : palette.surface, in: RoundedRectangle(cornerRadius: 16))
        .overlay { RoundedRectangle(cornerRadius: 16).strokeBorder(selected || targeted ? palette.accent : palette.border).allowsHitTesting(false) }
        #if os(macOS)
        .modifier(entryDropArea(dropTarget))
        .opacity(entryDrag?.id == id ? 0.55 : 1)
        .overlay(alignment: .trailing) {
            if rowHover == id {
                HStack(spacing: 4) {
                    if desktop {
                        Button { editor = .entry(row, label, nil, nil) } label: {
                            NutriIcon("pencil", size: 16).frame(width: 28, height: 28).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).foregroundStyle(palette.text2).accessibilityLabel(store.tr("Editar"))
                    }
                    Button(role: .destructive) { remove(row) } label: {
                        NutriIcon("trash-2", size: 16).frame(width: 28, height: 28).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).foregroundStyle(palette.danger).accessibilityLabel(store.tr("Borrar"))
                }
                .padding(4)
                .background(selected ? palette.surface2 : palette.surface, in: RoundedRectangle(cornerRadius: 8))
                .padding(.trailing, 12)
            }
        }
        .onHover { rowHover = $0 ? id : nil }
        .contextMenu {
            Button(store.tr("Editar")) { editor = .entry(row, label, nil, nil) }
            Button(store.tr("Borrar"), role: .destructive) { remove(row) }
        }
        #endif
        .accessibilityAction(named: store.tr("Borrar")) { remove(row) }
        #if os(iOS)
        .background {
            if !busy {
                EntryDragSource(payload: dragKey("entry", id), setActive: { entryDropActive = $0 })
            }
        }
        .modifier(SwipeToDelete(radius: 16, delete: { remove(row) }))
        .dropDestination(for: String.self) { items, _ in
            guard let payload = items.first else { return false }
            return move(payload, label: label, over: id)
        }
        #endif
    }

    #if os(macOS)
    private func entryDropArea(_ target: EntryDropTarget) -> EntryDropArea {
        EntryDropArea { frame in entryDropAreas.frames[target] = frame }
    }

    private struct EntryDropArea: ViewModifier {
        let update: (CGRect?) -> Void

        func body(content: Content) -> some View {
            content.onGeometryChange(for: CGRect.self) { proxy in
                let space = NamedCoordinateSpace.scrollView(axis: .vertical)
                guard let bounds = proxy.bounds(of: space) else { return .null }
                return proxy.frame(in: space).intersection(CGRect(origin: .zero, size: bounds.size))
            } action: { frame in
                update(frame.isEmpty ? nil : frame)
            }
            .onDisappear { update(nil) }
        }
    }

    // El arrastre de entradas es interno a Hoy. El destino se resuelve en el mismo ScrollView.
    private func entryDragGesture(_ id: String) -> some Gesture {
        let payload = dragKey("entry", id)
        return DragGesture(minimumDistance: 6, coordinateSpace: .scrollView(axis: .vertical))
            .updating($entryDrag) { event, state, _ in
                state = EntryDrag(id: id, target: entryDropTarget(at: event.location, excluding: id))
            }
            .onEnded { event in
                guard let target = entryDropTarget(at: event.location, excluding: id) else { return }
                _ = move(payload, label: target.label, over: target.entryID)
            }
    }

    private func entryDropTarget(at point: CGPoint, excluding id: String) -> EntryDropTarget? {
        entryDropAreas.frames.first { $0.key.entryID != id && $0.value.contains(point) }?.key
    }
    #endif

    private func intakeMineral(_ row: Record, _ key: String, symbol: String, name: String,
                               threshold: Double? = nil, alert: String? = nil, tint: Color? = nil) -> some View {
        let amount = Domain.value(row, key)
        let text = amount.map { journalNumber($0, digits: 0) + " mg" }
        let warning = amount.flatMap { value in threshold.flatMap { value >= $0 ? alert : nil } }
        let partial = amount != nil && Domain.coverage(row, key) == .partial
        let color = warning == nil ? nil : tint
        let spoken = [store.tr(name), text ?? store.tr("Sin dato"),
                      partial ? store.tr("Datos parciales") : nil, warning.map { store.tr($0) }]
            .compactMap { $0 }.joined(separator: ", ")
        return Text(symbol + " " + (text ?? "—") + (partial ? " ⚠" : ""))
            .foregroundStyle(color ?? palette.text2)
            .padding(.horizontal, color == nil ? 0 : 4)
            .background {
                if let color {
                    RoundedRectangle(cornerRadius: 4).fill(palette.surface)
                        .overlay { RoundedRectangle(cornerRadius: 4).fill(color.opacity(0.06)) }
                }
            }
            .accessibilityLabel(spoken)
            .help(spoken)
    }

    private func macroChips(_ row: Record, includeMinerals: Bool = true) -> [(key: String, text: String)] {
        var specs = [("protein_g","P"), ("carbs_g","C"), ("fat_g",store.tr("G"))]
        if desktop && includeMinerals { specs += [("sodio_mg","Na"), ("potasio_mg","K"), ("magnesio_mg","Mg")] }
        return specs.compactMap { key, name in
            guard let value = Domain.value(row, key), value > 0 else { return nil }
            return (key, name + " " + journalNumber(value, digits: Domain.macroKeys.contains(key) ? 1 : 0))
        }
    }

    private func iconButton(_ icon: String, _ label: String, size: CGFloat = 16, width: CGFloat = 36, action: @escaping () -> Void) -> some View {
        Button(action: action) { NutriIcon(icon, size: size).frame(width: nutriTouchSize(width), height: nutriTouchSize(34)) }
            .buttonStyle(NutriButtonStyle(.quiet, height: nutriTouchSize(34), horizontal: 0))
            .accessibilityLabel(store.tr(label))
    }

    private func beginAdd(_ label: String) {
        if desktop {
            quickLabel = label
            quickFood = nil
            quickKey += 1
            scrollDestination = "quick-add"
        } else { editor = .entry(nil, label, nil, nil) }
    }

    private func rollToday() {
        let now = Day.key(Date())
        guard now != todayKey else { return }
        if day == todayKey { date = Date() }
        todayKey = now
    }

    private func toggleCollapsed(_ key: String) {
        var value = collapsed
        if !value.insert(key).inserted { value.remove(key) }
        if let data = try? JSONEncoder().encode(value.sorted()) { collapsedSections = String(decoding: data, as: UTF8.self) }
    }

    private func dragKey(_ type: String, _ id: String) -> String { journalDragKey(type, id: id, day: day, owner: store.owner) }

    private func move(_ payload: String, label: String, over: String?) -> Bool {
        #if os(iOS)
        defer { entryDropActive = false }
        #endif
        guard !busy, let id = payload.split(separator: "/").last.map(String.init) else { return false }
        if payload == dragKey("section", id), !label.isEmpty, over == nil, id != label,
           let from = labels.firstIndex(where: { $0.text("id") == id }),
           let to = labels.firstIndex(where: { $0.text("id") == label }) {
            run {
                var reordered = labels
                let item = reordered.remove(at: from)
                reordered.insert(item, at: to)
                labels = reordered
                do {
                    for (position, row) in reordered.enumerated() where row.number("sort_order") != Double(position) {
                        _ = try await store.update("meal_labels", ["id": "eq." + row.text("id")], ["sort_order": .number(Double(position))])
                    }
                } catch {
                    await loadLabels()
                    throw error
                }
                await loadLabels()
            }
            return true
        }
        let ordered = labels.flatMap { entries(in: $0.text("id")) } + entries(in: "")
        guard payload == dragKey("entry", id), id != over, let moving = ordered.first(where: { $0.text("id") == id }) else { return false }
        let source = labels.contains { $0.text("id") == moving.text("meal_label_id") } ? moving.text("meal_label_id") : ""
        var destination = entries(in: label).filter { $0.text("id") != id }
        if let over, let index = destination.firstIndex(where: { $0.text("id") == over }) {
            let from = ordered.firstIndex { $0.text("id") == id } ?? 0
            let to = ordered.firstIndex { $0.text("id") == over } ?? 0
            destination.insert(moving, at: index + (from < to ? 1 : 0))
        } else { destination.append(moving) }
        var changes = orderChanges(destination, movedID: source != label ? id : nil, label: label)
        if source != label {
            changes += orderChanges(entries(in: source).filter { $0.text("id") != id }, movedID: nil, label: source)
        }
        guard !changes.isEmpty else { return false }
        do {
            try store.reorderEntries(changes, day: day)
            return true
        } catch {
            store.report(error)
            return false
        }
    }

    private func orderChanges(_ rows: [Record], movedID: String?, label: String) -> [Record] {
        rows.enumerated().compactMap { order, row in
            let id = row.text("id")
            guard row.number("sort_order") != Double(order) || id == movedID else { return nil }
            var change: Record = ["id": .string(id), "sort_order": .number(Double(order))]
            if id == movedID {
                change["meal_label_id"] = label.isEmpty ? .null : .string(label)
                change["meal"] = labels.first(where: { $0.text("id") == label })?["name"] ?? .null
            }
            return change
        }
    }

    private static func rowOrder(_ a: Record, _ b: Record) -> Bool {
        let lhs = a.number("sort_order") ?? .infinity
        let rhs = b.number("sort_order") ?? .infinity
        if lhs != rhs { return lhs < rhs }
        return a.text("created_at") < b.text("created_at")
    }

    private func weight(_ grams: Double) -> String {
        journalQuantity(grams, dimension: .mass, us: store.units == "us")
    }

    private func volume(_ ml: Double) -> String {
        journalQuantity(ml, dimension: .volume, us: store.units == "us")
    }

    private func loadDay() async {
        let key = day
        let query = Store.entriesQuery(key)
        if let cache = store.cached("entry_nutrients", query) {
            serverRows = cache
            loadedDay = key
            failedDay = ""
        }
        do {
            let result = try await store.read("entry_nutrients", query)
            guard day == key, !Task.isCancelled else { return }
            serverRows = result
            loadedDay = key
            failedDay = ""
            #if DEBUG
            if store.snapshotScenario == "today-edit", editor == nil, let row = foodRows.first {
                editor = .entry(row, row.text("meal_label_id"), nil, nil)
            }
            #endif
        } catch {
            guard day == key, !Task.isCancelled, !(error is CancellationError), (error as? URLError)?.code != .cancelled else { return }
            if loadedDay == key { store.toast(store.tr("No se pudo cargar el día — revisa tu conexión.")) }
            else { failedDay = key }
        }
    }

    private func loadLabels() async {
        if let cached = store.cached("meal_labels", journalLabelsQuery) { labels = cached }
        do { labels = try await store.activeLabels() } catch { store.report(error, as: "No se pudieron cargar las etiquetas — revisa tu conexión.") }
    }

    private func loadReference() async {
        let key = day
        let start = Day.key(Day.add(date, -30))
        let targetQuery = ["order": "valid_from.desc.nullslast,dow.asc"]
        let historyQuery = dateFilter(start, key)
        if let cached = store.cached("targets", targetQuery) { targets = cached }
        history = store.cached("entry_nutrients", historyQuery) ?? []
        historyVersion += 1
        do {
            async let recent = store.read("entry_nutrients", historyQuery)
            let loadedTargets = try await store.read("targets", targetQuery)
            guard day == key, !Task.isCancelled else { return }
            targets = loadedTargets
            let loadedHistory = try await recent
            guard day == key, !Task.isCancelled else { return }
            history = loadedHistory
            historyVersion += 1
            let now = Date()
            let today = Day.key(now)
            let active = Domain.activePhase(targets, day: today)
            if active.contains(where: { !$0.object("rules").isEmpty || $0.text("goal") == "deficit" }) {
                let filter = dateFilter(Day.key(Day.add(now, -34)), today)
                async let body = store.read("body_metrics", filter)
                async let totals = store.read("daily_totals", filter)
                let result = try await phaseProposal(targets: targets, phase: active, body: body, totals: totals, today: now)
                if day == key, !Task.isCancelled { proposal = result }
            } else { proposal = nil }
        } catch { store.report(error) }
    }

    private func frequent(_ label: String) -> [Record] {
        journalFrequent(history, date: date, label: label, waterID: waterID, currentRows: rows, dayReady: loadedDay == day,
                        limit: .max)
    }

    private func openFromFood() {
        guard let food = store.logFood else { return }
        if let dated = Day.date(food.text("day")) { date = dated }
        let label = food.text("meal_label_id")
        if desktop {
            quickLabel = label
            quickFood = food
            quickKey += 1
        } else { editor = .entry(nil, label, food, nil) }
        store.logFood = nil
    }

    private func run(as message: String? = nil, _ action: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await action() } catch { store.report(error, as: message) }
        }
    }

    private func registerWater(_ ml: Double, custom: Bool = false) {
        let loggedDay = day
        let loggedAt = Date.ISO8601FormatStyle(includingFractionalSeconds: true).format(Date.now)
        run(as: "Error al registrar agua.") {
            try await addWater(ml, on: loggedDay, at: loggedAt)
            if custom { waterAmount = "" }
        }
    }

    private func addWater(_ ml: Double, on loggedDay: String, at loggedAt: String) async throws {
        let meta: Record = ["kcal": .number(0), "protein_g": .number(0), "carbs_g": .number(0), "fat_g": .number(0),
                            "micros": .object(["agua_ml": .number(100)])]
        var food: Record?
        if !waterID.isEmpty {
            do { food = try await store.read("foods", ["id": "eq." + waterID]).first(where: Domain.water) }
            catch let error as NutriError where error.code == "LOCAL_CACHE_MISS" { food = ["id": .string(waterID)] }
            catch let error as URLError where error.code != .cancelled { food = ["id": .string(waterID)] }
        }
        if food == nil {
            guard let owner = store.owner else { throw CancellationError() }
            let own = try await store.read("foods", ["select": "id,kcal,protein_g,carbs_g,fat_g,micros", "owner": "eq." + owner, "kcal": "eq.0", "order": "id.asc"])
            if let existing = own.first(where: Domain.water) { food = existing }
            else {
                food = try await store.insert("foods", meta.merging(["name": .string("Agua"), "source": .string("manual")]) { _, new in new })
            }
            if let id = food?.text("id") { try await store.patchPrefs(["water_food_id": .string(id)]) }
        }
        guard let food, !food.text("id").isEmpty else { throw NutriError("No se encontró el alimento para registrar agua.") }
        let payload: Record = ["id": .string(UUID().uuidString.lowercased()), "day": .string(loggedDay), "grams": .number(ml), "created_at": .string(loggedAt),
                               "food_id": food["id"] ?? .null, "recipe_id": .null, "meal_label_id": .null]
        let nutrients = meta.merging(food.filter { meta[$0.key] != nil }) { _, known in known }
        let row = payload.merging(Domain.scaled(nutrients, grams: ml)) { _, new in new }
            .merging(["item": .string("Agua")]) { _, new in new }
        if day == loggedDay { splashWater = waterRows.reduce(0) { $0 + ($1.number("grams") ?? 0) } + ml }
        try store.addEntry(payload, row: row)
    }

    private func remove(_ row: Record) {
        do { try store.removeEntry(row) }
        catch { store.report(error) }
    }

    private func copy(from source: String, to destination: String) async throws {
        let sourceRows = try await store.read("entry_nutrients", Store.entriesQuery(source))
        let sourceFood = journalFoods(sourceRows, waterID: waterID)
        guard !sourceFood.isEmpty else { throw NutriError("Ese día no tiene registros.") }
        let payload: [Record] = sourceFood.map { entryPayload($0).merging(["day": .string(destination)]) { _, new in new } }
        _ = try await store.insert("entries", payload)
        store.toast(store.tr("%n registros copiados.").replacingOccurrences(of: "%n", with: String(payload.count)))
        await loadDay()
    }

    private func clearDay() async throws {
        let ids = foodRows.map { $0.text("id") }
        guard !ids.isEmpty else { return }
        try store.clearFoodEntries(ids, day: day)
        store.toast(store.tr("El borrado del día está pendiente de sincronización."))
    }


}

private func entryPayload(_ row: Record) -> Record {
    ["meal_label_id": row["meal_label_id"] ?? .null, "food_id": row["food_id"] ?? .null,
     "recipe_id": row["recipe_id"] ?? .null, "grams": row["grams"] ?? .null]
}

#if os(iOS)
private struct JournalSheetDismissal: UIViewControllerRepresentable {
    let isDirty: () -> Bool
    let requestDismiss: () -> Void

    func makeUIViewController(context: Context) -> Controller { Controller() }

    func updateUIViewController(_ controller: Controller, context: Context) {
        controller.isDirty = isDirty
        controller.requestDismiss = requestDismiss
        controller.install()
    }

    final class Controller: UIViewController, UIAdaptivePresentationControllerDelegate {
        var isDirty: () -> Bool = { false }
        var requestDismiss: () -> Void = {}
        private weak var previousDelegate: UIAdaptivePresentationControllerDelegate?
        private weak var sheet: UIPresentationController?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            install()
        }

        func install() {
            var ancestor = parent
            while let controller = ancestor {
                if let presentation = controller.presentationController, controller.presentingViewController != nil {
                    if presentation.delegate !== self {
                        previousDelegate = presentation.delegate
                        presentation.delegate = self
                        sheet = presentation
                    }
                    return
                }
                ancestor = controller.parent
            }
        }

        override func willMove(toParent parent: UIViewController?) {
            if parent == nil, sheet?.delegate === self { sheet?.delegate = previousDelegate }
            super.willMove(toParent: parent)
        }

        func presentationControllerShouldDismiss(_ controller: UIPresentationController) -> Bool {
            !isDirty() && (previousDelegate?.presentationControllerShouldDismiss?(controller) ?? true)
        }

        func presentationControllerDidAttemptToDismiss(_ controller: UIPresentationController) {
            if isDirty() { requestDismiss() }
            else { previousDelegate?.presentationControllerDidAttemptToDismiss?(controller) }
        }

        func presentationControllerWillDismiss(_ controller: UIPresentationController) {
            previousDelegate?.presentationControllerWillDismiss?(controller)
        }

        func presentationControllerDidDismiss(_ controller: UIPresentationController) {
            previousDelegate?.presentationControllerDidDismiss?(controller)
        }
    }
}
#endif

private struct EntryEditor: View {
    enum Placement { case inline, rail, sheet }

    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    @FocusState private var queryFocused: Bool
    @FocusState private var amountFocused: Bool
    let row: Record?
    let day: String
    let initialLabel: String
    let initialFood: Record?
    let initialAmount: Double?
    let labels: [Record]
    let frequent: (String) -> [Record]
    let historyVersion: Int
    let placement: Placement
    let focusToken: Int
    let autoFocus: Bool
    let close: () -> Void
    let requestClose: () -> Void
    let onDirty: (Bool) -> Void
    let liveSummary: JournalSummary
    let onPreview: (Record?) -> Void
    let onSave: (String) -> Void
    @State private var suggestions = JournalSuggestions()
    @State private var chips: [JournalChoice] = []
    @State private var usage: [JournalChoice] = []
    @State private var moreTask: Task<Void, Never>?
    @State private var selectionTask: Task<Void, Never>?
    @State private var moreError = false
    @State private var moreDone = false
    @State private var selectedRecipeMeta: Record?
    @State private var search = ""
    @State private var selected: JournalChoice?
    @State private var unit = "g"
    @State private var amount = ""
    @State private var suggested: Double?
    @State private var label = ""
    @State private var hasInitialized = false

    private var density: Double? { selected?.row.number("density_g_ml") }
    private var grams: Double? {
        if amount.isEmpty { return suggested.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
        guard let value = decimal(amount) else { return nil }
        return journalEntryGrams(value, unit: unit, density: density)
    }
    private var isRecipe: Bool { selected?.isRecipe == true }
    private var isAdding: Bool { row == nil }
    private var meta: Record {
        guard let selected else { return [:] }
        if isRecipe { return store.journalCatalog.recipeMeta(selected.key) ?? selectedRecipeMeta ?? [:] }
        return selected.row["kcal"] == nil || selected.row["item"] != nil ? [:] : selected.row
    }
    private var livePreview: Record? {
        guard selected != nil, let grams else { return nil }
        return journalEntryContribution(meta: meta, grams: grams, existing: row)
    }

    private var choices: [JournalChoice] { selected == nil ? suggestions.choices : [] }

    private var canSave: Bool { grams != nil && selected != nil }

    private var hasChanges: Bool {
        guard hasInitialized else { return false }
        let originalChoice = (row ?? initialFood).map { JournalChoice($0).id }
        if selected?.id != originalChoice || label != (row?.text("meal_label_id") ?? initialLabel) { return true }
        if selected == nil { return !search.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        if amount.isEmpty { return suggested != (row?.number("grams") ?? initialAmount) }
        guard let grams else { return true }
        return grams != (row?.number("grams") ?? initialAmount)
    }

    private var fields: some View {
        VStack(alignment: .leading, spacing: 16) {
            if placement == .rail {
                HStack(alignment: .firstTextBaseline) {
                    (Text(row?.text("item") ?? "").font(.nutriDisplay(18)) +
                     Text(row?.text("brand").isEmpty == false ? "  " + (row?.text("brand") ?? "") : "")
                        .font(.nutriSans(14)).foregroundColor(palette.text3))
                    Spacer(minLength: 0)
                    Button(action: requestClose) { NutriIcon("x").frame(width: 36, height: 36) }
                        .buttonStyle(.plain).keyboardShortcut(.cancelAction).accessibilityLabel(store.tr("Cerrar"))
                }
            }
            if isAdding {
                labelPicker
                if selected == nil { frequentChips }
                queryField
                if selected == nil { newFoodButton }
            }
            if selected != nil {
                quantityField
                if meta.isEmpty { missingNutrition }
                if !isAdding { labelPicker }
                if !usesPhoneSheet {
                    buttons
                } else if isAdding {
                    clearSelection
                } else {
                    deleteButton
                }
                if !isAdding { contributionPanel }
            }
        }
    }

    private var usesPhoneSheet: Bool { nutriPhoneLayout && placement == .sheet }

    var body: some View {
        Group {
            if usesPhoneSheet {
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        fields
                        liveSummary
                    }
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .scrollDismissesKeyboard(.interactively)
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if selected != nil {
                        HStack(spacing: 8) {
                            saveButton
                            if amountFocused {
                                Button(store.tr("Listo")) { amountFocused = false }
                                    .buttonStyle(NutriButtonStyle(.secondary))
                                    .accessibilityIdentifier("keyboard.done")
                            }
                        }
                        .padding(.horizontal, 16).padding(.vertical, 8)
                        .background(palette.bg)
                    }
                }
            } else {
                fields
            }
        }
        .padding(placement == .sheet ? 0 : 16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            if placement != .sheet {
                RoundedRectangle(cornerRadius: 16).fill(palette.surface)
                RoundedRectangle(cornerRadius: 16).strokeBorder(palette.border)
            }
        }
        .task {
            if !hasInitialized {
                hasInitialized = true
                label = row?.text("meal_label_id") ?? initialLabel
                unit = store.units == "us" ? "oz" : "g"
                updateChips()
                if let row { pick(JournalChoice(row), suggested: row.number("grams")) }
                else if let initialFood { pick(JournalChoice(initialFood), suggested: initialAmount) }
                if autoFocus { queryFocused = true }
            }
        }
        .onChange(of: store.journalCatalog.revision) { _, _ in
            updateLocalChoices()
            if let selected, selected.row["item"] != nil, let full = store.journalCatalog.item(selected.id) {
                self.selected = full
            }
        }
        .onChange(of: store.journalCatalogLoading) { _, loading in
            if !loading { updateLocalChoices() }
        }
        .onChange(of: historyVersion) { _, _ in
            updateUsage()
        }
        .onChange(of: store.entryVersion) { _, _ in
            updateUsage()
        }
        .onChange(of: label) { _, _ in updateChips() }
        .onChange(of: day) { _, _ in updateChips() }
        .onChange(of: focusToken) { _, _ in queryFocused = true }
        .onChange(of: livePreview) { _, value in onPreview(value) }
        .onChange(of: hasChanges, initial: true) { _, changed in onDirty(changed) }
        .onChange(of: store.units) { _, units in changeUnit(units == "us" ? "oz" : "g") }
        .onDisappear {
            resetMoreSearch()
            selectionTask?.cancel()
            selectionTask = nil
            if livePreview != nil { onPreview(nil) }
        }
    }

    private var labelPicker: some View {
        VStack(alignment: .leading, spacing: 4) {
            fieldLabel("Etiqueta")
            NutriSelect(value: label, select: { label = $0 },
                        options: [("", store.tr("Sin etiqueta"))] + labels.map { ($0.text("id"), $0.text("name")) },
                        currentLabel: store.tr("Sin etiqueta"))
            .accessibilityLabel(store.tr("Etiqueta"))
        }
    }

    @ViewBuilder
    private var frequentChips: some View {
        if !chips.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                Text(store.tr("Elementos frecuentes")).font(.nutriSans(14)).foregroundStyle(palette.text3)
                NutriFlow {
                    ForEach(chips) { item in
                        Button { pick(item, suggested: item.row.number("grams")) } label: {
                            (Text(item.row.text("item")).font(.nutriSans(14)).foregroundColor(palette.text)
                             + Text(item.row.text("brand").isEmpty ? "" : " " + item.row.text("brand")).font(.nutriSans(12)).foregroundColor(palette.text3))
                                .lineLimit(1)
                        }.buttonStyle(NutriButtonStyle(.secondary, radius: 22))
                    }
                }
            }
        }
    }

    private var queryField: some View {
        VStack(alignment: .leading, spacing: 4) {
            fieldLabel("Alimento o receta")
            TextField(store.tr("Alimento o receta"), text: Binding(get: { search }, set: { value in
                guard search != value else { return }
                let sameQuery = selected == nil && JournalChoice.normalize(search) == JournalChoice.normalize(value)
                search = value
                guard !sameQuery else { return }
                selected = nil
                suggested = nil
                selectionTask?.cancel()
                selectionTask = nil
                resetMoreSearch()
                suggestions = JournalSuggestions()
                updateLocalChoices()
                if search.isEmpty { updateChips() }
            }), prompt: Text(store.tr("Buscar…")).foregroundColor(palette.text3))
            .font(usesPhoneSheet ? .body : .nutriSans(16))
            #if os(iOS)
            .autocorrectionDisabled(usesPhoneSheet)
            #endif
            .nutriInput(focus: $queryFocused)
            .accessibilityLabel(store.tr("Alimento o receta"))
            .accessibilityIdentifier("entryEditor.search")
            .onKeyPress(.downArrow) { highlight(1) }
            .onKeyPress(.upArrow) { highlight(-1) }
            .onSubmit {
                if let active = choices.first(where: { $0.id == suggestions.activeID }) { pick(active, suggested: nil) }
                else if selected != nil { save() }
            }
            if !choices.isEmpty {
                resultList
            }
            if selected == nil, !cleanText(search).isEmpty { searchOptions }
        }
    }

    private func highlight(_ delta: Int) -> KeyPress.Result {
        suggestions.highlight(delta) ? .handled : .ignored
    }

    private var resultList: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(choices) { choice in
                        Button { pick(choice, suggested: nil) } label: {
                            HStack {
                                (Text(choice.row.text("name")) +
                                 Text(choice.row.text("brand").isEmpty ? "" : "  " + choice.row.text("brand"))
                                    .font(.nutriSans(14)).foregroundColor(palette.text3))
                                Spacer()
                                if choice.isRecipe {
                                    Text(store.tr("receta")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                                }
                            }
                            .padding(.horizontal, 12).padding(.vertical, 8)
                            .frame(minHeight: 44)
                            .background(suggestions.activeID == choice.id ? palette.surface3 : .clear)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("entryEditor.choice.\(choice.id)")
                        .id(choice.id)
                    }
                }
            }
            .onChange(of: suggestions.activeID) { _, id in
                if let id { proxy.scrollTo(id) }
            }
        }
        .frame(height: min(240, CGFloat(choices.count) * 44))
        .nutriCard(radius: 12, fill: palette.surface2)
    }

    @ViewBuilder
    private var searchOptions: some View {
        let catalog = store.journalCatalog
        if !catalog.isComplete {
            fieldLabel(store.journalCatalogLoading ? "Cargando catálogo…" : "El catálogo aún no está disponible en este dispositivo.")
        } else if choices.isEmpty, moreTask == nil {
            fieldLabel("Sin coincidencias.")
        }
        if suggestions.hasHidden {
            Button(store.tr("Ver más coincidencias")) { suggestions.showMore() }
                .buttonStyle(NutriButtonStyle(.quiet))
                .accessibilityIdentifier("entryEditor.showMore")
        }
        if !store.demoActive, store.networkAvailable, !store.offline, !moreDone {
            Button { searchMore() } label: {
                Text(store.tr(moreTask == nil ? "Buscar más opciones" : "Buscando…"))
                    .foregroundStyle(palette.accent).frame(minHeight: 44, alignment: .leading)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("entryEditor.searchMore")
            .disabled(moreTask != nil)
            if moreError { fieldLabel("No se pudo buscar. Revisa tu conexión.") }
        }
    }

    private var missingNutrition: some View {
        let loading = selectionTask != nil || (isRecipe && store.journalCatalogLoading)
        return fieldLabel(isRecipe ? (loading ? "Cargando nutrientes de la receta…" : "Los nutrientes de esta receta aún no están disponibles.")
                          : "Los datos del alimento aún no están disponibles.")
    }

    private var newFoodButton: some View {
        Button {
            if usesPhoneSheet { close() }
            store.newFood = ["name": .string(cleanText(search)), "day": .string(day), "meal_label_id": label.isEmpty ? .null : .string(label)]
        } label: {
            Text("＋ " + store.tr("Nuevo alimento")).font(.nutriSans(14))
                .foregroundStyle(palette.accent).frame(minHeight: 44, alignment: .leading)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("entryEditor.newFood")
    }

    private var quantityField: some View {
        let title = unit == "ml" ? store.tr("Mililitros") : unit == "fl oz" ? "Fl oz" : unit == "oz" ? "Oz" : store.tr("Gramos")
        let portions = selected?.row.array("portions").compactMap(\.object) ?? []
        return VStack(alignment: .leading, spacing: 4) {
            HStack {
                fieldLabel(title)
                Spacer()
                if let density, density > 0 {
                    let options = store.units == "us" ? ["oz", "fl oz"] : ["g", "ml"]
                    HStack(spacing: 0) {
                        ForEach(options, id: \.self) { option in
                            Button { changeUnit(option) } label: {
                                Text(option).font(.nutriSans(14, weight: .medium)).padding(.horizontal, 16)
                                    .frame(minHeight: nutriTouchSize(28))
                                    .foregroundStyle(unit == option ? palette.bg : palette.text2)
                                    .background(unit == option ? palette.accent : palette.surface2)
                            }.buttonStyle(.plain).accessibilityAddTraits(unit == option ? .isSelected : [])
                        }
                    }.nutriCard(radius: 8).clipShape(RoundedRectangle(cornerRadius: 8))
                }
            }
            TextField(title, text: $amount, prompt: Text(suggested.map { journalNumber(convert($0, to: unit), digits: unit == "g" || unit == "ml" ? 1 : 2) } ?? "")
                .foregroundColor(palette.text3))
                .nutriDecimalKeyboard()
                .font(usesPhoneSheet ? .body.monospacedDigit() : .nutriMono(16))
                .nutriInput(focus: $amountFocused).onSubmit(save)
                .accessibilityIdentifier("entryEditor.amount")
            if unit != "g", !amount.isEmpty, let grams {
                Text(massEstimate(grams)).font(.nutriMono(12)).foregroundStyle(palette.text3)
            } else if unit != "g", let value = decimal(amount), let raw = Domain.grams(value, unit: unit, density: density),
                      raw < 0.05, let factor = Domain.grams(1, unit: unit, density: density) {
                let minimum = draftNumber(ceil(0.05 / factor * 1e9) / 1e9)
                Text(store.tr("Cantidad mínima: %n para registrar 0.1 g.")
                    .replacingOccurrences(of: "%n", with: minimum + " " + unit))
                    .font(.nutriSans(12)).foregroundStyle(palette.warn)
            }
            if !portions.isEmpty {
                NutriFlow {
                    ForEach(portions, id: \.self) { portion in
                        let g = portion.number("grams") ?? 0
                        Button {
                            let entered = amount.isEmpty ? 0 : grams ?? 0
                            amount = draftNumber(convert(Domain.round(entered + g, 1), to: unit))
                        } label: {
                            let name = portion.text("name")
                            let shown = store.units == "us"
                                ? "\(journalNumber(g / Domain.gramsPerOunce)) oz"
                                : "\(journalNumber(g, digits: 3)) g"
                            Text(verbatim: "+ \(name) (\(shown))")
                                .foregroundStyle(palette.text)
                        }
                        .buttonStyle(NutriButtonStyle(.secondary, height: 36, radius: 18))
                    }
                }.padding(.top, 4)
            }
        }
    }

    private func massEstimate(_ grams: Double) -> String {
        let estimate = "≈ \(journalNumber(grams)) g"
        guard unit == "ml" || unit == "fl oz", let density else { return estimate }
        let label = store.tr("densidad")
        let value = journalNumber(density, digits: 4)
        return "\(estimate) (\(label) \(value) g/ml)"
    }

    private var buttons: some View {
        Group {
            if isAdding {
                HStack(spacing: 8) {
                    clearSelection
                    saveButton
                }
            } else {
                VStack(spacing: 16) {
                    saveButton
                    deleteButton
                }
            }
        }
    }

    private var clearSelection: some View {
        Button {
            selectionTask?.cancel()
            selectionTask = nil
            selected = nil
            search = ""
            amount = ""
            suggested = nil
            suggestions = JournalSuggestions()
            updateChips()
            queryFocused = true
        } label: { Text(store.tr("Cancelar")).frame(maxWidth: .infinity) }
            .buttonStyle(NutriButtonStyle())
    }

    private var deleteButton: some View {
        Button {
            if let row { remove(row) }
        } label: { Text(store.tr("Borrar")).frame(maxWidth: .infinity) }
        .buttonStyle(NutriButtonStyle(.danger))
        .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(palette.danger).allowsHitTesting(false) }
    }

    private var saveButton: some View {
        Button(action: save) {
            Text(store.tr(isAdding ? "Registrar" : "Guardar"))
                .font(usesPhoneSheet ? .body.weight(.semibold) : .nutriSans(14, weight: .medium))
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(NutriButtonStyle(.primary)).disabled(!canSave)
            .accessibilityIdentifier("entryEditor.save")
    }

    private var contributionPanel: some View {
        let data = livePreview ?? row ?? [:]
        let favorites = Set(store.prefs.array("fav_micros").compactMap(\.string))
        let base = Set(Domain.micros.prefix(8).map(\.key)).union(favorites)
        let visible = Domain.micros.filter { base.contains($0.key) && $0.key != "agua_ml" }
        let hidden = Domain.micros.filter { !base.contains($0.key) && $0.key != "agua_ml" }
        return VStack(alignment: .leading, spacing: 0) {
            Text(store.tr("Aporta")).font(.nutriSans(14)).foregroundStyle(palette.text3).padding(.bottom, 8)
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
                ForEach(Domain.macroKeys, id: \.self) { key in
                    VStack(spacing: 2) {
                        let value = data.number(key)
                        Text(value.map { journalNumber($0) + (key == "kcal" ? "" : " g") } ?? store.tr("Sin dato"))
                            .font(.nutriMono(18))
                            .foregroundStyle(value == nil || value == 0 ? palette.text3 : palette.nutrient(key))
                            .lineLimit(1).minimumScaleFactor(0.60)
                        let label = ["kcal":"Kcal","protein_g":"Prot","carbs_g":"Carbs","fat_g":"Grasa"][key] ?? key
                        Text(store.tr(label)).font(.nutriSans(12)).foregroundStyle(palette.text3)
                    }
                }
            }.padding(.bottom, 12)
            ForEach(visible) { nutrient in contribution(nutrient.label, nutrient.key, nutrient.unit, data: data) }
            if !hidden.isEmpty {
                DisclosureGroup(store.tr("Más micros (%n)").replacingOccurrences(of: "%n", with: String(hidden.count))) {
                    VStack(alignment: .leading, spacing: 0) {
                        let categories = hidden.reduce(into: [String]()) {
                            if !$0.contains($1.category) { $0.append($1.category) }
                        }
                        ForEach(categories, id: \.self) { category in
                            Text(store.tr(category).uppercased()).font(.nutriSans(12)).tracking(0.3)
                                .foregroundStyle(palette.text3).padding(.top, 12).padding(.bottom, 4)
                            ForEach(hidden.filter { $0.category == category }) { nutrient in
                                contribution(nutrient.label, nutrient.key, nutrient.unit, data: data)
                            }
                        }
                    }
                }.font(.nutriSans(14)).foregroundStyle(palette.text2).padding(.vertical, 12)
            }
        }.padding(12).nutriCard(radius: 12, fill: palette.surface2)
    }

    private func contribution(_ label: String, _ key: String, _ unit: String, data: Record) -> some View {
        let coverage = Domain.coverage(data, key)
        let value = Domain.value(data, key)
        let amount = value.map { journalNumber($0, digits: 2) + " " + unit } ?? store.tr("Sin dato")
        let partial = coverage == .partial ? " · " + store.tr("Datos parciales") : ""
        return VStack(spacing: 0) {
            Rectangle().fill(palette.border).frame(height: 1)
            HStack {
                Text(store.tr(label)).foregroundStyle(palette.text2)
                Spacer(minLength: 6)
                Text(amount + partial).font(.nutriMono(14)).foregroundStyle(coverage == .complete ? palette.text : palette.text3)
            }.font(.nutriSans(14)).padding(.vertical, 6)
        }
    }

    private func fieldLabel(_ label: String) -> some View {
        Text(store.tr(label)).font(.nutriSans(14)).foregroundStyle(palette.text2)
    }

    private func updateUsage() {
        usage = frequent(label).map { JournalChoice($0) }
        if chips.isEmpty && search.isEmpty { chips = Array(usage.prefix(8)) }
    }

    private func updateChips() {
        updateUsage()
        chips = Array(usage.prefix(8))
    }

    private func updateLocalChoices() {
        guard selected == nil, suggestions.local == nil, !cleanText(search).isEmpty else { return }
        let catalog = store.journalCatalog
        let hits = catalog.search(search, frequent: usage, water: store.prefs.text("water_food_id"))
        if !hits.isEmpty || catalog.isComplete { suggestions.seed(hits) }
    }

    private func resetMoreSearch() {
        moreTask?.cancel()
        moreTask = nil
        moreDone = false
        moreError = false
    }

    private func searchMore() {
        let query = cleanText(search)
        guard moreTask == nil, selected == nil, !query.isEmpty, !store.offline, !store.demoActive else { return }
        let account = store.identity
        let needle = JournalChoice.normalize(query)
        moreError = false
        moreTask = Task {
            defer { if !Task.isCancelled { moreTask = nil } }
            do {
                let literal = query.map { "\\%*_".contains($0) ? "\\" + String($0) : String($0) }.joined()
                let filter = "ilike.%\(literal)%"
                func searchQuery(_ columns: [String: String], field: String) -> [String: String] {
                    columns.merging([field: filter, "order": "id.asc", "limit": "16"]) { _, next in next }
                }
                let foodNames = searchQuery(Store.catalogQuery, field: "name")
                let foodBrands = searchQuery(Store.catalogQuery, field: "brand")
                let recipeNames = searchQuery(Store.journalRecipesQuery, field: "name")
                async let names = store.read("foods", foodNames, allowCached: false)
                async let brands = store.read("foods", foodBrands, allowCached: false)
                async let recipes = store.read("recipes", recipeNames, allowCached: false)
                let (nameRows, brandRows, recipeRows) = try await (names, brands, recipes)
                guard !Task.isCancelled, account == store.identity, JournalChoice.normalize(search) == needle, selected == nil else { return }
                let water = store.prefs.text("water_food_id")
                let remote = JournalCatalog(foods: nameRows + brandRows, recipes: recipeRows)
                suggestions.append(remote.search(needle, frequent: usage, water: water))
                if query.count >= 3, !store.anonymous,
                   let semantic = try? await searchSemanticFoods(store: store, query: query) {
                    guard !Task.isCancelled, account == store.identity, JournalChoice.normalize(search) == needle, selected == nil else { return }
                    suggestions.append(semantic.map { JournalChoice($0) }.filter { !$0.isWater && $0.key != water })
                }
                if !Task.isCancelled { moreDone = true }
            } catch {
                guard !Task.isCancelled, account == store.identity, JournalChoice.normalize(search) == needle, selected == nil else { return }
                if (error as? NutriError)?.code == Supabase.sessionExpiredCode { store.report(error) }
                else { moreError = true }
            }
        }
    }

    private func pick(_ item: JournalChoice, suggested: Double?) {
        let cached = store.journalCatalog.item(item.id)
        if cached == nil, store.journalCatalog.isComplete, suggestions.local?.contains(where: { $0.id == item.id }) == true {
            store.toast(store.tr("Los datos del alimento aún no están disponibles."))
            return
        }
        selectionTask?.cancel()
        selectionTask = nil
        resetMoreSearch()
        selected = cached ?? item
        selectedRecipeMeta = nil
        let row = selected?.row ?? item.row
        search = row.text("name").isEmpty ? row.text("item") : row.text("name")
        if usesPhoneSheet { queryFocused = false }
        amount = ""
        self.suggested = suggested
        suggestions = JournalSuggestions()
        let needsItem = cached == nil && item.row["item"] != nil
        let needsMeta = item.isRecipe && cached == nil
        guard needsItem || needsMeta, !store.offline, !store.demoActive else { return }
        let account = store.identity
        selectionTask = Task {
            defer { if !Task.isCancelled { selectionTask = nil } }
            let query = ["id": "eq." + item.key]
            do {
                if needsItem {
                    let full = try await store.read(item.isRecipe ? "recipes" : "foods", query).first
                    guard !Task.isCancelled, account == store.identity, selected?.id == item.id else { return }
                    if let full { selected = JournalChoice(full, isRecipe: item.isRecipe) }
                }
                if needsMeta {
                    let data = try await store.read("recipe_per_100g", ["recipe_id": "eq." + item.key]).first
                    guard !Task.isCancelled, account == store.identity, selected?.id == item.id else { return }
                    selectedRecipeMeta = data
                }
            } catch {
                guard !Task.isCancelled, account == store.identity else { return }
                if (error as? NutriError)?.code == Supabase.sessionExpiredCode { store.report(error) }
            }
        }
    }

    private func convert(_ grams: Double, to unit: String) -> Double {
        switch unit {
        case "oz": return grams / Domain.gramsPerOunce
        case "ml": return grams / (density ?? 1)
        case "fl oz": return grams / ((density ?? 1) * Domain.mlPerFluidOunce)
        default: return grams
        }
    }

    private func changeUnit(_ next: String) {
        if let value = decimal(amount), let raw = Domain.grams(value, unit: unit, density: density) {
            amount = draftNumber(convert(grams ?? raw, to: next))
        }
        unit = next
    }

    private func save() {
        guard let grams, let selected else { return }
        do {
            let id = selected.key
            guard UUID(uuidString: id) != nil else { throw NutriError("Elige un alimento o una receta.") }
            let patch: Record = ["grams": .number(grams), "meal_label_id": label.isEmpty ? .null : .string(label)]
            var payload = patch
            payload["day"] = .string(day)
            payload["id"] = row?["id"] ?? .string(UUID().uuidString.lowercased())
            payload["food_id"] = isRecipe ? .null : .string(id)
            payload["recipe_id"] = isRecipe ? .string(id) : .null
            payload["created_at"] = row?["created_at"] ?? .string(Date.ISO8601FormatStyle(includingFractionalSeconds: true).format(Date.now))
            if let row { payload["sort_order"] = row["sort_order"] }
            let nutrients = journalEntryContribution(meta: meta, grams: grams, existing: row)
            let preview = payload.merging(nutrients) { _, new in new }.merging([
                "item": .string(search), "brand": selected.row["brand"] ?? .null,
                "meal": labels.first(where: { $0.text("id") == label })?["name"] ?? .null
            ]) { _, new in new }
            if let row {
                let update = patch.filter { row[$0.key, default: .null] != $0.value }
                if !update.isEmpty { try store.editEntry(row.text("id"), patch: update, row: preview, base: row) }
            } else {
                try store.addEntry(payload, row: preview)
            }
            onSave(label)
        } catch { store.report(error) }
    }

    private func remove(_ row: Record) {
        do {
            try store.removeEntry(row)
            close()
        } catch { store.report(error) }
    }
}

struct MealLabelsView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let close: () -> Void
    @State private var labels: [Record] = []
    @State private var name = ""
    @State private var draftNames: [String: String] = [:]
    @FocusState private var focused: String?
    @State private var busy = false

    var body: some View {
        NutriSheet(store.tr("Etiquetas"), close: close, showsFooter: false) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 8) {
                    TextField(store.tr("Nueva etiqueta"), text: $name).nutriInput().onSubmit(add)
                    Button(store.tr("Añadir"), action: add).buttonStyle(NutriButtonStyle(.primary, horizontal: 16))
                        .disabled(cleanText(name).isEmpty)
                }
                if labels.isEmpty {
                    Text(store.tr("Sin etiquetas aún")).foregroundStyle(palette.text2)
                        .frame(maxWidth: .infinity).padding(.vertical, 16)
                }
                VStack(spacing: 8) {
                    ForEach(Array(labels.enumerated()), id: \.offset) { index, row in
                        HStack(spacing: 8) {
                            let id = row.text("id")
                            TextField(store.tr("Nombre"), text: Binding(get: { draftNames[id] ?? row.text("name") },
                                                                      set: { draftNames[id] = $0 }))
                                .textFieldStyle(.plain)
                                .focused($focused, equals: id)
                                .onSubmit { rename(row) }
                            labelIcon("arrow-up", "Subir") { run { try await move(index, -1) } }.disabled(index == 0)
                            labelIcon("arrow-down", "Bajar") { run { try await move(index, 1) } }.disabled(index + 1 == labels.count)
                            labelIcon("trash-2", "Borrar", destructive: true) { run { try await archive(row) } }
                        }
                        .padding(.leading, 12).padding(.trailing, 8).padding(.vertical, 4)
                        .nutriCard(radius: 12, fill: palette.surface2)
                    }
                }
                if store.undoTitle == store.tr("Etiqueta borrada") {
                    JournalUndoInline()
                }
            }.disabled(busy)
        } footer: { EmptyView() }
        .task { do { try await reload() } catch { store.report(error) } }
        .onChange(of: focused) { previous, _ in
            if let previous, let row = labels.first(where: { $0.text("id") == previous }) { rename(row) }
        }
    }

    private func labelIcon(_ icon: String, _ label: String, destructive: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) { NutriIcon(icon, size: 16).frame(width: 24) }
            .buttonStyle(NutriButtonStyle(destructive ? .danger : .quiet, height: 32, horizontal: 0))
            .accessibilityLabel(store.tr(label))
    }

    private func reload() async throws {
        labels = try await store.activeLabels()
        NotificationCenter.default.post(name: .nutriLabelsChanged, object: nil)
    }

    private func run(_ action: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await action(); try await reload() } catch { store.report(error) }
        }
    }

    private func add() {
        run {
            let label = cleanText(name)
            guard !label.isEmpty, let owner = store.owner else { return }
            let all = try await store.read("meal_labels", ["owner": "eq." + owner])
            let order = (labels.compactMap { $0.number("sort_order") }.max() ?? 0) + 1
            if let same = all.first(where: { $0.text("name") == label }) {
                guard let flag = same["archived_at"], flag != .null else { throw NutriError("Ya existe una etiqueta con ese nombre.") }
                _ = try await store.update("meal_labels", ["id": "eq." + same.text("id")], ["archived_at": .null, "sort_order": .number(order)])
            } else {
                _ = try await store.insert("meal_labels", ["name": .string(label), "sort_order": .number(order)])
            }
            name = ""
        }
    }

    private func rename(_ row: Record) {
        let id = row.text("id")
        guard let draft = draftNames.removeValue(forKey: id), cleanText(draft) != row.text("name"), !cleanText(draft).isEmpty else { return }
        Task {
            do {
                _ = try await store.update("meal_labels", ["id": "eq." + id], ["name": .string(cleanText(draft))])
                try await reload()
            } catch { store.report(error) }
        }
    }

    private func archive(_ row: Record) async throws {
        let filter = ["id": "eq." + row.text("id")]
        let timestamp = Date.now.ISO8601Format()
        _ = try await store.update("meal_labels", filter, ["archived_at": .string(timestamp)])
        labels.removeAll { $0.text("id") == row.text("id") }
        store.undo(store.tr("Etiqueta borrada")) {
            _ = try await store.update("meal_labels", filter.merging(["archived_at": "eq." + timestamp]) { _, new in new }, ["archived_at": .null])
            try await reload()
        }
    }

    private func move(_ index: Int, _ offset: Int) async throws {
        var ordered = labels
        guard ordered.indices.contains(index + offset) else { return }
        ordered.swapAt(index, index + offset)
        for (position, label) in ordered.enumerated() where label.number("sort_order") != Double(position) {
            _ = try await store.update("meal_labels", ["id": "eq." + label.text("id")], ["sort_order": .number(Double(position))])
        }
    }
}

private struct MealTemplatesView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let day: String
    let entries: [Record]
    let close: () -> Void
    let reload: () async -> Void
    @State private var name = ""
    @State private var busy = false

    private var templates: [Record] { store.prefs.array("meal_templates").compactMap(\.object) }

    var body: some View {
        NutriSheet(store.tr("Plantillas de comida"), close: close, showsFooter: false) {
            VStack(alignment: .leading, spacing: 12) {
                if templates.isEmpty {
                    Text(store.tr("Aún no tienes plantillas. Guarda el día actual como una para reutilizarla en cualquier fecha."))
                        .font(.nutriSans(14)).foregroundStyle(palette.text2)
                }
                ForEach(templates, id: \.self) { row in
                    HStack(spacing: 8) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(row.text("name")).font(.nutriSans(14)).lineLimit(1)
                            Text(store.tr("%n alimentos").replacingOccurrences(of: "%n", with: String(row.array("items").count)))
                                .font(.nutriSans(12)).foregroundStyle(palette.text3)
                        }
                        Spacer(minLength: 4)
                        Button(store.tr("Añadir")) { run(as: "Error al añadir.") { try await apply(row) } }.buttonStyle(NutriButtonStyle(.primary, height: 40, radius: 8))
                        Button(role: .destructive) { run { try await remove(row) } } label: { NutriIcon("trash-2", size: 18) }
                            .buttonStyle(NutriButtonStyle(.quiet, height: 40, horizontal: 8)).accessibilityLabel(store.tr("Borrar"))
                    }.padding(8).nutriCard(radius: 12, fill: .clear)
                }
                Rectangle().fill(palette.border).frame(height: 1)
                TextField(store.tr("Nombre de la plantilla"), text: $name).nutriInput().onSubmit { run(save) }
                Button { run(save) } label: {
                    Text(store.tr("Guardar el día actual como plantilla")).frame(maxWidth: .infinity)
                }
                .buttonStyle(NutriButtonStyle(.primary)).disabled(entries.isEmpty || cleanText(name).isEmpty)
                if entries.isEmpty {
                    Text(store.tr("Este día no tiene alimentos que guardar.")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                }
                Button(action: close) { Text(store.tr("Cerrar")).frame(maxWidth: .infinity) }
                    .buttonStyle(NutriButtonStyle())
                if store.undoTitle == store.tr("Plantilla borrada") { JournalUndoInline() }
            }.disabled(busy)
        } footer: { EmptyView() }
    }

    private func run(as message: String? = nil, _ action: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await action() } catch { store.report(error, as: message) }
        }
    }

    private func write(_ values: [Record]) async throws {
        try await store.patchPrefs(["meal_templates": .array(values.map(JSONValue.object))])
    }

    private func save() async throws {
        guard !entries.isEmpty, !cleanText(name).isEmpty else { return }
        let template: Record = ["id": .string(UUID().uuidString.lowercased()), "name": .string(cleanText(name)),
                                "items": .array(entries.map { .object(entryPayload($0)) })]
        try await write(templates + [template])
        name = ""
        store.toast(store.tr("Plantilla guardada."))
    }

    private func remove(_ row: Record) async throws {
        let previous = templates
        let index = previous.firstIndex(of: row) ?? previous.count
        try await write(previous.filter { $0.text("id") != row.text("id") })
        store.undo(store.tr("Plantilla borrada")) {
            var current = templates.filter { $0.text("id") != row.text("id") }
            current.insert(row, at: min(index, current.count))
            try await write(current)
        }
    }

    private func apply(_ template: Record) async throws {
        async let foodRows = store.catalog()
        async let recipeRows = store.read("recipes", ["select": "id"])
        let (foods, recipes) = try await (foodRows, recipeRows)
        let waterID = store.prefs.text("water_food_id")
        let foodIDs = Set(foods.filter { $0.text("id") != waterID && !Domain.water($0) }.map { $0.text("id") })
        let recipeIDs = Set(recipes.map { $0.text("id") })
        let items = template.array("items").compactMap(\.object)
        let valid = items.filter { foodIDs.contains($0.text("food_id")) || recipeIDs.contains($0.text("recipe_id")) }
        guard !valid.isEmpty else { throw NutriError("Las comidas de esta plantilla ya no existen.") }
        _ = try await store.insert("entries", valid.map { item in entryPayload(item).merging(["day": .string(day)]) { _, new in new } })
        let message = valid.count < items.count ? store.tr("%n añadidos · %m omitidos").replacingOccurrences(of: "%m", with: String(items.count - valid.count))
            : store.tr("%n registros copiados.")
        store.toast(message.replacingOccurrences(of: "%n", with: String(valid.count)))
        await reload()
        close()
    }
}

private struct SummarySettingsView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let close: () -> Void
    @State private var saving = false

    private var activeView: String {
        let value = store.prefs.text("today_view")
        return journalViews.contains(value) ? value : "estado"
    }
    private var all: Record { store.prefs.object("today_card") }
    private var config: Record {
        ["items": .array(journalDefaultItems.map(JSONValue.string)),
         "showRanges": .bool(false), "mode": .string(activeView == "estado" ? "meta" : "delta")]
            .merging(all.object(activeView)) { _, new in new }
    }
    private var items: [String] { config.array("items").compactMap(\.string) }
    private var choices: [String] { (Domain.macroKeys + Domain.micros.map(\.key)).filter { !items.contains($0) && $0 != "agua_ml" } }

    var body: some View {
        JournalSheet(store.tr("Personalizar resumen"), closeID: "today.summary.settings.close", close: close) {
            VStack(alignment: .leading, spacing: 12) {
                Text(store.tr("Diseño actual") + ": " + store.tr(journalViewNames[activeView] ?? "")
                     + " · " + store.tr("cámbialo con las flechas de la card"))
                    .font(.nutriSans(12)).foregroundStyle(palette.text3)
                VStack(alignment: .leading, spacing: 4) {
                    caption("Variable principal")
                    mode("delta", label: "Faltante absoluto", example: "−318 kcal")
                    mode("pct", label: "Faltante en %", example: "−18%")
                    mode("meta", label: "Metas", example: "1482/1800")
                }
                VStack(alignment: .leading, spacing: 4) {
                    caption("Nutrientes")
                    if activeView == "objetivos" {
                        Text(store.tr("El orden asigna el lugar: 1º anillo, 2º–4º barras, resto tarjetas."))
                            .font(.nutriSans(12)).foregroundStyle(palette.text3)
                    }
                    ForEach(Array(items.enumerated()), id: \.offset) { index, key in
                        if let nutrient = JournalNutrient(key, totals: [:], target: nil, hasFood: false, bands: [:]) {
                            HStack(spacing: 0) {
                                (Text(store.tr(nutrient.label)) + Text(" " + nutrient.unit)
                                    .font(.nutriSans(12)).foregroundColor(palette.text3))
                                    .font(.nutriSans(14)).lineLimit(1)
                                Spacer()
                                icon("chevron-up", "Subir") { move(index, to: index - 1) }.disabled(index == 0)
                                icon("chevron-down", "Bajar") { move(index, to: index + 1) }.disabled(index + 1 == items.count)
                                icon("x", "Quitar") { changeItems(items.filter { $0 != key }) }.disabled(items.count <= 1)
                            }
                            .draggable("summary/" + key)
                            .dropDestination(for: String.self) { values, _ in
                                guard let value = values.first, value.hasPrefix("summary/"),
                                      let j = items.firstIndex(of: String(value.dropFirst(8))) else { return false }
                                move(j, to: index)
                                return true
                            }
                        }
                    }
                    NutriSelect(value: "", select: { changeItems(items + [$0]) }, groups: nutrientGroups,
                                currentLabel: store.tr("Añadir nutriente…"))
                        .disabled(choices.isEmpty)
                }
                Rectangle().fill(palette.border).frame(height: 1)
                VStack(spacing: 0) {
                    toggle("Mostrar rangos", checked: config["showRanges"]?.bool == true) {
                        patch(["showRanges": .bool(config["showRanges"]?.bool != true)])
                    }
                    toggle("Aplicar a los 3 diseños", checked: all["sync"]?.bool == true) {
                        var values = all
                        let enabled = all["sync"]?.bool != true
                        values["sync"] = .bool(enabled)
                        if enabled {
                            for key in journalViews { values[key] = .object(config) }
                        }
                        save(values)
                    }
                }
            }.disabled(saving)
        }
    }

    private var nutrientGroups: [NutriSelectGroup] {
        let macros = Domain.macroKeys.filter { choices.contains($0) }
        let micros = Domain.micros.filter { choices.contains($0.key) }
        let categories = micros.reduce(into: [String]()) { if !$0.contains($1.category) { $0.append($1.category) } }
        let general = NutriSelectGroup(label: store.tr("Básicos"), options: macros.map { key in
            (key, store.tr(JournalNutrient(key, totals: [:], target: nil, hasFood: false, bands: [:])?.label ?? key))
        })
        return (macros.isEmpty ? [] : [general]) + categories.map { category in
            NutriSelectGroup(label: store.tr(category),
                             options: micros.filter { $0.category == category }.map { ($0.key, store.tr($0.label)) })
        }
    }

    private func caption(_ key: String) -> some View {
        Text(store.tr(key).uppercased()).font(.nutriSans(12)).tracking(0.3).foregroundStyle(palette.text3)
    }

    private func mode(_ id: String, label: String, example: String) -> some View {
        let active = config.text("mode") == id
        return Button { patch(["mode": .string(id)]) } label: {
            HStack {
                Text(store.tr(label)).foregroundStyle(active ? palette.text : palette.text2)
                Spacer()
                Text(example).font(.nutriMono(12)).foregroundStyle(palette.text3)
            }
            .font(.nutriSans(14)).padding(.horizontal, 12).frame(height: 44)
            .background(active ? palette.surface2 : Color.clear, in: RoundedRectangle(cornerRadius: 12))
            .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(active ? palette.accent : palette.border) }
            .contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
    }

    private func icon(_ symbol: String, _ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { NutriIcon(symbol, size: 16).frame(width: 44) }
            .buttonStyle(NutriButtonStyle(.quiet, height: 44, horizontal: 0))
            .accessibilityLabel(store.tr(label))
    }

    private func toggle(_ label: String, checked: Bool, action: @escaping () -> Void) -> some View {
        Toggle(isOn: Binding(get: { checked }, set: { _ in action() })) { Text(store.tr(label)).font(.nutriSans(14)).foregroundStyle(palette.text2) }
            .toggleStyle(.switch).tint(palette.accentDeep).frame(minHeight: 44)
    }

    private func move(_ from: Int, to: Int) {
        guard items.indices.contains(from), items.indices.contains(to), from != to else { return }
        var ordered = items
        let item = ordered.remove(at: from)
        ordered.insert(item, at: to)
        changeItems(ordered)
    }

    private func changeItems(_ values: [String]) { patch(["items": .array(values.map(JSONValue.string))]) }

    private func patch(_ values: Record) {
        var all = all
        let next = config.merging(values) { _, new in new }
        for key in all["sync"]?.bool == true ? journalViews : [activeView] { all[key] = .object(next) }
        save(all)
    }

    private func save(_ next: Record) {
        guard !saving else { return }
        saving = true
        Task {
            defer { saving = false }
            do { try await store.patchPrefs(["today_card": .object(next)]) }
            catch { store.report(error) }
        }
    }
}

private let journalViews = ["estado", "objetivos", "mini"]
private let journalViewNames = ["estado": "Estado actual", "objetivos": "Objetivos", "mini": "Mini"]
private let journalDefaultItems = ["kcal", "protein_g", "carbs_g", "fat_g", "sodio_mg", "potasio_mg"]
private let journalSectionMinHeight: CGFloat = 44
private let journalLabelsQuery = ["archived_at": "is.null", "order": "sort_order.asc,name.asc"]

extension Notification.Name {
    static let nutriLabelsChanged = Notification.Name("nutri.labelsChanged")
}

// floor(x * f + 0.5) mirrors JS Math.round (half up), unlike Domain.round (SQL half away from zero).
private func journalNumber(_ value: Double, digits: Int = 1) -> String {
    let factor = pow(10, Double(digits))
    let rounded = floor(value * factor + 0.5) / factor
    return rounded.formatted(.number.grouping(.never).precision(.fractionLength(0...digits)).locale(Locale(identifier: "en_US_POSIX")))
}

private func journalDragKey(_ type: String, id: String, day: String, owner: String?) -> String {
    "nutri/\(owner ?? "")/\(day)/\(type)/\(id)"
}

#if os(iOS)
// The scroll view receives the system drag lifecycle, including releases outside a drop target.
// Markers locate source cards without covering their edit, swipe or accessibility actions.
private struct EntryDragSource: UIViewRepresentable {
    var payload: String
    var setActive: (Bool) -> Void

    final class Marker: UIView {
        var payload = ""
        var setActive: ((Bool) -> Void)?
        var source: Source?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if let source {
                source.markers.remove(self)
                if source.markers.allObjects.isEmpty, let drag = source.interaction { drag.view?.removeInteraction(drag) }
                self.source = nil
            }
            guard window != nil else { return }
            var parent = superview
            while let view = parent {
                if let scroll = view as? UIScrollView {
                    let existing = scroll.interactions.compactMap { ($0 as? UIDragInteraction)?.delegate as? Source }.first
                    let source = existing ?? Source()
                    if existing == nil {
                        let drag = UIDragInteraction(delegate: source)
                        source.interaction = drag
                        drag.isEnabled = true
                        scroll.addInteraction(drag)
                    }
                    source.markers.add(self)
                    self.source = source
                    return
                }
                parent = view.superview
            }
        }
    }

    final class Source: NSObject, UIDragInteractionDelegate {
        weak var interaction: UIDragInteraction?
        let markers = NSHashTable<Marker>.weakObjects()

        func dragInteraction(_ interaction: UIDragInteraction, itemsForBeginning session: UIDragSession) -> [UIDragItem] {
            guard let marker = markers.allObjects.first(where: { $0.bounds.contains(session.location(in: $0)) }) else { return [] }
            let item = UIDragItem(itemProvider: NSItemProvider(object: marker.payload as NSString))
            item.localObject = marker
            return [item]
        }

        func dragInteraction(_ interaction: UIDragInteraction, sessionWillBegin session: UIDragSession) {
            (session.items.first?.localObject as? Marker)?.setActive?(true)
        }

        func dragInteraction(_ interaction: UIDragInteraction, session: UIDragSession, didEndWith operation: UIDropOperation) {
            (session.items.first?.localObject as? Marker)?.setActive?(false)
        }

        func dragInteraction(_ interaction: UIDragInteraction, previewForLifting item: UIDragItem,
                             session: UIDragSession) -> UITargetedDragPreview? {
            guard let marker = item.localObject as? Marker, let surface = interaction.view else { return nil }
            let rect = marker.convert(marker.bounds, to: surface)
            guard let snapshot = surface.resizableSnapshotView(from: rect, afterScreenUpdates: false, withCapInsets: .zero) else { return nil }
            let parameters = UIDragPreviewParameters()
            parameters.visiblePath = UIBezierPath(roundedRect: CGRect(origin: .zero, size: rect.size), cornerRadius: 16)
            return UITargetedDragPreview(view: snapshot, parameters: parameters,
                target: UIDragPreviewTarget(container: surface, center: CGPoint(x: rect.midX, y: rect.midY)))
        }
    }

    func makeUIView(context: Context) -> Marker {
        let marker = Marker()
        marker.isUserInteractionEnabled = false
        marker.isAccessibilityElement = false
        return marker
    }

    func updateUIView(_ marker: Marker, context: Context) {
        marker.payload = payload
        marker.setActive = setActive
    }
}
#endif

private struct SectionDraggable: ViewModifier {
    let id: String
    let day: String
    let owner: String?
    let enabled: Bool

    func body(content: Content) -> some View {
        if id.isEmpty || !enabled { content }
        else { content.draggable(journalDragKey("section", id: id, day: day, owner: owner)) }
    }
}

private struct JournalNutrient: Identifiable {
    let id: String
    let label: String
    let unit: String
    let decimals: Int
    let short: String
    let value: Double?
    let target: Double?
    let bounds: (min: Double?, max: Double?)
    let explicit: Record
    let implied: (min: Double?, max: Double?)
    let status: Domain.Adherence?
    let coverage: Domain.Coverage
    let coupled: Bool
    let hasFood: Bool
    let hasTarget: Bool

    init?(_ key: String, totals: Record, target row: Record?, hasFood: Bool, bands: Record) {
        let macro = Domain.macroKeys.contains(key)
        let micro = Domain.micros.first { $0.key == key }
        guard macro || micro != nil else { return nil }
        id = key
        label = ["kcal": "Kcal", "protein_g": "Prot", "carbs_g": "Carbs", "fat_g": "Grasa"][key] ?? micro?.label ?? key
        unit = micro?.unit ?? (key == "kcal" ? "kcal" : "g")
        decimals = unit == "g" ? 1 : 0
        short = ["kcal":"kcal", "protein_g":"P", "carbs_g":"C", "fat_g":"G", "sodio_mg":"Na", "potasio_mg":"K",
                 "magnesio_mg":"Mg", "calcio_mg":"Ca", "hierro_mg":"Fe", "zinc_mg":"Zn"][key] ?? label
        if !macro { coverage = Domain.coverage(totals, key) }
        else if !hasFood { coverage = .complete }
        else if totals.number(key) == nil { coverage = .unknown }
        else { coverage = totals.object("macros_complete")[key]?.bool == false ? .partial : .complete }
        value = coverage == .unknown ? nil : (Domain.value(totals, key) ?? 0)
        let point = row.flatMap { Domain.value($0, key) }
        target = point.flatMap { $0 > 0 ? $0 : nil }
        explicit = row?.object("bounds").object(key) ?? [:]
        implied = Domain.impliedBounds(key, target: row, bands: bands)
        let limits = Domain.bounds(key, target: row, bands: bands)
        bounds = limits
        coupled = (key == "carbs_g" || key == "fat_g") && row?.object("rules").object("transition").text("kind") == "coupled_band"
        self.hasFood = hasFood
        hasTarget = row != nil
        if let value, !coupled, coverage == .complete {
            status = Domain.classify(key, value: value, target: row, hasFood: hasFood, bands: bands)
        } else if let value, !coupled, hasFood, coverage == .partial,
                  (limits.max.map { value > $0 } == true || (key == "sodio_mg" && value < Domain.sodiumFloor)) {
            status = .danger
        } else { status = nil }
    }

    var hasExplicit: Bool { explicit.number("min") != nil || explicit.number("max") != nil }
    var lowSodium: Bool { id == "sodio_mg" && hasFood && value.map { $0 < Domain.sodiumFloor } == true }
    var highSodium: Bool { id == "sodio_mg" && hasFood && value.map { $0 > (bounds.max ?? Domain.sodiumCeiling) } == true }
    var partialAboveCeiling: Bool {
        coverage == .partial && hasFood && !coupled && value.map { observed in bounds.max.map { observed > $0 } == true } == true
    }
    var met: Bool { coverage == .complete && hasFood && !coupled && status == .ok }

    var goalBounds: (min: Double?, max: Double?) {
        guard hasTarget else { return (nil, nil) }
        return coupled ? (explicit.number("min"), explicit.number("max")) : hasExplicit ? bounds : implied
    }

    var scaleEnd: Double? {
        guard coverage == .complete, hasTarget else { return nil }
        return goalBounds.max ?? (coupled ? nil : target) ?? goalBounds.min
    }

    var deviation: (delta: Double, base: Double)? {
        guard !coupled, let value, coverage == .complete else { return nil }
        let limit: Double?
        if hasExplicit || id == "sodio_mg" {
            if let min = bounds.min, value < min { limit = min }
            else if let max = bounds.max, value > max { limit = max }
            else { limit = nil }
        } else { limit = target }
        guard let limit, limit > 0 else { return nil }
        return (value - limit, limit)
    }

    var pending: Bool {
        guard hasFood, !coupled, let status, status != .ok else { return false }
        if coverage == .partial { return status == .danger }
        guard let deviation else { return false }
        return abs(floor(deviation.delta + 0.5)) >= 1
    }

    var statusLabel: String? {
        guard hasFood else { return nil }
        if coverage == .unknown { return "Sin dato" }
        if coverage == .partial { return "Datos parciales" }
        if coupled { return "Según energía" }
        if met { return "En rango" }
        if let delta = deviation?.delta { return delta < 0 ? "Por debajo" : "Por encima" }
        return nil
    }

    @MainActor func amount(_ store: Store) -> String {
        value.map { journalNumber($0, digits: decimals) } ?? store.tr("Sin dato")
    }

    func color(_ p: NutriPalette) -> Color {
        if coverage != .complete { return status == .danger ? p.danger : p.text3 }
        if id == "potasio_mg", !hasExplicit, let value, let min = bounds.min, value < min { return p.text3 }
        if let status {
            switch status {
            case .ok: return p.ok
            case .warn: return p.warn
            case .danger: return p.danger
            }
        }
        return p.nutrient(id, fallback: id == "sodio_mg" ? p.text : p.warn)
    }

    func goalTone(forceDanger: Bool = true) -> JournalGoalTone {
        if forceDanger && status == .danger { return .danger }
        let b = goalBounds
        guard hasTarget && hasFood && coverage == .complete, let value, b.min != nil || b.max != nil else { return .neutral }
        if let max = b.max, value > max { return .danger }
        let min = b.min ?? 0
        if value < min { return .neutral }
        guard let ceiling = b.max, ceiling > min else { return .ok }
        let position = (value - min) / (ceiling - min)
        if position <= 0.5 { return .ok }
        if position <= 0.72 { return .towardNear((position - 0.5) / 0.22) }
        if position <= 0.9 { return .towardWarn((position - 0.72) / 0.18) }
        return .warn
    }

    func goalColor(_ p: NutriPalette, scheme: ColorScheme, forceDanger: Bool = true) -> Color {
        switch goalTone(forceDanger: forceDanger) {
        case .neutral: p.text3
        case .ok: p.ok
        case .towardNear(let mix): p.goalGradient(scheme: scheme, fromNear: false, fraction: mix)
        case .towardWarn(let mix): p.goalGradient(scheme: scheme, fromNear: true, fraction: mix)
        case .warn: p.warn
        case .danger: p.danger
        }
    }

}

private struct JournalSummary: View {
    enum Presentation { case full, fixed, live, phoneCompact }

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    @Environment(\.colorScheme) private var scheme
    let mode: String
    let totals: Record
    let target: Record?
    let hasFood: Bool
    @Binding var energy: String
    let desktop: Bool
    var presentation: Presentation = .full
    let customize: () -> Void
    let cycle: () -> Void

    private var config: Record { store.prefs.object("today_card").object(mode) }
    private var keys: [String] { config["items"]?.array?.compactMap(\.string) ?? journalDefaultItems }
    private var details: String { config["mode"]?.string ?? (mode == "estado" ? "meta" : "delta") }
    private var ranges: Bool { config["showRanges"]?.bool ?? false }
    private var nutrients: [JournalNutrient] {
        let selected = keys.compactMap(state)
        guard nutriPhoneLayout, presentation == .full, !keys.contains("sodio_mg"), let sodium = state("sodio_mg"),
              sodium.lowSodium || sodium.highSodium else { return selected }
        return selected + [sodium]
    }

    var body: some View {
        if presentation == .phoneCompact { compactPhoneSummary }
        else if presentation == .live { liveStrip }
        else if presentation == .fixed { miniGrid.padding(.horizontal, 16).padding(.vertical, 8) }
        else {
            VStack(alignment: .leading, spacing: 12) {
                summaryHeader
                if mode == "objetivos" { objectives }
                else if mode == "mini" { miniGrid }
                else { stateGrid }
                bandGuide
            }.padding(desktop ? 20 : 16).nutriCard()
        }
    }

    private var compactPhoneSummary: some View {
        let labels = ["kcal": "Energía", "protein_g": "Proteína", "carbs_g": "Carbohidratos", "fat_g": "Grasa"]
        let macroLayout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 6))
            : AnyLayout(HStackLayout(alignment: .top, spacing: 8))
        let minerals = ["sodio_mg", "potasio_mg"].compactMap(state)
        return Button(action: customize) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .top) {
                    if let energy = state("kcal") {
                        compactNutrient(energy, label: "Energía", prominent: true)
                    }
                    Spacer(minLength: 4)
                    Image(systemName: "chevron.forward")
                        .font(.caption.weight(.semibold)).foregroundStyle(palette.text3)
                        .accessibilityHidden(true)
                }
                macroLayout {
                    ForEach(Domain.macroKeys.dropFirst().compactMap(state)) { nutrient in
                        compactNutrient(nutrient, label: labels[nutrient.id] ?? nutrient.label)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                Rectangle().fill(palette.border).frame(height: 1)
                    .accessibilityHidden(true)
                macroLayout {
                    ForEach(minerals) { nutrient in
                        compactMineral(nutrient)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
            .multilineTextAlignment(.leading)
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .nutriCard(radius: 12)
        .accessibilityHint(store.tr("Ver resumen"))
        .accessibilityIdentifier("today.summary")
    }

    private func compactMineral(_ nutrient: JournalNutrient) -> some View {
        let bounds = nutrient.bounds
        let reference: String? = if let point = bounds.min, bounds.max == point {
            store.tr("Meta") + " " + journalNumber(point, digits: nutrient.decimals)
        } else if nutrient.id != "sodio_mg", !nutrient.hasExplicit, let target = nutrient.target {
            store.tr("Meta") + " " + journalNumber(target, digits: nutrient.decimals)
        } else if bounds.min != nil || bounds.max != nil {
            rangeText(bounds.min, bounds.max, digits: nutrient.decimals)
        } else { nil }
        let amount = nutrient.value.map { journalNumber($0, digits: nutrient.decimals) + " " + nutrient.unit }
        let alert: String? = if nutrient.lowSodium {
            nutrient.coverage == .complete ? "Sodio bajo" : "Sodio parcial bajo el piso operativo"
        } else if nutrient.highSodium { "Sodio alto" } else { nil }
        let color = alert != nil || nutrient.status == .danger ? palette.danger
            : nutrient.status == .warn ? palette.warn
            : amount == nil ? palette.text3 : palette.text
        return VStack(alignment: .leading, spacing: 1) {
            Text(store.tr(nutrient.label)).font(.caption).foregroundStyle(palette.text2)
            Text(amount ?? "—")
                .font(.footnote.weight(.semibold)).monospacedDigit()
                .foregroundStyle(color)
                .padding(.horizontal, alert == nil ? 0 : 4)
                .background {
                    if alert != nil { Capsule().fill(palette.danger.opacity(0.06)) }
                }
                .accessibilityLabel([amount ?? store.tr("Sin dato"), alert.map { store.tr($0) }]
                    .compactMap { $0 }.joined(separator: ", "))
            if let reference {
                Text(reference + " " + nutrient.unit).font(.caption2).monospacedDigit()
                    .foregroundStyle(palette.text2)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }

    private func compactNutrient(_ nutrient: JournalNutrient, label: String, prominent: Bool = false) -> some View {
        let amount = nutrient.amount(store)
        let comparison: String? = if nutrient.hasExplicit && nutrient.goalBounds.min != nutrient.goalBounds.max {
            rangeText(nutrient.goalBounds.min, nutrient.goalBounds.max, digits: nutrient.decimals)
        } else {
            nutrient.target.map { journalNumber($0, digits: nutrient.decimals) }
                ?? nutrient.goalBounds.min.map { journalNumber($0, digits: nutrient.decimals) }
        }
        return VStack(alignment: .leading, spacing: 1) {
            Text(store.tr(label)).font(.caption).foregroundStyle(palette.text2)
            Text(amount + " " + nutrient.unit).font(prominent ? .title3.weight(.semibold) : .subheadline.weight(.semibold))
                .monospacedDigit()
                .foregroundStyle(nutrient.color(palette))
            if nutrient.coverage == .partial {
                Text(store.tr("Datos parciales")).font(.caption2).foregroundStyle(palette.text2)
            }
            if nutrient.coupled && !nutrient.hasExplicit {
                Text(store.tr("Según energía")).font(.caption2).foregroundStyle(palette.text2)
            } else if let comparison {
                Text(store.tr("Meta") + " " + comparison + " " + nutrient.unit)
                    .font(.caption2).monospacedDigit().foregroundStyle(palette.text2)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }

    private func state(_ key: String) -> JournalNutrient? {
        JournalNutrient(key, totals: totals, target: target, hasFood: hasFood, bands: store.prefs.object("adherence_bands"))
    }

    private var summaryHeader: some View {
        HStack(spacing: 0) {
            Text(store.tr(journalViewNames[mode] ?? "Estado actual").uppercased())
                .font(.nutriSans(10)).tracking(0.25).foregroundStyle(palette.text3)
            Spacer()
            Button(action: customize) {
                NutriIcon("settings", size: 16).frame(width: 44, height: nutriTouchSize(24)).contentShape(Rectangle())
            }
                .buttonStyle(.plain).accessibilityLabel(store.tr("Personalizar resumen"))
            Button(action: cycle) {
                NutriIcon("arrow-left-right", size: 16).frame(width: nutriTouchSize(34), height: nutriTouchSize(24)).contentShape(Rectangle())
            }
                .buttonStyle(.plain).accessibilityLabel(store.tr("Ver") + " " + store.tr(journalViewNames[journalViews[(journalViews.firstIndex(of: mode)! + 1) % 3]]!))
        }
        .foregroundStyle(palette.text3)
    }

    private var stateGrid: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8, alignment: .top), count: 3), spacing: 8) {
            ForEach(nutrients) { s in
                VStack(spacing: 2) {
                    Text(s.amount(store)).font(.nutriMono(18)).foregroundStyle(s.color(palette)).lineLimit(1).minimumScaleFactor(0.7)
                        .frame(minHeight: 28)
                    Text(store.tr(s.label) + (s.id == "kcal" ? "" : " · " + s.unit))
                        .font(.nutriSans(12)).foregroundStyle(palette.text3).frame(minHeight: 16)
                    nutrientDetail(s, showRanges: ranges)
                }
                .multilineTextAlignment(.center).lineSpacing(2)
                .accessibilityElement(children: .combine)
                .accessibilityValue(accessibleStatus(s))
            }
        }
    }

    private var objectives: some View {
        VStack(alignment: .leading, spacing: 16) {
            if let hero = nutrients.first { heroRing(hero) }
            if nutrients.count > 1 {
                rule
                VStack(alignment: .leading, spacing: 12) {
                    ForEach(Array(nutrients.dropFirst().prefix(3))) { s in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(alignment: .firstTextBaseline) {
                                Text(store.tr(s.label)).font(.nutriSans(14)).foregroundStyle(palette.text3)
                                Spacer()
                                Text(s.amount(store) + " " + s.unit).font(.nutriMono(14))
                                    .foregroundStyle(s.goalColor(palette, scheme: scheme))
                            }
                            nutrientDetail(s, showRanges: false, hideCoupled: true)
                            rail(s, compact: false)
                        }
                        .accessibilityElement(children: .combine)
                        .accessibilityValue(accessibleStatus(s))
                    }
                }
            }
            if nutrients.count > 4 {
                rule
                let tiles = Array(nutrients.dropFirst(4))
                VStack(spacing: 8) {
                    ForEach(Array(stride(from: 0, to: tiles.count, by: 2)), id: \.self) { index in
                        JournalTileRow {
                            ForEach(Array(tiles[index..<min(index + 2, tiles.count)])) { s in
                                nutrientTile(s)
                            }
                        }
                    }
                }
            }
        }
    }

    private func nutrientTile(_ s: JournalNutrient) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(store.tr(s.label).uppercased()).font(.nutriSans(10)).tracking(0.25).foregroundStyle(palette.text3)
            (Text(s.amount(store)).font(.nutriMono(18)) + Text(" " + s.unit).font(.nutriMono(12)))
                .foregroundStyle(s.goalColor(palette, scheme: scheme)).lineLimit(1).minimumScaleFactor(0.75)
            nutrientDetail(s, showRanges: ranges, hideCoupled: true)
            rail(s, compact: true)
        }
        .padding(12).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(palette.surface2, in: RoundedRectangle(cornerRadius: 12, style: .circular))
        .accessibilityElement(children: .combine)
        .accessibilityValue(accessibleStatus(s))
    }

    private var rule: some View { Rectangle().fill(palette.border).frame(height: 1) }

    private var miniGrid: some View {
        let fixed = presentation == .fixed
        let states = nutrients
        let extraSodium = !keys.contains("sodio_mg") ? state("sodio_mg").flatMap { $0.pending ? $0 : nil } : nil
        let pending = states.filter(\.pending) + (extraSodium.map { [$0] } ?? [])
        let present = hasFood && target != nil
        let orderedPending = pending.filter { $0.id == "sodio_mg" } + pending.filter { $0.id != "sodio_mg" }
        let visible = fixed ? (pending.isEmpty ? present ? states : [] : orderedPending)
            : ranges || details == "meta" ? states + (extraSodium.map { [$0] } ?? [])
            : !pending.isEmpty ? pending : present ? states : []
        return Group {
            if visible.isEmpty {
                let label = !hasFood ? "Sin registros" : target == nil ? "Sin objetivos" :
                    target?.object("rules").object("transition").text("kind") == "coupled_band" ? "C/G según energía" : ""
                if !label.isEmpty { Text(store.tr(label)).font(.nutriSans(14)).foregroundStyle(palette.text2) }
            } else {
                NutriFlow(spacing: 16, lineSpacing: fixed ? 4 : 8) {
                    ForEach(fixed ? Array(visible.prefix(3)) : visible) { s in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(alignment: .firstTextBaseline, spacing: 4) {
                                Text(s.amount(store)).font(.nutriMono(fixed ? 12 : 14)).foregroundStyle(s.color(palette))
                                let label = store.tr(s.short)
                                let energy = s.coupled ? " · \(store.tr("Según energía"))" : ""
                                let unitSuffix = label == s.unit ? "" : " \(s.unit)"
                                let suffix = fixed ? energy : unitSuffix
                                Text(verbatim: "\(label)\(suffix)")
                                    .font(.nutriSans(fixed ? 12 : 11)).foregroundStyle(fixed ? palette.text2 : palette.text3)
                            }
                            if !fixed { nutrientDetail(s, showRanges: ranges) }
                        }
                        .accessibilityElement(children: .combine)
                        .accessibilityValue(accessibleStatus(s))
                    }
                    if fixed && visible.count > 3 {
                        Text("+\(visible.count - 3) · " + store.tr("Ver resumen")).font(.nutriSans(12)).foregroundStyle(palette.text2)
                    }
                }
            }
        }
    }

    private func accessibleStatus(_ s: JournalNutrient) -> String {
        if s.coverage == .partial {
            return store.tr("Datos parciales") + (s.partialAboveCeiling ? " · " + store.tr("sobre el techo") : "")
        }
        guard s.coverage == .complete, !s.coupled, let status = s.statusLabel else { return "" }
        return store.tr(status)
    }

    @ViewBuilder
    private func nutrientDetail(_ s: JournalNutrient, showRanges: Bool, hideCoupled: Bool = false) -> some View {
        if s.coverage == .partial {
            Text(accessibleStatus(s)).font(.nutriSans(12)).foregroundStyle(palette.text2)
        }
        if s.coupled && hasFood && !hideCoupled {
            Text(store.tr("Según energía")).font(.nutriSans(12)).foregroundStyle(palette.text2)
        }
        let difference = !s.met && hasFood && details != "meta" ? s.deviation : nil
        if let difference {
            let magnitude = details == "pct"
                ? "\(journalNumber(abs(floor(difference.delta / difference.base * 100 + 0.5)), digits: 0))%"
                : "\(journalNumber(abs(difference.delta), digits: s.decimals)) \(s.unit)"
            let sign = difference.delta < 0 ? "−" : "+"
            let sodium = s.lowSodium ? " \(store.tr("al piso"))" : s.highSodium ? " \(store.tr("sobre el techo"))" : ""
            Text(verbatim: "\(sign)\(magnitude)\(sodium)")
                .font(.nutriMono(12)).foregroundStyle(palette.text2)
        } else if s.coverage == .complete, !s.met, !s.lowSodium, !s.coupled, let target = s.target, !s.hasExplicit {
            Text(store.tr("meta") + " " + journalNumber(target, digits: s.decimals) + " " + s.unit)
                .font(.nutriSans(12)).foregroundStyle(palette.text2)
        }
        if showRanges && s.hasExplicit {
            let range = rangeText(s.explicit.number("min"), s.explicit.number("max"), digits: s.decimals)
            let energy = s.coupled && !hideCoupled ? " · \(store.tr("según energía"))" : ""
            Text(verbatim: "\(range) \(s.unit)\(energy)")
                .font(.nutriSans(12)).foregroundStyle(palette.text3)
        }
    }

    private func boundProgress(_ value: Double?, _ end: Double) -> CGFloat {
        min(1, max(0, (value ?? 0) / end))
    }

    @ViewBuilder
    private func rail(_ s: JournalNutrient, compact: Bool) -> some View {
        if let end = s.scaleEnd, end > 0 {
            let floorMark = s.goalBounds.min.flatMap { $0 < end ? boundProgress($0, end) : nil }
            let t = s.coupled ? nil : s.target
            let targetMark = t.flatMap { $0 < end ? boundProgress($0, end) : nil }
            let current = boundProgress(s.value, end)
            let tone = s.goalColor(palette, scheme: scheme, forceDanger: false)
            VStack(alignment: .leading, spacing: 4) {
                GeometryReader { geometry in
                    let w = geometry.size.width
                    Capsule().fill(tone.opacity(0.16))
                    Capsule().fill(tone).frame(width: w * current)
                    if current < 1 { Circle().fill(tone).frame(width: 12, height: 12).position(x: w * current, y: 4) }
                    if let floorMark {
                        Capsule().fill(tone.opacity(0.55)).frame(width: w * (1 - floorMark), height: 2)
                            .offset(x: w * floorMark, y: -6)
                        if targetMark == nil || t != s.goalBounds.min {
                            Capsule().fill(palette.text).frame(width: 2, height: 6).position(x: w * floorMark, y: -5)
                        }
                    }
                    if let targetMark {
                        Rectangle().fill(palette.surface).overlay { Rectangle().strokeBorder(tone) }
                            .frame(width: 6, height: 6).rotationEffect(.degrees(45)).position(x: w * targetMark, y: -5)
                    }
                }
                .frame(height: 8)
                .padding(.top, floorMark == nil && targetMark == nil ? 6 : compact ? 18 : 15)
                if ranges && !compact {
                    HStack {
                        if let min = s.goalBounds.min { Text(store.tr("Mín.") + " " + journalNumber(min, digits: s.decimals) + " " + s.unit) }
                        Spacer(minLength: 4)
                        if let max = s.goalBounds.max { Text(journalNumber(max, digits: s.decimals) + " " + s.unit) }
                    }.font(.nutriMono(10)).foregroundStyle(palette.text3)
                }
            }.accessibilityElement(children: .combine)
        }
    }

    private func heroRing(_ s: JournalNutrient) -> some View {
        let tone = s.goalColor(palette, scheme: scheme)
        let end = s.scaleEnd
        let progress = end.flatMap { $0 > 0 ? boundProgress(s.value, $0) : nil }
        let bound = s.goalBounds
        let start = end.flatMap { e in bound.min.flatMap { $0 < e ? boundProgress($0, e) : nil } }
        let point = end.flatMap { e in s.target.flatMap { !s.coupled && $0 < e ? boundProgress($0, e) : nil } }
        return HStack(spacing: 16) {
            ZStack {
                Canvas { context, _ in
                    let center = CGPoint(x: 52, y: 52)
                    let outer: CGFloat = 45.07
                    let inner: CGFloat = 35.53
                    func at(_ fraction: CGFloat, radius: CGFloat) -> CGPoint {
                        CGPoint(x: 52 + radius * sin(2 * .pi * fraction), y: 52 - radius * cos(2 * .pi * fraction))
                    }
                    func ring(_ from: CGFloat, _ to: CGFloat, radius: CGFloat, width: CGFloat, color: Color, round: Bool) {
                        if to >= 1 && from == 0 {
                            context.stroke(Path(ellipseIn: CGRect(x: 52-radius,y: 52-radius,width:radius*2,height:radius*2)),
                                           with: .color(color), lineWidth: width)
                        } else if to > from {
                            var arc = Path()
                            arc.addArc(center: center, radius: radius,
                                       startAngle: .degrees(360 * from - 90), endAngle: .degrees(360 * to - 90),
                                       clockwise: false)
                            context.stroke(arc, with: .color(color), style: StrokeStyle(lineWidth: width, lineCap: round ? .round : .butt))
                        }
                    }
                    ring(0, 1, radius: outer, width: 9.53, color: palette.surface2, round: false)
                    if let progress {
                        ring(0, progress, radius: outer, width: 9.53, color: tone, round: true)
                        if progress < 1 {
                            let p = at(progress, radius: outer)
                            context.fill(Path(ellipseIn: CGRect(x: p.x-5.2, y: p.y-5.2, width: 10.4, height: 10.4)), with: .color(tone))
                        }
                    }
                    if let start {
                        if bound.max != nil { ring(start, 1, radius: inner, width: 4.77, color: tone.opacity(0.9), round: false) }
                        if point != start {
                            var line = Path()
                            line.move(to: at(start, radius: 51.13))
                            line.addLine(to: at(start, radius: 35.1))
                            context.stroke(line, with: .color(palette.text), style: StrokeStyle(lineWidth: 1.73, lineCap: .round))
                        }
                    }
                    if let point {
                        let p = at(point, radius: bound.max != nil && bound.min != nil ? inner : outer)
                        let diamond = Path { path in
                            path.move(to: CGPoint(x: p.x, y: p.y - 3.7))
                            path.addLines([CGPoint(x: p.x + 3.7, y: p.y), CGPoint(x: p.x, y: p.y + 3.7), CGPoint(x: p.x-3.7, y: p.y)])
                            path.closeSubpath()
                        }
                        context.fill(diamond, with: .color(palette.surface))
                        context.stroke(diamond, with: .color(tone), lineWidth: 1.3)
                    }
                }.accessibilityHidden(true)
                VStack(spacing: 2) {
                    Text(s.amount(store)).font(.nutriMono(24)).lineLimit(1).minimumScaleFactor(0.5)
                    Text(s.unit).font(.nutriSans(10)).foregroundStyle(palette.text3)
                }.padding(.horizontal, 15)
            }
            .frame(width: 104, height: 104)
            VStack(alignment: .leading, spacing: 2) {
                Text(store.tr(s.label)).font(.nutriSans(12)).foregroundStyle(palette.text3)
                nutrientDetail(s, showRanges: ranges, hideCoupled: true)
                if s.coverage == .complete, let label = s.statusLabel, !s.coupled, s.status != nil {
                    Text(store.tr(label)).font(.nutriSans(10)).foregroundStyle(palette.text2)
                        .padding(.horizontal, 8).padding(.vertical, 2).background(tone.opacity(0.15), in: Capsule())
                }
                if s.target == nil, !s.hasExplicit {
                    Text(store.tr("sin meta de") + " " + store.tr(s.label).lowercased()).font(.nutriSans(12)).foregroundStyle(palette.text3)
                }
            }
        }
    }

    private var liveStrip: some View {
        let sodium = state("sodio_mg")
        let critical = sodium.flatMap { $0.lowSodium && !keys.contains("sodio_mg") ? [$0] : nil } ?? []
        let items = nutrients + critical
        let states = items.filter { $0.coupled || $0.bounds.min != nil || $0.bounds.max != nil }
        return VStack(alignment: .leading, spacing: 8) {
            Text((store.tr("Hoy") + " · " + store.tr("Diferencia en vivo")).uppercased())
                .font(.nutriSans(11)).tracking(0.25).foregroundStyle(palette.text3)
            if !hasFood || target == nil || states.isEmpty {
                Text(store.tr(hasFood ? "Sin objetivos" : "Sin registros")).font(.nutriSans(14)).foregroundStyle(palette.text2)
            } else {
                LazyVGrid(columns: [.init(.flexible(), spacing: 0), .init(.flexible(), spacing: 0)], spacing: 0) {
                    ForEach(Array(states.enumerated()), id: \.element.id) { index, s in
                        VStack(alignment: .leading, spacing: 4) {
                            let label = ["kcal":"Energía","protein_g":"Proteína","carbs_g":"Carbohidratos","fat_g":"Grasa"][s.id] ?? s.label
                            Text(store.tr(label)).font(.nutriSans(12)).foregroundStyle(palette.text3)
                            Text(liveValue(s)).font(s.coupled ? .nutriSans(14) : .nutriMono(18))
                                .foregroundStyle(s.color(palette)).lineLimit(1).minimumScaleFactor(0.65)
                            if !s.coupled, s.coverage == .partial, s.value != nil {
                                Text(store.tr("Parcial")).font(.nutriSans(12)).foregroundStyle(palette.text3)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.vertical, 10).padding(.horizontal, 12)
                        .overlay(alignment: .leading) { if index % 2 == 1 { Rectangle().fill(palette.border).frame(width: 1) } }
                        .overlay(alignment: .top) { if index > 1 { rule } }
                    }
                }.padding(.vertical, 4).background(palette.surface2, in: RoundedRectangle(cornerRadius: 12))
            }
        }
    }

    private func liveValue(_ s: JournalNutrient) -> String {
        if s.coupled { return store.tr("Según energía") }
        guard let value = s.value else { return store.tr("Sin dato") }
        if s.coverage == .partial { return "\(s.amount(store)) \(s.unit)" }
        let delta: Double
        if let minimum = s.bounds.min, value < minimum {
            delta = value - minimum
        } else if let maximum = s.bounds.max, value > maximum {
            delta = value - maximum
        } else {
            delta = 0
        }
        let sign = delta > 0 ? "+" : ""
        return "\(sign)\(journalNumber(delta, digits: s.decimals)) \(s.unit)"
    }

    @ViewBuilder
    private var bandGuide: some View {
        if let target, target.object("rules").object("transition").text("kind") == "coupled_band",
           let min = target.object("bounds").object("kcal").number("min"), let max = target.object("bounds").object("kcal").number("max") {
            rule
            DisclosureGroup(store.tr("Ver relación")) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(store.tr("Carbohidratos y grasa cambian juntos con la energía que elijas."))
                    let range = journalNumber(min, digits: 0) + "–" + journalNumber(max, digits: 0)
                    Text(store.tr("Consulta macros para tu energía elegida") + " (" + range + " kcal)")
                    TextField(store.tr("Consulta macros para tu energía elegida"), text: $energy, prompt: Text(range))
                        .nutriDecimalKeyboard()
                        .font(.nutriMono(14)).nutriInput()
                    if let n = decimal(energy), let result = Domain.coupledBand(target, energy: n) {
                        let protein = numberText(result.number("protein_g"), digits: 1)
                        let carbs = numberText(result.number("carbs_g"), digits: 1)
                        let fat = numberText(result.number("fat_g"), digits: 1)
                        Text(verbatim: "P \(protein) g · C \(carbs) g · G \(fat) g")
                    } else if !energy.isEmpty { Text(store.tr("Elige una energía dentro de la banda.")) }
                    Text(store.tr("Consulta orientativa; no registra ingesta ni cambia tu plan.")).foregroundStyle(palette.text3)
                }.padding(.top, 8)
            }.font(.nutriSans(12)).foregroundStyle(palette.text2).padding(.vertical, 4)
        }
    }

    private func rangeText(_ min: Double?, _ max: Double?, digits: Int) -> String {
        if let min, let max { return journalNumber(min, digits: digits) + "–" + journalNumber(max, digits: digits) }
        if let min { return store.tr("Mín.") + " " + journalNumber(min, digits: digits) }
        if let max { return store.tr("Máx.") + " " + journalNumber(max, digits: digits) }
        return ""
    }
}

private struct WaterGlass: View {
    @Environment(\.nutriPalette) private var palette
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let fraction: Double
    let full: Bool
    let next: Bool
    let animating: Bool
    @State private var waveStart: Date?

    var body: some View {
        NutriIcon("glass-water", size: 22)
            .foregroundStyle(full ? palette.carbs : palette.text3)
            .frame(width: 44, height: 44)
            .background(alignment: .bottom) {
                LinearGradient(colors: [palette.carbs.opacity(0.2), palette.carbs.opacity(0.4)], startPoint: .top, endPoint: .bottom)
                    .overlay(alignment: .top) {
                        if let start = waveStart {
                            TimelineView(.animation(minimumInterval: 1.0 / 60)) { context in
                                let seconds = min(0.5, max(0, context.date.timeIntervalSince(start)))
                                RoundedRectangle(cornerRadius: 37)
                                    .fill(palette.carbs.opacity(0.28))
                                    .frame(width: 88, height: 88)
                                    .rotationEffect(.degrees(1440 * seconds))
                                    .opacity(min(1, (0.5 - seconds) / 0.15))
                                    .position(x: 22, y: 36)
                            }
                        }
                    }
                    .overlay {
                        LinearGradient(colors: [.white.opacity(0.2), .clear], startPoint: .leading, endPoint: .center)
                    }
                    .frame(height: max(0, 44 * 0.68 * fraction))
                    .animation(reduceMotion || !animating ? nil : .timingCurve(0.2, 0.7, 0.3, 1, duration: 0.5), value: fraction)
            }
            .background(full ? palette.surface2 : Color.clear)
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(palette.border) }
            .overlay(alignment: .topTrailing) {
                if next { NutriIcon("plus", size: 11).foregroundStyle(palette.text2).padding(4) }
            }
            .contentShape(RoundedRectangle(cornerRadius: 12))
            .task(id: fraction) {
                guard !reduceMotion, animating else { waveStart = nil; return }
                waveStart = .now
                do {
                    try await Task.sleep(for: .milliseconds(500))
                    waveStart = nil
                } catch { }
            }
    }
}

private struct WaterSettingsView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let close: () -> Void
    @State private var amount = ""
    @State private var displayedAmount = ""
    @State private var imperial = false
    @State private var saving = false

    var body: some View {
        JournalSheet(store.tr("Ajustes de agua"), close: close) {
            VStack(alignment: .leading, spacing: 16) {
                let label = store.tr(imperial ? "Tamaño de vaso (fl oz)" : "Tamaño de vaso (ml)")
                VStack(alignment: .leading, spacing: 4) {
                    Text(label).font(.nutriSans(14)).foregroundStyle(palette.text2)
                    TextField(label, text: $amount, prompt: Text("")).font(.nutriMono(16)).nutriInput()
                        .nutriDecimalKeyboard()
                        .accessibilityIdentifier("today.waterSize")
                }
                Button(action: save) { Text(store.tr("Guardar")).frame(maxWidth: .infinity) }
                    .buttonStyle(NutriButtonStyle(.primary)).disabled(saving || decimal(amount).map { $0 < 1 } != false)
                    .accessibilityIdentifier("today.waterSave")
            }.onSubmit(save)
        }
            .task {
                let ml = store.prefs.number("water_glass_ml") ?? 1000
                imperial = store.units == "us"
                displayedAmount = journalNumber(imperial ? ml / Domain.mlPerFluidOunce : ml)
                amount = displayedAmount
            }
    }

    private func save() {
        guard !saving, let number = decimal(amount), number >= 1 else { return }
        if number == decimal(displayedAmount) { close(); return }
        saving = true
        Task {
            defer { saving = false }
            do {
                try await store.patchPrefs(["water_glass_ml": .number(number * (imperial ? Domain.mlPerFluidOunce : 1))])
                close()
            } catch { store.report(error) }
        }
    }
}

private struct EntryImportView: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let close: () -> Void
    let reload: () async -> Void
    @State private var text = ""
    @State private var catalog: [Record] = []
    @State private var labels: [Record] = []
    @State private var loading = true
    @State private var targeted = false
    @State private var importingFile = false
    @State private var saving = false
    @State private var error = ""

    private struct Preview {
        let display: String
        let warnings: [String]
        let payload: Record?
    }

    private var preview: [Preview] {
        guard let rows = try? CSV.parse(text) else { return [] }
        let indexed = catalog.map { (CSV.normalize($0.text("name")), $0) }.filter { !$0.0.isEmpty }
        return rows.map { row in
            let name = row["food"].flatMap { $0.isEmpty ? nil : $0 } ?? row["name"] ?? ""
            let food = Self.matchFood(name, in: indexed)
            let rawLabel = row["meal"].flatMap { $0.isEmpty ? nil : $0 } ?? row["group"] ?? ""
            let label = labels.first { CSV.normalize($0.text("name")) == CSV.normalize(rawLabel) }
            let rawDay = row["day"].flatMap { $0.isEmpty ? nil : $0 } ?? row["date"] ?? ""
            let day = Day.date(rawDay) == nil ? nil : rawDay
            let grams = decimal(row["grams"].flatMap { $0.isEmpty ? nil : $0 } ?? row["amount"] ?? "") ?? 0
            var warnings: [String] = []
            if food == nil { warnings.append("sin alimento") }
            if grams <= 0 { warnings.append("gramos") }
            if day == nil { warnings.append("fecha") }
            let display = [rawDay, label?.text("name") ?? rawLabel, name].map { $0.isEmpty ? "—" : $0 }
                .joined(separator: " · ") + " · " + journalNumber(grams) + " g"
            let payload: Record?
            if let day, let id = food?["id"], grams > 0 {
                payload = ["day": .string(day), "grams": .number(grams), "food_id": id, "meal_label_id": label?["id"] ?? .null]
            } else { payload = nil }
            return Preview(display: display, warnings: warnings, payload: payload)
        }
    }

    var body: some View {
        let rows = preview
        let importable = rows.compactMap(\.payload)
        let warnings = rows.filter { !$0.warnings.isEmpty }.count
        NutriSheet(store.tr("Importar registros"), close: close, showsFooter: false) {
            VStack(alignment: .leading, spacing: 12) {
                Text(store.tr("Pega o sube un CSV: una fila por registro. Columnas: day (AAAA-MM-DD), meal, food, grams. El alimento se empareja por nombre con tu catálogo."))
                    .font(.nutriSans(14)).foregroundStyle(palette.text2)
                Button {
                    importingFile = true
                } label: {
                    HStack(spacing: 6) { NutriIcon("upload", size: 15); Text(store.tr("Subir archivo")) }
                }.buttonStyle(NutriButtonStyle(.secondary, height: 36))
                ZStack(alignment: .topLeading) {
                    if text.isEmpty {
                        Text(targeted ? store.tr("Suelta el CSV aquí") : "day,meal,food,grams\n2026-07-07,Desayuno,Avena,60")
                            .foregroundStyle(palette.text3).padding(12).allowsHitTesting(false)
                    }
                    TextEditor(text: $text).scrollContentBackground(.hidden)
                        .padding(7)
                        .accessibilityLabel(store.tr("Importar registros"))
                }
                .font(.nutriMono(14)).frame(height: 122)
                .nutriCard(radius: 12, fill: palette.surface2)
                .overlay { if targeted { RoundedRectangle(cornerRadius: 12).strokeBorder(palette.accentDeep, lineWidth: 2) } }
                if loading {
                    ProgressView().controlSize(.small)
                } else if !rows.isEmpty {
                    Text(store.tr("%n filas · %v se importarán")
                        .replacingOccurrences(of: "%n", with: String(rows.count))
                        .replacingOccurrences(of: "%v", with: String(importable.count))
                         + (warnings > 0 ? " · " + store.tr("%w con ⚠").replacingOccurrences(of: "%w", with: String(warnings)) : ""))
                        .font(.nutriSans(12)).foregroundStyle(palette.text3)
                    ScrollView {
                        LazyVStack(spacing: 4) {
                            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                                HStack(spacing: 8) {
                                    Text(row.display).lineLimit(1).font(.nutriSans(14))
                                    Spacer(minLength: 0)
                                    if !row.warnings.isEmpty {
                                        NutriIcon("triangle-alert", size: 13).foregroundStyle(palette.warn)
                                        Text(row.warnings.map(store.tr).joined(separator: ", "))
                                            .font(.nutriSans(12)).foregroundStyle(palette.warn)
                                    }
                                }
                                .padding(.horizontal, 10).padding(.vertical, 6)
                                .nutriCard(radius: 8, fill: .clear).opacity(row.payload == nil ? 0.6 : 1)
                            }
                        }
                    }.frame(height: min(CGFloat(rows.count) * 34, 200))
                }
                if !error.isEmpty { Text(error).font(.nutriSans(14)).foregroundStyle(palette.danger) }
                Button { save(importable) } label: {
                    Text(store.tr("Importar %n").replacingOccurrences(of: "%n", with: String(importable.count)))
                        .frame(maxWidth: .infinity)
                }.buttonStyle(NutriButtonStyle(.primary)).disabled(loading || saving || importable.isEmpty)
                Button(action: close) { Text(store.tr("Cancelar")).frame(maxWidth: .infinity) }
                    .buttonStyle(NutriButtonStyle(.secondary)).disabled(saving)
            }
        } footer: { EmptyView() }
        .nutriFilePicker(isPresented: $importingFile, types: [.commaSeparatedText, .plainText]) { result in
            do { if let file = try result.get().first { read(file) } }
            catch { self.error = error.localizedDescription }
        }
        .dropDestination(for: URL.self, action: { files, _ in
            guard let file = files.first, file.isFileURL else { return false }
            read(file)
            return true
        }, isTargeted: { targeted = $0 })
        .onChange(of: text) { _, value in
            do { _ = try CSV.parse(value); error = "" }
            catch { self.error = error.localizedDescription }
        }
        .task {
            defer { loading = false }
            do {
                async let foods = store.catalog()
                async let mealLabels = store.read("meal_labels", journalLabelsQuery)
                let (loadedFoods, loadedLabels) = try await (foods, mealLabels)
                catalog = loadedFoods
                labels = loadedLabels
            }
            catch { self.error = error.localizedDescription }
        }
    }

    nonisolated static func matchFood(_ name: String, in indexed: [(String, Record)]) -> Record? {
        let key = CSV.normalize(name)
        guard !key.isEmpty else { return nil }
        let exact = indexed.filter { $0.0 == key }
        if !exact.isEmpty { return exact.count == 1 ? exact.first?.1 : nil }
        let prefix = indexed.filter { $0.0.hasPrefix(key) || key.hasPrefix($0.0) }
        if prefix.count == 1 { return prefix.first?.1 }
        let contained = indexed.filter { $0.0.contains(key) || key.contains($0.0) }
        return contained.count == 1 ? contained.first?.1 : nil
    }

    private func read(_ file: URL) {
        do {
            guard ["csv", "txt"].contains(file.pathExtension.lowercased()),
                  let contents = String(data: try secureFileData(file), encoding: .utf8) else {
                throw NutriError("El CSV debe estar en UTF-8.")
            }
            text = contents
        } catch { self.error = error.localizedDescription }
    }

    private func save(_ rows: [Record]) {
        guard !saving, !rows.isEmpty else { return }
        saving = true
        Task {
            defer { saving = false }
            do {
                _ = try await store.insert("entries", rows)
                close()
                store.toast(store.tr("%n registros importados.").replacingOccurrences(of: "%n", with: String(rows.count)))
                await reload()
            } catch { self.error = error.localizedDescription }
        }
    }
}

private struct JournalUndoInline: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette

    var body: some View {
        HStack(spacing: 8) {
            Text(store.undoTitle ?? "").font(.nutriSans(14))
            Spacer()
            Button(store.tr("Deshacer"), action: store.performUndo)
                .buttonStyle(NutriButtonStyle(.quiet))
        }
        .padding(.horizontal, 8).nutriCard(radius: 12, fill: palette.surface3)
        .accessibilityAddTraits(.updatesFrequently)
    }
}

private struct JournalSuggestions {
    private(set) var local: [JournalChoice]?
    private(set) var choices: [JournalChoice] = []
    private(set) var activeID: String?
    private var pageEnd = 0
    private static let pageSize = 16
    var hasHidden: Bool { pageEnd < (local?.count ?? 0) }

    mutating func seed(_ hits: [JournalChoice]) {
        guard local == nil else { return }
        local = hits
        showMore()
    }

    mutating func showMore() {
        guard let local else { return }
        let next = min(local.count, pageEnd + Self.pageSize)
        choices += local[pageEnd..<next]
        pageEnd = next
    }

    mutating func append(_ hits: [JournalChoice]) {
        if !hits.isEmpty { seed([]) }
        var seen = Set(((local ?? []) + choices).map(\.id))
        choices += hits.filter { seen.insert($0.id).inserted }.prefix(Self.pageSize)
    }

    mutating func highlight(_ delta: Int) -> Bool {
        let rows = choices
        guard !rows.isEmpty else { return false }
        let index = rows.firstIndex { $0.id == activeID } ?? -1
        activeID = rows[min(rows.count - 1, max(0, index + delta))].id
        return true
    }
}

private func journalEntryGrams(_ value: Double, unit: String, density: Double?) -> Double? {
    guard let raw = Domain.grams(value, unit: unit, density: density), raw.isFinite else { return nil }
    let grams = unit == "g" ? raw : Domain.round(raw, 1)
    return grams > 0 && grams.isFinite ? grams : nil
}

private func journalEntryContribution(meta: Record, grams: Double, existing: Record?) -> Record {
    if meta.isEmpty, let existing, existing.number("grams") == grams {
        return existing.filter { Domain.macroKeys.contains($0.key) || ["micros", "micros_complete"].contains($0.key) }
    }
    return Domain.scaled(meta, grams: grams)
}

private func journalTotals(_ rows: [Record], foodRows: [Record]) -> Record {
    var result = Domain.totals(rows)
    var complete: Record = [:]
    for key in Domain.macroKeys {
        let values = foodRows.compactMap { $0.number(key) }
        result[key] = values.isEmpty ? .null : .number(values.reduce(0, +))
        complete[key] = .bool(values.count == foodRows.count)
    }
    result["macros_complete"] = .object(complete)
    return result
}

#if os(macOS)
private struct JournalKeys: NSViewRepresentable {
    enum Command { case previous, next, search, escape }

    let handle: (Command) -> Bool

    @MainActor
    final class Listener: NSView {
        var handle: ((Command) -> Bool)?
        var monitor: Any?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            stop()
            guard window != nil else { return }
            monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
                guard let self, let window = self.window, event.window === window else { return event }
                if event.keyCode == 53 { return self.handle?(.escape) == true ? nil : event }
                guard !(window.firstResponder is NSTextView),
                      event.modifierFlags.intersection([.command, .control, .option, .shift]).isEmpty else { return event }
                let command: Command
                switch (event.keyCode, event.charactersIgnoringModifiers) {
                case (123, _): command = .previous
                case (124, _): command = .next
                case (_, "/"): command = .search
                default: return event
                }
                return self.handle?(command) == true ? nil : event
            }
        }

        func stop() {
            if let monitor { NSEvent.removeMonitor(monitor) }
            monitor = nil
        }
    }

    func makeNSView(context: Context) -> Listener { Listener() }
    func updateNSView(_ view: Listener, context: Context) { view.handle = handle }
    static func dismantleNSView(_ view: Listener, coordinator: ()) { view.stop() }
}

#endif

private enum JournalQuantityDimension {
    case mass, volume
}

private func journalQuantity(_ value: Double, dimension: JournalQuantityDimension, us: Bool) -> String {
    let metric = dimension == .mass ? "g" : "ml"
    guard us else { return journalNumber(value) + " " + metric }
    let converted = value / (dimension == .mass ? Domain.gramsPerOunce : Domain.mlPerFluidOunce)
    return journalNumber(converted, digits: converted < 1 ? 2 : 1) + (dimension == .mass ? " oz" : " fl oz")
}

private func journalFoods(_ rows: [Record], waterID: String) -> [Record] {
    rows.filter { !Domain.waterEntry($0, waterID: waterID) }
}

/// Day-keyed counterpart to rankFrequent in src/lib/frequent.js.
private func journalFrequent(_ rows: [Record], date: Date, label: String, waterID: String,
                             currentRows: [Record], dayReady: Bool, limit: Int = 8) -> [Record] {
    struct Item {
        let row: Record
        var score = 0.0
        var latest = ""
        var amounts: [Double] = []
    }
    func key(_ row: Record) -> String {
        let id = row.text("food_id")
        return id.isEmpty ? "recipe:" + row.text("recipe_id") : "food:" + id
    }
    func inLabel(_ row: Record) -> Bool { label.isEmpty || row.text("meal_label_id") == label }

    let day = Day.key(date)
    let days = Dictionary(uniqueKeysWithValues: (0...30).map { (Day.key(Day.add(date, -$0)), $0) })
    let current = currentRows.filter { $0.text("day") == day }
    let currentIDs = Set(current.map { $0.text("id") })
    let history = rows.filter {
        days[$0.text("day")] != nil && !(dayReady && $0.text("day") == day) && !currentIDs.contains($0.text("id"))
    }
    let candidates = history + current
    let repeats = Set(candidates.filter { $0.text("day") == day && inLabel($0) }.map(key))
    var ranking: [String: Item] = [:]
    for row in journalFoods(candidates, waterID: waterID) where inLabel(row) {
        let itemKey = key(row)
        guard !itemKey.hasSuffix(":"), let age = days[row.text("day")] else { continue }
        ranking[itemKey, default: Item(row: row)].score += pow(2, -Double(age) / 7)
        if ranking[itemKey]?.latest ?? "" < row.text("day") { ranking[itemKey]?.latest = row.text("day") }
        if let grams = row.number("grams") { ranking[itemKey]?.amounts.append(grams) }
    }
    for item in repeats where ranking[item] != nil { ranking[item]?.score *= 0.25 }
    return ranking.sorted { a, b in
        if a.value.score != b.value.score { return a.value.score > b.value.score }
        if a.value.latest != b.value.latest { return a.value.latest > b.value.latest }
        return a.key < b.key
    }.prefix(limit).map { _, item in
        let counts = Dictionary(grouping: item.amounts, by: { $0 }).mapValues(\.count)
        var row = item.row
        row["_frequency"] = .number(item.score)
        var best = 0
        for grams in item.amounts {
            guard let weight = counts[grams], weight > best else { continue }
            best = weight
            row["grams"] = .number(grams)
        }
        return row
    }
}

private enum JournalGoalTone: Equatable {
    case neutral, ok, towardNear(Double), towardWarn(Double), warn, danger
}

#if DEBUG
func checkJournalCatalog() async throws {
    func check(_ result: @autoclosure () -> Bool, _ name: String) throws {
        guard result() else { throw NutriError("Catálogo de Hoy · " + name) }
    }

    let owner = UUID().uuidString
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(owner, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let key = "today.catalog.v1"
    let cache = try AccountCache(root: directory, owner: owner, retainedKeys: [key])
    let other = try AccountCache(root: directory, owner: UUID().uuidString, retainedKeys: [key])
    let food: Record = ["id": .string("banana"), "name": .string("Plátano"), "brand": .string("México"), "kcal": .number(200)]
    let prefix: Record = ["id": .string("bread"), "name": .string("Pan de plátano"), "kcal": .number(215), "_frequency": .number(10)]
    let recipe: Record = ["id": .string("banana"), "name": .string("Plátano"), "portions": .array([
        .object(["name": .string("Taza"), "grams": .number(150)])
    ])]
    let recipeNutrients: Record = ["recipe_id": .string("banana"), "kcal": .number(200), "protein_g": .number(12),
                                    "micros": .object(["sodio_mg": .number(12), "potasio_mg": .number(0)]),
                                    "micros_complete": .object(["potasio_mg": .bool(true)])]
    let partial = JournalCatalog(foods: [food, prefix], recipes: [recipe])
    try check(!partial.isComplete && partial.recipeMeta("banana") == nil && partial.search("plátano mexico", frequent: [], water: "").first?.id == "f:banana",
              "first fill can find food while recipe data is pending")
    let full = JournalCatalog(foods: [food, prefix], recipes: [recipe], nutrients: [recipeNutrients])
    try cache.write(key, [full.snapshot])
    let restored = JournalCatalog(snapshot: cache.read(key)?.first ?? [:])
    try check(restored.isComplete && other.read(key) == nil, "account-specific completed catalog survives reopening")
    let usage = [JournalChoice(prefix), JournalChoice(recipe.merging(["_frequency": .number(4)]) { _, score in score }, isRecipe: true)]
    let exact = restored.search(" PLATÁNO ", frequent: usage, water: "").map(\.id)
    try check(exact == ["r:banana", "f:banana", "f:bread"], "normalized exact match before frequency, stable recipe and food IDs")
    try check(restored.search("MÉXICO", frequent: [], water: "banana").isEmpty, "configured water excluded")
    try check(restored.item("r:banana")?.row.array("portions").first?.object?.number("grams") == 150,
              "offline recipe portions")
    let scaled = journalEntryContribution(meta: restored.recipeMeta("banana") ?? [:], grams: 150, existing: nil)
    try check(scaled.number("kcal") == 300 && scaled.number("protein_g") == 18
              && Domain.value(scaled, "sodio_mg") == 18 && Domain.coverage(scaled, "sodio_mg") == .partial
              && Domain.value(scaled, "potasio_mg") == 0 && Domain.coverage(scaled, "potasio_mg") == .complete,
              "recipe macros, declared zeros and partial micros scale together offline")
    let unknown = journalEntryContribution(meta: [:], grams: 150, existing: scaled.merging(["grams": .number(100)]) { _, value in value })
    let unknownTotals = journalTotals([unknown], foodRows: [unknown])
    let mixed = journalTotals([scaled, unknown], foodRows: [scaled, unknown])
    let unknownEnergy = JournalNutrient("kcal", totals: unknownTotals, target: ["kcal": .number(200)], hasFood: true, bands: [:])
    let partialEnergy = JournalNutrient("kcal", totals: mixed, target: ["kcal": .number(400)], hasFood: true, bands: [:])
    let partialOverCeiling = JournalNutrient("kcal", totals: mixed, target: ["kcal": .number(200)], hasFood: true, bands: [:])
    try check(unknown.number("kcal") == nil && Domain.coverage(unknown, "potasio_mg") == .unknown
              && unknownEnergy?.value == nil && unknownEnergy?.coverage == .unknown && unknownEnergy?.status == nil,
              "changing grams on a historical row without meta cannot reuse the old contribution")
    try check(partialEnergy?.value == 300 && partialEnergy?.coverage == .partial && partialEnergy?.status == nil
              && partialEnergy?.deviation == nil && partialEnergy?.met == false,
              "partial day below the ceiling sums observed energy without classifying adherence")
    try check(partialOverCeiling?.value == 300 && partialOverCeiling?.coverage == .partial && partialOverCeiling?.status == .danger
              && partialOverCeiling?.partialAboveCeiling == true && partialOverCeiling?.deviation == nil && partialOverCeiling?.met == false,
              "partial day already above the ceiling warns without quantifying a deviation")

    let entryID = UUID().uuidString
    let day = "2026-12-04"
    let payload: Record = ["id": .string(entryID), "day": .string(day), "recipe_id": .string("banana"), "grams": .number(150)]
    var outbox = try EntryOutbox(directory: directory, owner: owner)
    try outbox.insert(payload, row: payload.merging(unknown) { _, value in value })
    guard let firstAttempt = try outbox.begin() else { throw NutriError("Falta el registro pendiente.") }
    outbox = try EntryOutbox(directory: directory, owner: owner)
    let pending = outbox.overlay([], day: day)
    try check(pending.count == 1 && pending.first?.number("kcal") == nil && pending.first?["_pending"] == .bool(true),
              "offline recipe entry reopens with unknown contributions")
    let replay = try outbox.begin()
    try check(replay?.entryID == firstAttempt.entryID && replay?.payload == firstAttempt.payload, "retry reuses the exact UUID and payload")
    let server = [payload.merging(scaled) { _, value in value }]
    try outbox.finish(firstAttempt)
    try check(outbox.overlay(server, day: day) == server, "acknowledgement exposes one server-confirmed row")

    let updated = restored.applying([food.merging(["name": .string("Nuevo plátano")]) { _, value in value }], toRecipes: false, deleting: false)
    try check(updated.item("f:banana")?.row.text("name") == "Nuevo plátano" && updated.item("r:banana") != nil,
              "confirmed catalog mutation updates only its stable ID")
    let deleted = updated.applying([recipe], toRecipes: true, deleting: true)
    try check(deleted.item("r:banana") == nil && deleted.recipeMeta("banana") == nil && deleted.item("f:banana") != nil,
              "confirmed deletion removes recipe and its aggregate")

    let bulk = (0..<2_600).map { index -> Record in
        ["id": .string(String(format: "%05d", index)), "name": .string("Alimento \(index)"), "brand": .string("Prueba Méxicana")]
    }
    var calls = 0
    let paged = try await loadJournalPages([:], key: "id") { query in
        calls += 1
        let last = query["id"].flatMap { Int($0.dropFirst(3)) } ?? -1
        return Array(bulk.dropFirst(last + 1).prefix(213)) // Simulates a lower server-side page cap.
    }
    try check(paged == bulk && calls == 14, "keyset pagination follows server-capped pages without skipping or repeating rows")
    let catalog = JournalCatalog(foods: paged, recipes: [], nutrients: [])
    let clock = ContinuousClock()
    let start = clock.now
    let matches = catalog.search("MEXICANA", frequent: [], water: "")
    let elapsed = start.duration(to: clock.now)
    try check(matches.count == bulk.count && catalog.search("ALIMENTO 2599", frequent: [], water: "").first?.key == "02599",
              "a later-page exact match and all broad matches are reachable")
    var suggestions = JournalSuggestions()
    suggestions.seed(matches)
    _ = suggestions.highlight(1)
    let original = suggestions.choices.map(\.id)
    let active = suggestions.activeID
    suggestions.seed([])
    suggestions.append([JournalChoice(food), matches[0]])
    suggestions.showMore()
    try check(suggestions.choices.prefix(original.count).map(\.id) == original && suggestions.activeID == active
              && suggestions.choices.count == 33 && suggestions.hasHidden && Set(suggestions.choices.map(\.id)).count == 33,
              "remote, catalog and pagination arrivals preserve existing rows and keyboard highlight")
    print("Native catalog lookup across \(bulk.count) rows: \(elapsed)")
}

func checkJournalFidelity() throws {
    func check(_ value: @autoclosure () -> Bool, _ name: String) throws {
        guard value() else { throw NutriError("Hoy · " + name) }
    }

    try check(journalEntryGrams(0.0017, unit: "oz", density: nil) == nil, "amount below first rounded ounce result")
    try check(journalEntryGrams(0.0018, unit: "oz", density: nil) == 0.1, "smallest rounded ounce result")
    try check(journalEntryGrams(0.0008, unit: "fl oz", density: 2) == nil, "amount below first rounded fluid ounce result")
    try check(journalEntryGrams(0.0009, unit: "fl oz", density: 2) == 0.1, "smallest rounded fluid ounce result")
    try check(journalEntryGrams(0.001, unit: "g", density: nil) == 0.001, "small gram amount keeps existing precision")

    let importFoods: [(String, Record)] = [
        ("avena", ["id": .string("a")]), ("avena", ["id": .string("b")]),
        ("avena integral", ["id": .string("c")]), ("yogur natural", ["id": .string("d")])
    ]
    try check(EntryImportView.matchFood("Ávena", in: importFoods) == nil, "CSV rejects duplicate exact food names")
    try check(EntryImportView.matchFood("Avena integral", in: importFoods)?.text("id") == "c", "CSV uses a unique exact match")
    try check(EntryImportView.matchFood("Yogur", in: importFoods)?.text("id") == "d", "CSV accepts a unique prefix")

    guard let date = Day.date("2026-11-16") else { throw NutriError("Invalid journal fixture date") }
    func entry(_ id: String, age: Int, food: String? = nil, recipe: String? = nil, grams: Double, label: String = "breakfast") -> Record {
        ["id": .string(id), "day": .string(Day.key(Day.add(date, -age))), "food_id": food.map(JSONValue.string) ?? .null,
         "recipe_id": recipe.map(JSONValue.string) ?? .null, "grams": .number(grams), "meal_label_id": .string(label)]
    }
    func stamped(_ row: Record, _ time: String) -> Record {
        row.merging(["created_at": .string(time)]) { _, new in new }
    }
    let start = "2026-11-16T11:00:00Z"
    let first = stamped(entry("first", age: 0, food: "oats", grams: 120), start)
    let second = stamped(entry("second", age: 0, food: "oats", grams: 120), "2026-11-16T06:30:00-05:00")
    try check(Domain.potentialDuplicateEntryIDs([second, first], waterID: "") == ["first", "second"], "duplicate warning within 30 minutes including time-zone offset")
    let recipe = stamped(entry("recipe", age: 0, recipe: "oats", grams: 120, label: ""), start)
    let secondRecipe = recipe.merging(["id": .string("second-recipe")]) { _, new in new }
    try check(Domain.potentialDuplicateEntryIDs([recipe, secondRecipe], waterID: "") == ["recipe", "second-recipe"],
              "duplicate warning for untagged recipe")
    for other in [first, stamped(second, "2026-11-16T11:30:00.000001+00:00"),
                  stamped(second, "2026-11-16"), stamped(second, "2026-11-16T11:00:00"), stamped(second, start + "junk"),
                  entry("untimed", age: 0, food: "oats", grams: 120),
                  stamped(entry("other-day", age: 1, food: "oats", grams: 120), start),
                  stamped(entry("other-label", age: 0, food: "oats", grams: 120, label: "archived-label"), start),
                  stamped(entry("other-kind", age: 0, recipe: "oats", grams: 120), start),
                  stamped(entry("other-amount", age: 0, food: "oats", grams: 120.01), start),
                  second.merging(["grams": .null]) { _, new in new }] {
        try check(Domain.potentialDuplicateEntryIDs([first, other], waterID: "").isEmpty, "duplicate warning checks identity, time and weight")
    }
    try check(Domain.potentialDuplicateEntryIDs([first, second], waterID: "oats").isEmpty, "configured water has no duplicate warning")
    let waterMeta: Record = ["kcal": .number(0), "micros": .object(["agua_ml": .number(100)])]
    let oldWaterMeta: Record = ["kcal": .number(0),
                                "micros": .object(["agua_ml": .number(100), "sodio_mg": .number(0), "potasio_mg": .number(0)])]
    let water = entry("water", age: 1, food: "water", grams: 1000, label: "")
        .merging(Domain.scaled(oldWaterMeta, grams: 1000)) { _, new in new }
    let otherWater = water.merging(["id": .string("second-water")]) { _, new in new }
    try check(Domain.potentialDuplicateEntryIDs([stamped(water, start), stamped(otherWater, start)], waterID: "").isEmpty,
              "legacy water has no duplicate warning")
    let queuedWater = entry("queued-water", age: 0, food: "new-water", grams: 250)
        .merging(Domain.scaled(waterMeta, grams: 250)) { _, new in new }
        .merging(["_pending": .bool(true)]) { _, new in new }
    let waterRecipe = entry("water-recipe", age: 0, recipe: "distinct-recipe", grams: 100)
        .merging(Domain.scaled(waterMeta, grams: 100)) { _, new in new }
    let zeroFood = entry("zero-food", age: 0, food: "zero-kcal", grams: 50)
        .merging(["kcal": .number(0), "item": .string("Agua"), "micros": .object(["sodio_mg": .number(0)])]) { _, new in new }
    let unknown = entry("unknown", age: 0, food: "unknown", grams: 40)
        .merging(["kcal": .null, "micros": .object(["agua_ml": .number(40)])]) { _, new in new }
    let original = [
        entry("a-old", age: 1, food: "a", grams: 150),
        entry("b-old", age: 1, food: "b", grams: 180),
        entry("c-old", age: 1, food: "c", grams: 100),
        entry("r-old", age: 2, recipe: "r", grams: 210),
        entry("stale-today", age: 0, food: "z", grams: 20),
        entry("dinner-only", age: 1, food: "lunch", grams: 30, label: "dinner"),
        entry("out-of-window", age: 31, food: "old", grams: 50),
        entry("day-edge", age: 30, food: "edge", grams: 70),
        water
    ]
    let current = [entry("a-present", age: 0, food: "a", grams: 220)]
    let frequent = journalFrequent(original, date: date, label: "breakfast", waterID: "water", currentRows: current, dayReady: true)
    let ids = frequent.map { $0.text("food_id").isEmpty ? $0.text("recipe_id") : $0.text("food_id") }
    // Web oracle rankFrequent: B/C tie splits on key, A's contemporary repeat is downweighted,
    // a tie in usual grams uses the first appearance (history 150 g before queued 220 g).
    try check(ids == ["b", "c", "r", "a", "edge"], "frequent entry order and closed history window")
    try check(frequent.first { $0.text("food_id") == "a" }?.number("grams") == 150, "frequent grams tie")
    let staleShadow = entry("a-present", age: 0, food: "different", grams: 80)
    let shadowed = journalFrequent([staleShadow], date: date, label: "", waterID: "water", currentRows: current, dayReady: false)
    try check(shadowed.count == 1 && shadowed.first?.text("food_id") == "a", "queued row shadows fetched row")
    let usual = journalFrequent(original + [entry("a-second", age: 2, food: "a", grams: 220)], date: date,
                                label: "breakfast", waterID: "water", currentRows: current, dayReady: true)
    try check(usual.first { $0.text("food_id") == "a" }?.number("grams") == 220, "frequent grams mode")
    let copied = journalFoods([water, original[0], original[3]], waterID: "stale").map(entryPayload)
    try check(copied.count == 2 && copied[1]["food_id"] == .null && copied[1].text("recipe_id") == "r"
              && copied[0].text("meal_label_id") == "breakfast", "copy and templates omit the water food, preserve recipes and labels")
    let mixed = [water, queuedWater, waterRecipe, zeroFood, unknown]
    for pref in ["", "water", "stale"] {
        let plainWater = mixed.filter { Domain.waterEntry($0, waterID: pref) }
        try check(plainWater.map { $0.text("id") } == ["water", "queued-water"], "water partition across IDs")
        try check(plainWater.compactMap { $0.number("grams") }.reduce(0, +) == 1250, "water volume counted once")
        try check(Domain.totals(plainWater).object("micros").number("agua_ml") == 1250, "water nutrient counted once")
        try check(journalFoods(mixed, waterID: pref).map { $0.text("id") } == ["water-recipe", "zero-food", "unknown"],
                  "food journal and bulk delete preserve recipes and ordinary foods")
        let suggestions = journalFrequent([water], date: date, label: "", waterID: pref,
                                          currentRows: [queuedWater, waterRecipe, zeroFood], dayReady: true)
        try check(suggestions.map { $0.text("id") } == ["zero-food", "water-recipe"], "frequent suggestions omit historical and queued water")
    }
    try check(Domain.waterEntry(entry("configured", age: 0, food: "water", grams: 100), waterID: "water"),
              "configured water with unavailable nutrients")
    try check(journalQuantity(12.345, dimension: .mass, us: false) == "12.3 g"
              && journalQuantity(150, dimension: .mass, us: true) == "5.3 oz"
              && journalQuantity(9, dimension: .mass, us: true) == "0.32 oz"
              && journalQuantity(250, dimension: .volume, us: true) == "8.5 fl oz"
              && journalQuantity(12, dimension: .volume, us: true) == "0.41 fl oz", "web unit rounding")

    let target: Record = ["kcal": .number(2000), "bounds": .object([
        "kcal": .object(["min": .number(1800), "max": .number(2200)])
    ])]
    func energy(_ value: Double) throws -> JournalNutrient {
        guard let state = JournalNutrient("kcal", totals: ["kcal": .number(value)], target: target, hasFood: true, bands: [:]) else {
            throw NutriError("Missing energy fixture state")
        }
        return state
    }
    let below = try energy(1500)
    let within = try energy(1900)
    let towardNear = try energy(2020)
    let towardWarn = try energy(2110)
    let upper = try energy(2200)
    let over = try energy(2201)
    try check(below.scaleEnd == 2200 && below.goalBounds.min == 1800 && below.deviation?.delta == -300, "range and deviation at explicit bound")
    try check(below.goalTone() == .danger && below.goalTone(forceDanger: false) == .neutral, "ring and rail below bounds")
    try check(within.goalTone() == .ok && upper.goalTone() == .warn && over.goalTone(forceDanger: false) == .danger, "goal color below upper bound and past it")
    if case .towardNear(let ratio) = towardNear.goalTone() {
        try check(abs(ratio - 0.2272727273) < 0.0000001, "sRGB goal color ok–near interpolation")
    } else { throw NutriError("Missing near interpolation") }
    if case .towardWarn(let ratio) = towardWarn.goalTone() {
        try check(abs(ratio - 0.3055555556) < 0.0000001, "sRGB goal color near–warn interpolation")
    } else { throw NutriError("Missing warn interpolation") }
    let coupledTarget: Record = [
        "carbs_g": .number(245), "rules": .object(["transition": .object(["kind": .string("coupled_band")])]),
        "bounds": .object(["carbs_g": .object(["min": .number(200), "max": .number(280)])])
    ]
    let coupled = JournalNutrient("carbs_g", totals: ["carbs_g": .number(310)], target: coupledTarget, hasFood: true, bands: [:])
    try check(coupled?.coupled == true && coupled?.scaleEnd == 280 && coupled?.deviation == nil
              && coupled?.status == nil && coupled?.goalTone() == .danger, "coupled macro scale uses the envelope")
    let sodium = JournalNutrient("sodio_mg", totals: ["micros": .object(["sodio_mg": .number(250)])],
                                 target: target, hasFood: true, bands: [:])
    try check(sodium?.coverage == .partial && sodium?.lowSodium == true && sodium?.pending == true
              && sodium?.deviation == nil && sodium?.scaleEnd == nil, "partial sodium under floor remains visible without a deficit")
    let highSodium = JournalNutrient("sodio_mg", totals: ["micros": .object(["sodio_mg": .number(2500)])],
                                     target: target, hasFood: true, bands: [:])
    try check(highSodium?.partialAboveCeiling == true && highSodium?.pending == true
              && highSodium?.deviation == nil, "known sodium already exceeds the ceiling despite partial coverage")
    let zeroSodium = JournalNutrient("sodio_mg", totals: ["micros": .object(["sodio_mg": .number(0)]),
        "micros_complete": .object(["sodio_mg": .bool(true)])], target: ["bounds": .object([
            "sodio_mg": .object(["min": .number(1500), "max": .number(2300)])])], hasFood: true, bands: [:])
    try check(zeroSodium?.coverage == .complete && zeroSodium?.value == 0 && zeroSodium?.status == .danger
              && zeroSodium?.deviation?.base == Domain.sodiumFloor, "complete sodium zero evaluates against an explicit floor")
}
#endif

private struct JournalSheet<Content: View>: View {
    @EnvironmentObject private var store: Store
    @Environment(\.nutriPalette) private var palette
    let title: String
    let closeID: String
    let keepMounted: Bool
    let close: () -> Void
    @ViewBuilder var content: Content

    init(_ title: String, closeID: String = "sheet.close", keepMounted: Bool = false,
         close: @escaping () -> Void, @ViewBuilder content: () -> Content) {
        self.title = title
        self.closeID = closeID
        self.keepMounted = keepMounted
        self.close = close
        self.content = content()
    }

    private var panel: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Text(title).font(.nutriDisplay(18)).accessibilityAddTraits(.isHeader)
                Spacer(minLength: 0)
                Button(action: close) {
                    NutriIcon("x", size: 16).frame(width: nutriTouchSize(28), height: nutriTouchSize(28))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(store.tr("Cerrar"))
                .accessibilityIdentifier(closeID)
            }
            content
        }
        .padding(16).frame(maxWidth: .infinity, alignment: .leading)
    }

    var body: some View {
        Group {
            #if os(iOS)
            NutriFittingScroll { panel }
            #else
            if keepMounted {
                NutriFittingScroll { panel }
            } else {
                ViewThatFits(in: .vertical) {
                    panel.fixedSize(horizontal: false, vertical: true)
                    ScrollView { panel }.scrollDismissesKeyboard(.interactively)
                }
            }
            #endif
        }
        .background(palette.surface3, in: RoundedRectangle(cornerRadius: 16, style: .circular))
    }
}

/// Matches the two-column grid's equal-height backgrounds while preserving each
/// tile's natural height when measuring the row.
private struct JournalTileRow: Layout {
    private let gap: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? (subviews.map { $0.sizeThatFits(.unspecified).width }.max() ?? 0) * 2 + gap
        let tileWidth = max(0, (width - gap) / 2)
        let height = subviews.map { $0.sizeThatFits(.init(width: tileWidth, height: nil)).height }.max() ?? 0
        return CGSize(width: width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let tileWidth = max(0, (bounds.width - gap) / 2)
        for (index, tile) in subviews.enumerated() {
            let origin = CGPoint(x: bounds.minX + CGFloat(index) * (tileWidth + gap), y: bounds.minY)
            tile.place(at: origin, anchor: .topLeading, proposal: .init(width: tileWidth, height: bounds.height))
        }
    }
}
