#if DEBUG
import CryptoKit
import Foundation
import NutriCore

struct DemoData {
    let owner: String
    var isAnonymous = false
    var prefs: Record = ["lang": .string("es"), "units": .string("metric"), "profile": .object(["first_name": .string("Demo"), "height_cm": .number(175)])]
    private var tables: [String: [Record]] = [:]
    private var files: [String: Data] = [:]
    private var bodyCaptureReceipts: [String: Record] = [:]

    struct BodyCaptureState: Codable {
        let rows: [Record]
        let receipts: [String: Record]
    }

    var bodyCaptureState: BodyCaptureState {
        .init(rows: tables["body_metrics"] ?? [], receipts: bodyCaptureReceipts)
    }

    mutating func restoreBodyCaptureState(_ state: BodyCaptureState) {
        tables["body_metrics"] = state.rows
        bodyCaptureReceipts = state.receipts
    }

    init(longJournal: Bool = false) {
        owner = "00000000-0000-4000-8000-000000000001"
        let oats = identifier(11)
        let yogurt = identifier(12)
        let raspberries = identifier(13)
        let water = identifier(14)
        let recipe = identifier(21)
        let breakfast = identifier(31)
        let dinner = identifier(32)
        let today = Day.key(Date())
        prefs["water_food_id"] = .string(water)
        prefs["water_glass_ml"] = .number(350)
        tables["foods"] = [
            food(oats, "Avena integral", kcal: 389, protein: 16.9, carbs: 66.3, fat: 6.9, micro: ["fibra_g": 10.6, "sodio_mg": 2, "potasio_mg": 429, "magnesio_mg": 177], shared: true),
            food(yogurt, "Yogur natural", kcal: 70, protein: 6, carbs: 7, fat: 2, micro: ["sodio_mg": 53, "calcio_mg": 122, "fibra_g": 0], shared: false),
            food(raspberries, "Frambuesas", kcal: 52, protein: 1.2, carbs: 11.9, fat: 0.7, micro: ["fibra_g": 6.5, "sodio_mg": 0, "potasio_mg": 151, "magnesio_mg": 22], shared: true),
            food(water, "Agua", kcal: 0, protein: 0, carbs: 0, fat: 0, micro: ["agua_ml": 100, "fibra_g": 0], shared: false)
        ]
        tables["recipes"] = [["id": .string(recipe), "owner": .string(owner), "name": .string("Avena con yogur"), "cooked_weight_g": .number(215), "source": .string("manual")]]
        tables["recipe_items"] = [
            ["recipe_id": .string(recipe), "food_id": .string(oats), "grams": .number(55)],
            ["recipe_id": .string(recipe), "food_id": .string(yogurt), "grams": .number(160)]
        ]
        tables["meal_labels"] = [["id": .string(breakfast), "owner": .string(owner), "name": .string("Desayuno"), "sort_order": .number(0)],
                                 ["id": .string(dinner), "owner": .string(owner), "name": .string("Cena"), "sort_order": .number(1)]]
        tables["entries"] = (0..<31).flatMap { age in
            let day = Day.key(Day.add(Date(), -age))
            return [
                entry(identifier(100 + age * 3), day, item: recipe, key: "recipe_id", grams: 215, label: breakfast),
                entry(identifier(101 + age * 3), day, item: raspberries, key: "food_id", grams: Double(140 - age % 10 * 3), label: dinner),
                entry(identifier(102 + age * 3), day, item: water, key: "food_id", grams: 350, label: nil)
            ]
        }
        if ProcessInfo.processInfo.arguments.contains("--ios-ui-pending-entry") {
            tables["entries"]?[0]["_pending"] = .bool(true)
        }
        if longJournal {
            tables["entries", default: []] += (600..<606).map { index in
                entry(identifier(index), today, item: raspberries, key: "food_id", grams: 50, label: dinner)
            }
        }
        tables["targets"] = (0...6).map { dow in
            ["id": .string(identifier(300 + dow)), "owner": .string(owner), "dow": .number(Double(dow)),
             "valid_from": .string(Day.key(Day.add(Date(), -40))), "label": .string("Fase de demostración"),
             "goal": .string("mantenimiento"), "kcal": .number(2050), "protein_g": .number(110),
             "carbs_g": .number(245), "fat_g": .number(70), "micros": .object(["fibra_g": .number(30), "agua_ml": .number(2100)])]
        }
        tables["body_metrics"] = (0...10).map { age in
            ["id": .string(identifier(401 + age)), "owner": .string(owner), "day": .string(Day.key(Day.add(Date(), -age * 3))),
             "metrics": .object(["peso_kg": .number(72 + Double(age % 4) / 10), "grasa_pct": .number(20.5 + Double(age % 3) / 10)]),
             "note": .string(age == 0 ? "Registro de demostración" : ""), "photo_paths": .array([])]
        }
        prefs["meal_templates"] = .array([.object(["id": .string(identifier(500)), "name": .string("Desayuno de avena"),
           "items": .array([.object(entry(identifier(501), today, item: recipe, key: "recipe_id", grams: 215, label: breakfast))])])])
    }

