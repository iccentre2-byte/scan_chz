import SwiftUI

struct ProfileEditor: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var store: SetStore
    @State private var draft: SavedProfile
    @State private var rows: [Row]
    @State private var scan: Target?
    @State private var notice: String?
    @FocusState private var gtinFocus: Target?

    private struct Row: Identifiable {
        var id = UUID()
        var gtin = ""
        var quantity = 1
    }

    private enum Target: Identifiable, Hashable {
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
                            .focused($gtinFocus, equals: .box)
                            .onChange(of: draft.value.template.setGtin) { _, value in
                                if let formatted = pastedGTIN(value) { draft.value.template.setGtin = formatted }
                            }
                        scanButton(.box, label: "Считать GTIN коробки")
                    }
                }
                Section("Пачки в наборе") {
                    ForEach($rows) { $row in
                        VStack(alignment: .leading) {
                            HStack {
                                TextField("GTIN пачки", text: $row.gtin).keyboardType(.numberPad)
                                    .focused($gtinFocus, equals: .pack(row.id))
                                    .onChange(of: row.gtin) { _, value in
                                        if let formatted = pastedGTIN(value) { row.gtin = formatted }
                                    }
                                scanButton(.pack(row.id), label: "Считать GTIN пачки")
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
            .fullScreenCover(item: $scan) { target in
                QRInput(title: target == .box ? "Сканировать коробку" : "Сканировать пачку",
                        types: [.dataMatrix, .qr, .ean8, .ean13, .itf14, .code128], forProfile: true) { raw in
                    guard let gtin = GS1.profileGTIN(raw) else { throw SetError("Не удалось выделить GTIN. Наведите камеру на код ЧЗ или товарный штрихкод.") }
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

    private func scanButton(_ target: Target, label: String) -> some View {
        Button {
            gtinFocus = nil
            scan = target
        } label: {
            Label("Сканировать", systemImage: "qrcode.viewfinder")
                .frame(minHeight: 44)
        }
        .buttonStyle(.borderless)
        .accessibilityLabel(label)
    }

    private func pastedGTIN(_ value: String) -> String? {
        // Leave incomplete numeric input alone so that typing 14 digits is always possible.
        guard value.utf8.count > 14 || value.utf8.contains(where: { !(48...57).contains($0) }) else { return nil }
        return GS1.profileGTIN(value)
    }

    private func save() {
        do {
            guard let box = GS1.profileGTIN(draft.value.template.setGtin) else { throw SetError("Проверьте GTIN коробки.") }
            var composition: [String: Int] = [:]
            for row in rows {
                guard let gtin = GS1.profileGTIN(row.gtin), composition[gtin] == nil else {
                    throw SetError("Укажите корректный GTIN один раз. Количество задаётся рядом.")
                }
                composition[gtin] = row.quantity
            }
            draft.value.title = draft.value.title.trimmingCharacters(in: .whitespacesAndNewlines)
            draft.value.template.setGtin = box
            draft.value.template.expected = composition
            try store.save(draft)
            dismiss()
        } catch { notice = error.localizedDescription }
    }
}
