import SwiftUI
import UniformTypeIdentifiers

struct ConnectionDiagnosticsView: View {
    let snapshot: ConnectionDiagnosticSnapshot

    var body: some View {
        DisclosureGroup("连接阶段：\(snapshot.latest.stage.label)") {
            VStack(alignment: .leading, spacing: 8) {
                Text("\(snapshot.route.label) · 媒体 \(snapshot.latest.media.rawValue.uppercased())")
                if !snapshot.latest.recoveryAction.isEmpty {
                    Label(snapshot.latest.recoveryAction, systemImage: "wrench.and.screwdriver")
                        .fixedSize(horizontal: false, vertical: true)
                }
                ForEach(Array(snapshot.events.suffix(8).enumerated()), id: \.offset) { _, event in
                    Text("\(String(format: "%.1f", event.elapsedMilliseconds / 1_000)) 秒 · \(event.stage.label) · \(event.media.rawValue.uppercased())")
                        .monospacedDigit().fixedSize(horizontal: false, vertical: true)
                }
                Text("仅显示最近 8 项；完整的有界记录可在“权限与诊断”中导出。")
                    .foregroundStyle(.secondary)
            }.font(.caption).textSelection(.enabled)
        }
    }
}

private struct ConnectionDiagnosticDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    let data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        self.data = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

struct ConnectionDiagnosticExportButton: View {
    let report: () -> ConnectionDiagnosticReport
    @State private var document: ConnectionDiagnosticDocument?
    @State private var exporting = false
    @State private var result = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button("导出连接诊断…", systemImage: "square.and.arrow.up") {
                do {
                    document = ConnectionDiagnosticDocument(data: try report().jsonData())
                    result = ""
                    exporting = true
                } catch {
                    result = "无法生成诊断，请重新打开设置后重试。"
                }
            }
            Text("导出本次运行最近 16 个连接，每个最多 128 项。包含发现状态、连接阶段、相对耗时及恢复原因；不包含设备名称、地址、标识、邀请、证书或原始日志。")
                .font(.caption).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            if !result.isEmpty { Text(result).font(.caption).fixedSize(horizontal: false, vertical: true) }
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: .json,
                      defaultFilename: "DisplayWeave-connection-diagnostics") { outcome in
            switch outcome {
            case .success: result = "诊断已保存。"
            case .failure: result = "导出失败，请选择可写位置后重试。"
            }
        }
    }
}