    private func food(_ id: String, _ name: String, kcal: Double, protein: Double, carbs: Double, fat: Double,
                      micro: [String: Double], shared: Bool) -> Record {
        ["id": .string(id), "owner": shared ? .null : .string(owner), "name": .string(name), "kcal": .number(kcal),
         "protein_g": .number(protein), "carbs_g": .number(carbs), "fat_g": .number(fat), "source": .string(shared ? "usda" : "manual"),
         "micros": .object(micro.mapValues(JSONValue.number)), "portions": .array([])]
    }

    private func identifier(_ value: Int) -> String {
        "00000000-0000-4000-8000-" + String(format: "%012d", value)
    }

    private func entry(_ id: String, _ day: String, item: String, key: String, grams: Double, label: String?) -> Record {
        let loggedAt = day == Day.key(.now) ? Date.now.addingTimeInterval(-1).ISO8601Format() : day + "T09:00:00Z"
        return ["id": .string(id), "owner": .string(owner), "day": .string(day), "grams": .number(grams), key: .string(item),
                "meal_label_id": label.map(JSONValue.string) ?? .null, "created_at": .string(loggedAt)]
    }

    init(fixture: URL) throws {
        let value = try JSONDecoder().decode(Record.self, from: Data(contentsOf: fixture))
        guard let uid = value["owner"]?.string, !uid.isEmpty else { throw NutriError("Snapshot fixture requires owner") }
        owner = uid
        isAnonymous = value["anonymous"]?.bool ?? false
        prefs = value.object("prefs")
        tables = value.object("tables").mapValues { $0.array?.compactMap(\.object) ?? [] }
    }

    func read(_ table: String, _ query: [String: String]) -> [Record] {
        let base: [Record]
        switch table {
        case "prefs": base = [["owner": .string(owner), "data": .object(prefs)]]
        case "recipe_per_100g":
            let foods = tables["foods"] ?? []
            base = (tables["recipes"] ?? []).compactMap { recipe in
                let id = recipe.text("id")
                let ingredients = (tables["recipe_items"] ?? []).filter { $0.text("recipe_id") == id }
                    .compactMap { item -> (food: Record, grams: Double)? in
                        guard let food = foods.first(where: { $0.text("id") == item.text("food_id") }),
                              let grams = item.number("grams") else { return nil }
                        return (food, grams)
                    }
                return Domain.recipePer100g(ingredients, cookedWeight: recipe.number("cooked_weight_g"))
                    .map { $0.merging(["recipe_id": .string(id)]) { _, new in new } }
            }
        case "entry_nutrients":
            let foods = tables["foods"] ?? []
            let recipes = tables["recipes"] ?? []
            let byRecipe = read("recipe_per_100g", [:])
            let labels = tables["meal_labels"] ?? []
            base = (tables["entries"] ?? []).map { row in
                let recipe = row.text("recipe_id")
                let food = foods.first { $0.text("id") == row.text("food_id") }
                let meta = food ?? byRecipe.first { $0.text("recipe_id") == recipe } ?? [:]
                let name = food?.text("name") ?? recipes.first { $0.text("id") == recipe }?.text("name") ?? ""
                let label = labels.first { $0.text("id") == row.text("meal_label_id") }?.text("name") ?? ""
                return row.merging(Domain.scaled(meta, grams: row.number("grams") ?? 0)) { _, new in new }
                    .merging(["item": .string(name), "brand": food?["brand"] ?? .null, "meal": .string(label)]) { _, new in new }
            }
        case "daily_totals":
            let days = Dictionary(grouping: read("entry_nutrients", [:])) { $0.text("day") }
            base = days.map { day, entries in
                Domain.totals(entries).merging(["day": .string(day), "owner": .string(owner)]) { _, new in new }
            }
        case "recipe_items":
            let foods = tables["foods"] ?? []
            base = (tables[table] ?? []).map { row in
                var row = row
                row["food"] = foods.first(where: { $0.text("id") == row.text("food_id") }).map(JSONValue.object)
                row["foods"] = row["food"]
                return row
            }
        default: base = tables[table] ?? []
        }
        var rows = base.filter { matches($0, query) }
        if let order = query["order"] {
            let rules = order.split(separator: ",").map { $0.split(separator: ".").map(String.init) }
            rows.sort { a, b in
                for rule in rules {
                    guard let key = rule.first else { continue }
                    let descending = rule.count > 1 && rule[1] == "desc"
                    if let x = a.number(key), let y = b.number(key), x != y { return descending ? x > y : x < y }
                    let comparison = a.text(key).compare(b.text(key), options: key == "name" ? [.caseInsensitive, .diacriticInsensitive] : [], locale: Locale(identifier: "en_US"))
                    if comparison != .orderedSame { return descending ? comparison == .orderedDescending : comparison == .orderedAscending }
                }
                return false
            }
        }
        rows = Array(rows.dropFirst(Int(query["offset"] ?? "") ?? 0))
        return Array(rows.prefix(Int(query["limit"] ?? "") ?? 1000))
    }

