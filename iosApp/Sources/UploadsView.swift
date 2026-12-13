import SwiftUI
import Shared

/// Everything about getting files *into* Telegram, in one place.
///
/// Uploads used to be three rows wedged on top of the file list: the moment they finished they
/// vanished, a failure left nothing behind, and progress was a bar with no number on it. This is
/// the screen that has the numbers - percent, speed, time left - keeps the failures so they can be
/// retried after a relaunch, and lists what already went out.
struct UploadsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var showingClearHistory = false

    private var active: [UploadSnapshot] {
        model.uploads.filter { $0.isUploading || $0.state.name == "QUEUED" }
    }

    private var failed: [UploadRecord] {
        model.uploadRecords.filter { $0.state == "FAILED" || $0.state == "CANCELLED" }
    }

    private var finished: [UploadRecord] {
        model.uploadRecords.filter { $0.state == "COMPLETED" }
    }

    var body: some View {
        NavigationStack {
            List {
                if active.isEmpty && model.uploadRecords.isEmpty {
                    Section {
                        Text("还没有上传任务。")
                            .foregroundStyle(.secondary)
                    }
                }
                if !active.isEmpty {
                    Section("正在上传") {
                        ForEach(active, id: \.localId) { upload in
                            LiveUploadRow(upload: upload)
                        }
                    }
                }
                if !failed.isEmpty {
                    Section {
                        ForEach(failed, id: \.localId) { record in
                            FailedUploadRow(record: record)
                        }
                    } header: {
                        Text("失败的（\(failed.count)）")
                    } footer: {
                        Text("失败记录会一直保留，重新启动应用后也能继续重试。原文件被清理掉的会提示重新选择。")
                            .font(.caption2)
                    }
                }
                if !finished.isEmpty {
                    Section("已完成") {
                        ForEach(finished, id: \.localId) { record in
                            FinishedUploadRow(record: record)
                        }
                    }
                }
            }
            .navigationTitle("上传")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button("完成") { dismiss() }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        showingClearHistory = true
                    } label: {
                        Image(systemName: "trash")
                    }
                    .disabled(model.uploadRecords.isEmpty)
                }
            }
            .confirmationDialog("清除上传历史？", isPresented: $showingClearHistory, titleVisibility: .visible) {
                Button("清除", role: .destructive) {
                    model.clearUploadHistory { message in
                        if let message { model.lastError = message }
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("只清掉这份记录，Telegram 里的文件不会被删除。正在上传的任务不受影响。")
            }
            .onAppear { model.reloadUploadHistory() }
        }
    }
}

/// A transfer still running, with the numbers that make a bar readable.
private struct LiveUploadRow: View {
    let upload: UploadSnapshot
    @EnvironmentObject private var model: AppModel

    /// Sampled locally: TDLib reports bytes, not a rate, and a rate derived from the total elapsed
    /// time is wrong the moment the connection stalls and recovers.
    @State private var lastBytes: Int64 = 0
    @State private var lastAt = Date()
    @State private var speed: Double = 0

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(upload.fileName)
                    .lineLimit(1)
                Spacer()
                Text(percentText)
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            ProgressView(value: upload.fraction)
            HStack(spacing: 8) {
                Text(detailText)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 2)
        .onChange(of: upload.transferredBytes) { bytes in
            let now = Date()
            let elapsed = now.timeIntervalSince(lastAt)
            // Half a second between samples: TDLib emits far more often than a person can read, and
            // an instantaneous rate from two adjacent reports jumps between absurd numbers.
            guard elapsed >= 0.5 else { return }
            let delta = Double(bytes - lastBytes)
            if delta > 0 { speed = delta / elapsed }
            lastBytes = bytes
            lastAt = now
        }
    }

    private var percentText: String {
        guard upload.totalBytes > 0 else { return "" }
        return "\(Int((upload.fraction * 100).rounded()))%"
    }

    private var detailText: String {
        let done = formatBytes(upload.transferredBytes)
        let total = upload.totalBytes > 0 ? formatBytes(upload.totalBytes) : "大小未知"
        guard speed > 0, upload.totalBytes > upload.transferredBytes else {
            return "\(done) / \(total)"
        }
        let left = Double(upload.totalBytes - upload.transferredBytes) / speed
        return "\(done) / \(total) · \(formatBytes(Int64(speed)))/s · 约剩 \(formatDuration(left))"
    }
}

/// A failure that outlived the screen it happened on.
private struct FailedUploadRow: View {
    let record: UploadRecord
    @EnvironmentObject private var model: AppModel
    @State private var busy = false

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .foregroundStyle(.orange)
                    .font(.caption)
                Text(record.fileName).lineLimit(1)
                Spacer()
                if busy {
                    ProgressView()
                } else {
                    Button("重试") {
                        busy = true
                        model.retryRecorded(record) { message in
                            busy = false
                            if let message { model.lastError = message }
                        }
                    }
                    .font(.caption)
                    .buttonStyle(.borderless)
                }
            }
            Text(record.message.isEmpty ? "上次没有上传成功" : record.message)
                .font(.caption2)
                .foregroundStyle(.secondary)
                .lineLimit(2)
            Text("\(formatBytes(record.sizeBytes)) · \(formatTime(record.finishedAtSeconds))")
                .font(.caption2)
                .foregroundStyle(.tertiary)
        }
        .padding(.vertical, 2)
        .swipeActions {
            Button(role: .destructive) {
                model.dismissRecord(record)
            } label: {
                Label("移除记录", systemImage: "trash")
            }
        }
    }
}

private struct FinishedUploadRow: View {
    let record: UploadRecord
    @EnvironmentObject private var model: AppModel

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "checkmark.circle.fill")
                .foregroundStyle(.green)
                .font(.caption)
            VStack(alignment: .leading, spacing: 2) {
                Text(record.fileName).lineLimit(1)
                Text("\(formatBytes(record.sizeBytes)) · \(formatTime(record.finishedAtSeconds))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 2)
        .swipeActions {
            Button(role: .destructive) {
                model.dismissRecord(record)
            } label: {
                Label("移除记录", systemImage: "trash")
            }
        }
    }
}

// MARK: - formatting

/// Bytes as a person reads them. Binary units, matching what the file sizes in Telegram say.
func formatBytes(_ bytes: Int64) -> String {
    guard bytes > 0 else { return "0 B" }
    let units = ["B", "KB", "MB", "GB", "TB"]
    var value = Double(bytes)
    var index = 0
    while value >= 1024, index < units.count - 1 {
        value /= 1024
        index += 1
    }
    if index == 0 { return "\(Int(value)) B" }
    return String(format: "%.1f %@", value, units[index])
}

/// A short duration: "12 秒", "3 分 20 秒", "1 小时 5 分".
func formatDuration(_ seconds: Double) -> String {
    let total = Int(seconds.rounded())
    if total < 60 { return "\(total) 秒" }
    if total < 3600 { return "\(total / 60) 分 \(total % 60) 秒" }
    return "\(total / 3600) 小时 \((total % 3600) / 60) 分"
}

/// Seconds since the epoch, as a local date and time.
func formatTime(_ epochSeconds: Int64) -> String {
    guard epochSeconds > 0 else { return "" }
    let date = Date(timeIntervalSince1970: TimeInterval(epochSeconds))
    let formatter = DateFormatter()
    formatter.dateFormat = "MM-dd HH:mm"
    return formatter.string(from: date)
}
