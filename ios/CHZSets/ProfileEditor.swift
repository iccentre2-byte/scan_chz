import SwiftUI

struct ProfileEditor: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var store: SetStore
    @State private var draft: SavedProfile
    @State private var rows: [Row]
    @State private var scan: Target?
    @State private var notice: String?

    private struct Row: Identifiable {
        var id = UUID()
        var gtin = ""
        var quantity = 1
    }

    private enum Target: Identifiable {
        case box
        case pack(UUID)

        var id: String {
            switch self {
            case .box: return "box"
            case .pack(let id): return id.uuidString
            }
        }
    }

    init(profile: SavedProfile) {
        _draft = State(initialValue: profile)
        _rows = State(initialValue: profile.value.template.expected.keys.sorted().map {
            Row(gtin: $0, quantity: profile.value.template.expected[$0] ?? 1)
        })
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Профиль") {
                    TextField("Название шаблона", text: $draft.value.title)
                    TextField("ИНН", text: $draft.value.inn).keyboardType(.numberPad)
                    Picker("Контур", selection: $draft.value.environment) {
                        Text("Реальный контур").tag("production")
                        Text("Песочница").tag("sandbox")
                    }
                }
                Section("Коробка набора") {
                    HStack {
                        TextField("GTIN коробки", text: $draft.value.template.setGtin).keyboardType(.numberPad)
                        Button { scan = .box } label: { Image(systemName: "qrcode.viewfinder") }
                            .accessibilityLabel("Считать GTIN коробки")
                    }
                }
                Section("Пачки в наборе") {
                    ForEach($rows) { $row in
                        VStack(alignment: .leading) {
                            HStack {
                                TextField("GTIN пачки", text: $row.gtin).keyboardType(.numberPad)
                                Button { scan = .pack(row.id) } label: { Image(systemName: "qrcode.viewfinder") }
                                    .accessibilityLabel("Считать GTIN пачки")
                            }
                            Stepper("Количество · \(row.quantity)", value: $row.quantity, in: 1...1000)
                        }
                    }
                    .onDelete { rows.remove(atOffsets: $0) }
                    Button("Добавить пачку", systemImage: "plus.circle") { rows.append(Row()) }
                        .disabled(rows.count >= 100)
                }
            }
            .navigationTitle("Шаблон набора")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Сохранить") { save() } }
            }
            .sheet(item: $scan) { target in
                QRInput(title: "GTIN из кода", types: [.dataMatrix, .qr]) { raw in
                    guard let gtin = GS1.profileGTIN(raw) else { throw SetError("В коде нет корректного GTIN.") }
                    switch target {
                    case .box: draft.value.template.setGtin = gtin
                    case .pack(let id):
                        if let index = rows.firstIndex(where: { $0.id == id }) { rows[index].gtin = gtin }
                    }
                }
            }
            .chzNotice($notice)
        }
    }

    private func save() {
        do {
            var composition: [String: Int] = [:]
            for row in rows {
                guard GS1.validGTIN(row.gtin), composition[row.gtin] == nil else {
                    throw SetError("Укажите корректный GTIN один раз. Количество задаётся рядом.")
                }
                composition[row.gtin] = row.quantity
            }
            draft.value.title = draft.value.title.trimmingCharacters(in: .whitespacesAndNewlines)
            draft.value.template.expected = composition
            try store.save(draft)
            dismiss()
        } catch { notice = error.localizedDescription }
    }
}