    private func matches(_ row: Record, _ query: [String: String]) -> Bool {
        for (key, value) in query {
            if key == "and" {
                let terms = value.dropFirst().dropLast().split(separator: ",")
                for term in terms {
                    let pair = term.split(separator: ".", maxSplits: 1)
                    if pair.count == 2, !matches(row, [String(pair[0]): String(pair[1])]) { return false }
                }
                continue
            }
            if ["select", "order", "limit", "offset", "on_conflict"].contains(key) { continue }
            let parts = value.split(separator: ".", maxSplits: 1).map(String.init)
            guard parts.count == 2 else { continue }
            let text = row[key]?.string ?? row.number(key).map { String(Int($0)) } ?? ""
            switch parts[0] {
            case "eq":
                if row[key]?.object != nil || row[key]?.array != nil {
                    guard (try? JSONDecoder().decode(JSONValue.self, from: Data(parts[1].utf8))) == row[key] else { return false }
                } else if text != parts[1] { return false }
            case "gte": if text < parts[1] { return false }
            case "gt": if text <= parts[1] { return false }
            case "lte": if text > parts[1] { return false }
            case "lt": if text >= parts[1] { return false }
            case "is": if row[key] != nil && row[key] != .null { return false }
            case "in":
                let values = parts[1].dropFirst().dropLast().split(separator: ",")
                if !values.contains(Substring(text)) { return false }
            default: continue
            }
        }
        return true
    }

    mutating func mutate(_ method: String, _ table: String, query: [String: String], body: JSONValue?) -> [Record] {
        var prior = tables[table] ?? []
        var result: [Record] = []
        if method == "POST" {
            let entries = body?.array?.compactMap(\.object) ?? body?.object.map { [$0] } ?? []
            let unique = query["on_conflict"]?.split(separator: ",").map(String.init) ?? []
            for var row in entries {
                if row["owner"] == nil { row["owner"] = .string(owner) }
                if !unique.isEmpty, let index = prior.firstIndex(where: { existing in unique.allSatisfy { existing[$0] == row[$0] } }) {
                    prior[index].merge(row) { _, new in new }
                    result.append(prior[index])
                } else {
                    if row["id"] == nil { row["id"] = .string(UUID().uuidString.lowercased()) }
                    if row["created_at"] == nil { row["created_at"] = .string(Date.now.ISO8601Format()) }
                    if table == "entries", row["sort_order"] == nil { row["sort_order"] = .number(0) }
                    prior.append(row)
                    result.append(row)
                }
            }
        } else {
            for index in prior.indices where matches(prior[index], query) {
                if method == "PATCH" { prior[index].merge(body?.object ?? [:]) { _, new in new } }
                result.append(prior[index])
            }
            if method == "DELETE" {
                prior.removeAll { matches($0, query) }
                if table == "recipes" {
                    let ids = Set(result.map { $0.text("id") })
                    tables["recipe_items"]?.removeAll { ids.contains($0.text("recipe_id")) }
                }
            }
        }
        tables[table] = prior
        return result
    }

    private func targetWizardRevision(_ row: Record) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        return SHA256.hash(data: try encoder.encode(row)).map { String(format: "%02x", $0) }.joined()
    }

    private func recipeSnapshot(_ id: String) throws -> Record? {
        guard let recipe = (tables["recipes"] ?? []).first(where: { $0.text("id") == id }) else { return nil }
        let items = read("recipe_items", ["recipe_id": "eq." + id, "order": "food_id.asc"])
        let revision = try targetWizardRevision(recipe.merging(["items": .array(items.map(JSONValue.object))]) { _, value in value })
        return ["recipe": .object(recipe), "items": .array(items.map(JSONValue.object)), "revision": .string(revision)]
    }

    mutating func rpc(_ name: String, _ body: Record) throws -> JSONValue {
        switch name {
        case "offline_body_capture":
            let id = body.text("p_id"), day = body.text("p_day")
            if let receipt = bodyCaptureReceipts[id] {
                guard receipt["request"] == .object(body) else { throw NutriError("Operation changed", code: "PT409") }
                return receipt["result"] ?? .array([])
            }
            let metrics = body.object("p_metrics"), note = body["p_note"]?.string
            guard UUID(uuidString: id) != nil, Day.date(day).map(Day.key) == day, !metrics.isEmpty || note != nil,
                  metrics.values.allSatisfy({ $0.number.map { $0 >= 0 } == true }) else {
                throw NutriError("Invalid measurement", code: "22023")
            }
            let query = ["day": "eq." + day, "owner": "eq." + owner]
            let before = read("body_metrics", query).first
            var merged = before?.object("metrics") ?? [:]
            for (key, captured) in metrics {
                if let value = merged[key], value != captured { throw NutriError("Measurement changed", code: "PT409") }
                merged[key] = captured
            }
            var patch: Record = ["metrics": .object(merged)]
            if let note {
                if let existing = before?["note"]?.string, !existing.isEmpty, existing != note {
                    throw NutriError("Note changed", code: "PT409")
                }
                patch["note"] = .string(note)
            }
            if before == nil {
                patch["id"] = .string(id)
                patch["day"] = .string(day)
                patch["photo_paths"] = .array([])
            }
            let result = JSONValue.array(mutate(before == nil ? "POST" : "PATCH", "body_metrics", query: query,
                                                body: .object(patch)).map(JSONValue.object))
            bodyCaptureReceipts[id] = ["request": .object(body), "result": result]
            return result
        case "edit_entry":
            let query = ["id": "eq." + body.text("p_id"), "owner": "eq." + owner]
            let changes = body.object("p_changes")
            let expected = body.object("p_expected")
            guard let row = read("entries", query).first else { throw NutriError("Entry no longer available", code: "PT409") }
            if row["edit_revision"] != body["p_edit_id"] {
                guard row["edit_revision", default: .null] == expected["edit_revision", default: .null],
                      changes.keys.allSatisfy({ row[$0, default: .null] == expected[$0, default: .null] }) else {
                    throw NutriError("Entry changed while being edited", code: "PT409")
                }
                let patch = changes.merging(["edit_revision": body["p_edit_id"] ?? .null]) { _, new in new }
                _ = mutate("PATCH", "entries", query: query, body: .object(patch))
            }
            return read("entry_nutrients", query).first.map(JSONValue.object) ?? .null
        case "reorder_entries":
            for change in body.array("p_changes").compactMap(\.object) {
                let patch = change.filter { ["sort_order", "meal_label_id"].contains($0.key) }
                _ = mutate("PATCH", "entries", query: ["id": "eq." + change.text("id"),
                    "day": "eq." + body.text("p_day"), "owner": "eq." + owner], body: .object(patch))
            }
            return .null
        case "merge_prefs":
            prefs.merge(body.object("patch")) { _, new in new }
            return .object(prefs)
        case "match_foods": return .array([])
        case "recipe_edit_snapshot":
            return try recipeSnapshot(body.text("p_recipe_id")).map(JSONValue.object) ?? .null
        case "delete_recipe_with_snapshot":
            let id = body.text("p_recipe_id")
            guard let snapshot = try recipeSnapshot(id) else { throw NutriError("Recipe unavailable", code: "PT409") }
            _ = mutate("DELETE", "recipes", query: ["id": "eq." + id], body: nil)
            let undo = String(decoding: try JSONEncoder().encode(snapshot), as: UTF8.self)
            return .object(snapshot.merging(["undo": .string(undo)]) { _, value in value })
        case "restore_recipe":
            let snapshot = try JSONDecoder().decode(Record.self, from: Data(body.text("p_snapshot").utf8))
            let recipe = snapshot.object("recipe")
            let id = recipe.text("id")
            guard try recipeSnapshot(id) == nil else { throw NutriError("Recipe already exists", code: "23505") }
            _ = mutate("POST", "recipes", query: [:], body: .object(recipe))
            tables["recipe_items", default: []].append(contentsOf: snapshot.array("items").compactMap { value in
                value.object?.filter { $0.key != "foods" && $0.key != "food" }
            })
            return .string(id)
        case "save_recipe_checked", "save_recipe_atomic":
            let updateID = body.text("p_recipe_id")
            if name == "save_recipe_checked", !updateID.isEmpty {
                guard let snapshot = try recipeSnapshot(updateID), snapshot.text("revision") == body.text("p_expected") else {
                    throw NutriError("Recipe changed after review", code: "PT409")
                }
            }
            let creationID = body.text("p_creation_id")
            let id = updateID.isEmpty ? (creationID.isEmpty ? UUID().uuidString.lowercased() : creationID) : updateID
            if updateID.isEmpty, !creationID.isEmpty, try recipeSnapshot(id) != nil { return .string(id) }
            _ = mutate("POST", "foods", query: [:], body: .array(body.array("p_new_foods")))
            let row: Record = ["id": .string(id), "owner": .string(owner), "name": .string(body.text("p_name")),
                               "cooked_weight_g": body["p_cooked_weight_g"] ?? .null, "source": body["p_source"] ?? .null,
                               "portions": body["p_portions"] ?? .array([])]
            _ = mutate("POST", "recipes", query: ["on_conflict": "id"], body: .object(row))
            tables["recipe_items"]?.removeAll { $0.text("recipe_id") == id }
            for value in body.array("p_items") {
                guard var item = value.object else { continue }
                item["recipe_id"] = .string(id)
                tables["recipe_items", default: []].append(item)
            }
            return .string(id)
        case "replace_phase_atomic":
            let old = body.text("p_old_valid_from")
            tables["targets"]?.removeAll { $0.text("valid_from") == old && $0.number("dow") != nil }
            _ = mutate("POST", "targets", query: [:], body: .array(body.array("p_rows")))
            return .null
        case "target_edit_rows":
            return .array(try (tables["targets"] ?? []).map { row in
                .object(row.merging(["_revision": .string(try targetWizardRevision(row))]) { _, value in value })
            })
        case "delete_target_override":
            let id = body.text("p_id")
            guard let snapshot = (tables["targets"] ?? []).first(where: { $0.text("id") == id && !$0.text("day").isEmpty }) else { return .null }
            _ = mutate("DELETE", "targets", query: ["id": "eq." + id], body: nil)
            return .string(String(decoding: try JSONEncoder().encode(snapshot), as: UTF8.self))
        case "restore_target_override":
            let snapshot = try JSONDecoder().decode(Record.self, from: Data(body.text("p_snapshot").utf8))
            guard !(tables["targets"] ?? []).contains(where: { $0.text("day") == snapshot.text("day") }) else {
                throw NutriError("Override date already exists", code: "23505")
            }
            _ = mutate("POST", "targets", query: [:], body: .object(snapshot))
            return .null
        case "save_target_override_checked":
            let target = body.object("p_row")
            guard Domain.hasUsableTargetValues(target) else { throw NutriError("Invalid override values", code: "PT422") }
            let expected = body.object("p_expected")
            let id = expected.text("id")
            if !expected.isEmpty {
                guard let current = (tables["targets"] ?? []).first(where: { $0.text("id") == id }),
                      try targetWizardRevision(current) == expected.text("_revision") else {
                    throw NutriError("Targets changed after review", code: "PT409")
                }
            }
            guard !(tables["targets"] ?? []).contains(where: { $0.text("day") == target.text("day") && $0.text("id") != id }) else {
                throw NutriError("Override date already exists", code: "23505")
            }
            if expected.isEmpty {
                _ = mutate("POST", "targets", query: [:], body: .object(target))
            } else {
                _ = mutate("PATCH", "targets", query: ["id": "eq." + id], body: .object(target))
            }
            return .null
        case "save_target_phase_checked":
            let original = body.text("p_old_valid_from")
            let destination = body.text("p_new_valid_from")
            let current = (tables["targets"] ?? []).filter { $0.number("dow") != nil && $0.text("valid_from") == original }
            let revisions = try current.map(targetWizardRevision).sorted()
            if (!original.isEmpty && current.isEmpty) || revisions != body.array("p_expected").compactMap(\.string).sorted() {
                throw NutriError("Targets changed after review", code: "PT409")
            }
            if original != destination, (tables["targets"] ?? []).contains(where: { $0.number("dow") != nil && $0.text("valid_from") == destination }) {
                throw NutriError("Phase date already exists", code: "23505")
            }
            if original != destination {
                tables["targets"]?.removeAll { $0.number("dow") != nil && $0.text("valid_from") == original }
            }
            _ = mutate("POST", "targets", query: ["on_conflict": "owner,dow,valid_from"], body: .array(body.array("p_rows")))
            return .null
        case "targets_wizard_snapshot":
            return .array(try (tables["targets"] ?? []).map { row in
                var scope = row.filter { ["dow", "day", "valid_from", "label", "goal"].contains($0.key) }
                scope["revision"] = .string(try targetWizardRevision(row))
                return .object(scope)
            })
        case "save_targets_wizard":
            let start = body.text("p_valid_from")
            let phase = body.array("p_phase").compactMap(\.object)
            let exceptions = body.array("p_exceptions").compactMap(\.object)
            let days = Set(exceptions.map { $0.text("day") })
            let incoming = phase + exceptions
            guard !start.isEmpty, Set(phase.compactMap { $0.number("dow") }) == Set((0...6).map(Double.init)),
                  phase.count == 7, days.count == exceptions.count, !days.contains(""),
                  incoming.allSatisfy({ $0.text("owner") == owner }),
                  exceptions.allSatisfy(Domain.hasUsableTargetValues) else {
                throw NutriError("Invalid targets wizard payload", code: "22023")
            }
            let scoped = (tables["targets"] ?? []).filter {
                ($0.text("valid_from") == start && $0.number("dow") != nil) || days.contains($0.text("day"))
            }
            let current = try scoped.map(targetWizardRevision).sorted()
            guard current == body.array("p_expected").compactMap(\.string).sorted() else {
                throw NutriError("Targets changed after review", code: "PT409")
            }
            guard current.isEmpty || body["p_confirmed"]?.bool == true else {
                throw NutriError("Target replacement requires confirmation", code: "PT422")
            }
            let batch: [JSONValue] = incoming.map { item in
                var row = item
                if let previous = scoped.first(where: { existing in
                    if let dow = item.number("dow") { return existing.number("dow") == dow }
                    return existing.text("day") == item.text("day")
                }) {
                    row["id"] = previous["id"]
                } else if item.number("dow") == nil {
                    row["valid_from"] = .string(Day.key(Date()))
                    row["micros"] = .object([:])
                    row["bounds"] = .object([:])
                    row["rules"] = .object([:])
                }
                return .object(row)
            }
            _ = mutate("POST", "targets", query: ["on_conflict": "id"], body: .array(batch))
            return .null
        default: throw NutriError("Operación sin datos de demostración.")
        }
    }

    mutating func storage(_ method: String, _ path: String, _ body: Data?) throws -> Data {
        let key = path.replacingOccurrences(of: "object/authenticated/", with: "").replacingOccurrences(of: "object/", with: "")
        switch method {
        case "POST":
            files[key] = body
            return Data("{}".utf8)
        case "GET":
            guard let file = files[key] else { throw NutriError("Archivo de demostración ausente.") }
            return file
        case "DELETE":
            let rows = try JSONDecoder().decode([String: [String]].self, from: body ?? Data())
            for prefix in rows["prefixes"] ?? [] { files.removeValue(forKey: key + "/" + prefix) }
            return Data("[]".utf8)
        default: throw NutriError("Operación de archivo inválida.")
        }
    }
}

#if os(iOS)
import UIKit

final class DemoCatalogHTTP: URLProtocol, @unchecked Sendable {
    private static let lock = NSLock()
    private static var fixture = DemoData()
    static let auth = try! JSONDecoder().decode(AuthSession.self, from: Data("""
    {"access_token":"fixture","refresh_token":"fixture","expires_in":3600,
     "user":{"id":"00000000-0000-4000-8000-000000000001","email":"demo@nutri.invalid"}}
    """.utf8))
    static let journalRoot: URL? = {
        let arguments = ProcessInfo.processInfo.arguments
        let prefix = "--ios-ui-catalog-order="
        guard arguments.contains("--ios-ui-demo"), let argument = arguments.first(where: { $0.hasPrefix(prefix) }),
              let id = UUID(uuidString: String(argument.dropFirst(prefix.count))) else { return nil }
        return URL.temporaryDirectory.appendingPathComponent("nutri.ios-ui-catalog-order-" + id.uuidString, isDirectory: true)
    }()
    static let bodyPhotoRoot: URL? = {
        let arguments = ProcessInfo.processInfo.arguments
        let prefix = "--ios-ui-body-photos="
        guard arguments.contains("--ios-ui-demo"), let argument = arguments.first(where: { $0.hasPrefix(prefix) }),
              let id = UUID(uuidString: String(argument.dropFirst(prefix.count))) else { return nil }
        return URL.temporaryDirectory.appendingPathComponent("nutri.ios-ui-body-photos-" + id.uuidString, isDirectory: true)
    }()

    @MainActor
    static func syntheticBodyPhoto() -> FeatureImage {
        .camera(UIGraphicsImageRenderer(size: CGSize(width: 24, height: 24)).pngData { context in
            UIColor.systemBlue.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 24, height: 24))
        })
    }

    override class func canInit(with request: URLRequest) -> Bool { request.url?.host == "nutri-ui-catalog.invalid" }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        do {
            if ProcessInfo.processInfo.arguments.contains("--ios-ui-catalog-offline") { throw URLError(.notConnectedToInternet) }
            guard let url = request.url, let method = request.httpMethod else { throw URLError(.badURL) }
            let table = url.lastPathComponent
            let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            let query = Dictionary(items.compactMap { item in item.value.map { (item.name, $0) } }, uniquingKeysWith: { _, last in last })
            let (status, data) = try Self.lock.withLock { () -> (Int, Data) in
                if let root = Self.bodyPhotoRoot, let response = try bodyPhotoResponse(method, url, query, root: root) {
                    return response
                }
                if let root = Self.journalRoot {
                    return try journalResponse(method, url, query, root: root)
                }
                let rows: [Record]
                switch (method, table) {
                case ("POST", "offline_mutation"): return try offlineResponse(fixture: &Self.fixture)
                case ("POST", "offline_body_capture"): return try offlineResponse(fixture: &Self.fixture, bodyCapture: true)
                case ("POST", _) where url.path.hasPrefix("/rest/v1/rpc/"):
                    let body = try JSONDecoder().decode(Record.self, from: requestBody())
                    let value = try Self.fixture.rpc(table, body)
                    return (200, try JSONEncoder().encode(value))
                case ("GET", _): rows = Self.fixture.read(table, query)
                case ("POST", "entries"):
                    let body = try JSONDecoder().decode(JSONValue.self, from: requestBody())
                    rows = Self.fixture.mutate(method, table, query: query, body: body)
                default: throw URLError(.unsupportedURL)
                }
                return (200, try JSONEncoder().encode(rows))
            }
            guard let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil,
                                                 headerFields: ["Content-Type": "application/json"]) else {
                throw URLError(.badServerResponse)
            }
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }

    private func journalResponse(_ method: String, _ url: URL, _ query: [String: String], root: URL) throws -> (Int, Data) {
        guard request.value(forHTTPHeaderField: "Authorization") == "Bearer " + Self.auth.access_token else {
            return (401, Data("{}".utf8))
        }
        let file = root.appendingPathComponent("fixture-entries.json")
        let bodyFile = root.appendingPathComponent("fixture-body.json")
        var fixture = Self.fixture
        if FileManager.default.fileExists(atPath: bodyFile.path) {
            fixture.restoreBodyCaptureState(try JSONDecoder().decode(DemoData.BodyCaptureState.self, from: Data(contentsOf: bodyFile)))
        }
        if FileManager.default.fileExists(atPath: file.path) {
            let saved = try JSONDecoder().decode([Record].self, from: Data(contentsOf: file))
            _ = fixture.mutate("POST", "entries", query: ["on_conflict": "id"], body: .array(saved.map(JSONValue.object)))
        }
        func persist() throws {
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try JSONEncoder().encode(fixture.read("entries", [:])).write(to: file, options: .atomic)
        }
        let table = url.lastPathComponent
        switch (method, url.path) {
        case ("POST", "/rest/v1/rpc/offline_body_capture"):
            let response = try offlineResponse(fixture: &fixture, bodyCapture: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try JSONEncoder().encode(fixture.bodyCaptureState).write(to: bodyFile, options: .atomic)
            return response
        case ("POST", "/rest/v1/rpc/offline_mutation"):
            let response = try offlineResponse(fixture: &fixture)
            try persist()
            try JSONEncoder().encode(fixture.bodyCaptureState).write(to: bodyFile, options: .atomic)
            return response
        case ("POST", "/rest/v1/entries"):
            let payload = try JSONDecoder().decode(JSONValue.self, from: requestBody())
            let id = payload.object?.text("id") ?? ""
            guard fixture.read("entries", ["id": "eq." + id]).isEmpty else {
                return (409, Data(#"{"code":"23505","message":"Duplicate entry"}"#.utf8))
            }
            let result = fixture.mutate(method, table, query: query, body: payload)
            try persist()
            return (200, try JSONEncoder().encode(result))
        case ("POST", "/rest/v1/rpc/reorder_entries"):
            let payload = try JSONDecoder().decode(Record.self, from: requestBody())
            guard Set(payload.keys) == ["p_day", "p_changes"],
                  payload.array("p_changes").allSatisfy({ value in
                      guard let change = value.object else { return false }
                      return change.number("sort_order") != nil && UUID(uuidString: change.text("id")) != nil
                          && Set(change.keys).isSubset(of: ["id", "sort_order", "meal_label_id"])
                  }) else {
                return (400, Data(#"{"message":"Invalid reorder payload"}"#.utf8))
            }
            _ = try fixture.rpc(table, payload)
            try persist()
            return (204, Data())
        case ("GET", _): return (200, try JSONEncoder().encode(fixture.read(table, query)))
        default: throw URLError(.unsupportedURL)
        }
    }

    private func offlineResponse(fixture: inout DemoData, bodyCapture: Bool = false) throws -> (Int, Data) {
        let request = try JSONDecoder().decode(Record.self, from: requestBody())
        let resource = request.text("p_resource")
        let result: JSONValue
        do {
            switch bodyCapture ? "body_capture" : request.text("p_kind") {
            case "body_capture": result = try fixture.rpc("offline_body_capture", request)
            case "rpc": result = try fixture.rpc(resource, request.object("p_body"))
            case let kind:
                var query = request.object("p_filter").compactMapValues(\.string)
                if let conflict = request["p_on_conflict"]?.string { query["on_conflict"] = conflict }
                if kind == "insert", resource == "entries" { query["on_conflict"] = "id" }
                let method = kind == "delete" ? "DELETE" : kind == "update" ? "PATCH" : "POST"
                result = .array(fixture.mutate(method, resource, query: query, body: request["p_body"]).map(JSONValue.object))
            }
        } catch let error as NutriError {
            let payload: Record = ["code": .string(error.code ?? "22023"), "message": .string(error.message)]
            return (409, try JSONEncoder().encode(payload))
        }
        let response: Record = ["value": result, "snapshots": .object([:])]
        return (200, try JSONEncoder().encode(response))
    }

    private struct BodyPhotoServer: Codable {
        var path = ""
        var bytes = Data()
        var stored = false
        var readBack = false
        var absentOnReadBack = false
        var referenceDay: String?

        static func load(_ file: URL) throws -> Self {
            guard FileManager.default.fileExists(atPath: file.path) else { return Self() }
            return try JSONDecoder().decode(Self.self, from: Data(contentsOf: file))
        }
    }

    static var bodyPhotoStatus: String {
        guard let root = bodyPhotoRoot,
              let state = try? BodyPhotoServer.load(root.appendingPathComponent("fixture-storage.json")),
              !state.path.isEmpty else { return "" }
        let hash = SHA256.hash(data: state.bytes).map { String(format: "%02x", $0) }.joined()
        let identity = state.path + " " + hash
        switch (state.stored, state.readBack, state.absentOnReadBack, state.referenceDay) {
        case (true, true, false, .some): return "linked " + identity
        case (false, true, true, .none): return "deleted " + identity
        case (true, false, false, .none): return "staged " + identity
        case (false, true, false, .some): return "removing " + identity
        default: return ""
        }
    }

    private func bodyPhotoResponse(_ method: String, _ url: URL, _ query: [String: String], root: URL) throws -> (Int, Data)? {
        let bucket = "/storage/v1/object"
        let isRow = url.path == "/rest/v1/body_metrics"
        guard isRow || url.path.hasPrefix(bucket + "/") else { return nil }
        let file = root.appendingPathComponent("fixture-storage.json")
        var state = try BodyPhotoServer.load(file)
        let loseAck = ProcessInfo.processInfo.arguments.contains("--ios-ui-body-photo-lose-ack")
        let ownerPrefix = Self.auth.user.id + "/"
        let upload = bucket + "/body-photos/"
        let download = bucket + "/authenticated/body-photos/"
        let info = bucket + "/info/body-photos/"
        func save() throws { try JSONEncoder().encode(state).write(to: file, options: .atomic) }
        func require(_ condition: Bool) throws {
            guard condition else { throw URLError(.cannotParseResponse) }
        }
        try require(request.value(forHTTPHeaderField: "Authorization") == "Bearer " + Self.auth.access_token)

        if method == "POST", url.path.hasPrefix(upload + ownerPrefix) {
            let path = String(url.path.dropFirst(upload.count))
            let bytes = try requestBody()
            try require(bytes.starts(with: [0xff, 0xd8]) && request.value(forHTTPHeaderField: "x-upsert") == nil)
            if !state.path.isEmpty {
                try require(path == state.path && bytes == state.bytes && state.stored)
                return (409, Data("{}".utf8))
            }
            state.path = path
            state.bytes = bytes
            state.stored = true
            try save()
            if loseAck { throw URLError(.networkConnectionLost) }
            return (200, Data("{}".utf8))
        }
        if method == "DELETE", url.path == bucket + "/body-photos" {
            let body = try JSONDecoder().decode([String: [String]].self, from: requestBody())
            try require(!state.path.isEmpty && body["prefixes"] == [state.path])
            state.stored = false
            try save()
            if loseAck { throw URLError(.networkConnectionLost) }
            return (200, Data("[]".utf8))
        }
        if method == "GET", !state.path.isEmpty, url.path == info + state.path {
            if loseAck { throw URLError(.networkConnectionLost) }
            if state.stored { return (200, Data("{}".utf8)) }
            state.absentOnReadBack = true
            try save()
            return (404, Data(#"{"message":"Object not found"}"#.utf8))
        }
        if method == "GET", state.stored, url.path == download + state.path {
            if let nonce = query["cacheNonce"], UUID(uuidString: nonce) != nil {
                state.readBack = true
                try save()
            }
            return (200, state.bytes)
        }
        guard isRow else { throw URLError(.unsupportedURL) }
        var demo = Self.fixture
        if let day = state.referenceDay {
            _ = demo.mutate("PATCH", "body_metrics", query: ["day": "eq." + day], body: .object(["photo_paths": .array([.string(state.path)])]))
        }
        if method == "GET" { return (200, try JSONEncoder().encode(demo.read("body_metrics", query))) }
        try require(method == "PATCH")
        let payload = try JSONDecoder().decode(JSONValue.self, from: requestBody())
        let paths = payload.object?.array("photo_paths")
        try require(state.stored ? state.readBack && paths == [.string(state.path)] : state.absentOnReadBack && paths == [])
        let rows = demo.mutate(method, "body_metrics", query: query, body: payload)
        if let row = rows.first {
            state.referenceDay = state.stored ? row.text("day") : nil
            try save()
        }
        return (200, try JSONEncoder().encode(rows))
    }

    private func requestBody() throws -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { throw URLError(.cannotDecodeContentData) }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        while true {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count < 0 { throw stream.streamError ?? URLError(.cannotDecodeContentData) }
            if count == 0 { return data }
            data.append(contentsOf: buffer.prefix(count))
        }
    }

    override func stopLoading() {}
}
#endif
#endif
