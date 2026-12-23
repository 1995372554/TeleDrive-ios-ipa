import SwiftUI
import Shared

/// The settings tab. Everything that changes how this device behaves with the network, with
/// the keys, and with the files it keeps lives on one screen; the deeper screens open as
/// sheets from the rows below.
struct SettingsHubView: View {
    @EnvironmentObject private var model: AppModel

    @State private var showingEncryption = false
    @State private var showingProxy = false
    @State private var showingSaved = false
    @State private var showingUploads = false
    @State private var showingLogs = false
    @State private var logNote: String?
    @State private var showingLogShare = false
    @State private var logShareURL: URL?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 22) {
                TDTitle(text: "设置", lede: "加密、代理和存储，都只由这台手机决定。")
                accountCard
                encryptionSection
                networkSection
                storageSection
                diagnosticsSection
                footer
            }
            .padding(.horizontal, 20)
            .padding(.top, 6)
            .padding(.bottom, 28)
        }
        .background(TD.bg.ignoresSafeArea())
        .navigationBarHidden(true)
        .sheet(isPresented: $showingEncryption) {
            EncryptionSettingsView()
        }
        .sheet(isPresented: $showingProxy) {
            ProxySettingsView()
        }
        .sheet(isPresented: $showingSaved) {
            SavedFilesView()
        }
        .sheet(isPresented: $showingUploads) {
            UploadsView()
        }
        .sheet(isPresented: $showingLogs) {
            EngineLogSheet()
        }
        .sheet(isPresented: $showingLogShare) {
            if let logShareURL {
                LogShareView(url: logShareURL)
            }
        }
        .task {
            model.reloadSettings()
            model.reloadProxy()
            model.reloadProxyProfiles()
            model.reloadSaved()
            model.reloadUploadHistory()
        }
    }

    // MARK: - Derived values

    private var activeProfile: ProxyProfileSnapshot? {
        model.proxies.first { $0.active }
    }

    private var keyBackedUp: Bool { model.settings?.keyBackupCreated ?? false }

    private var backupSubtitle: String {
        keyBackedUp
            ? "已有备份；口令保护的备份放在频道里。"
            : "还没有备份。没有它，封条文件以后谁也打不开。"
    }

    private var proxySubtitle: String {
        if let profile = activeProfile {
            if profile.latencyMillis > 0 {
                var text = "当前：\(profile.label) · \(profile.latencyMillis) ms"
                if profile.bytesPerSecond > 0 {
                    text += " · \(ByteCountFormatter.string(fromByteCount: profile.bytesPerSecond, countStyle: .file))/s"
                }
                return text
            }
            return "当前：\(profile.label)"
        }
        return "直连 Telegram，没有使用代理"
    }

    private var savedTotalBytes: Int64 {
        model.savedFiles.reduce(0) { $0 + $1.sizeBytes }
    }

    // MARK: - Cards

    private var accountCard: some View {
        HStack(spacing: 12) {
            ZStack {
                Circle().fill(TD.primary).frame(width: 46, height: 46)
                Text("T")
                    .font(.system(size: 19, weight: .bold))
                    .foregroundStyle(.white)
            }
            VStack(alignment: .leading, spacing: 3) {
                Text("Telegram 账户")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(TD.text)
                Text("\(model.drives.count) 个驱动器 · 文件都在你自己的频道里")
                    .font(.system(size: 12))
                    .foregroundStyle(TD.muted)
            }
            Spacer(minLength: 6)
            TDPill(text: "已登录", tint: TD.success)
        }
        .tdCard(padding: 14)
    }

    private var encryptionSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "安全与加密")
            VStack(spacing: 0) {
                HStack(spacing: 12) {
                    TDIconBadge(systemName: "lock.fill", tint: TD.accent)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("上传前加封条")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(TD.text)
                        Text("本机加密成 TDE1 容器，导出仍是原文件。")
                            .font(.system(size: 12))
                            .foregroundStyle(TD.muted)
                    }
                    Spacer(minLength: 8)
                    Toggle("", isOn: Binding(
                        get: { model.settings?.encryptFiles ?? false },
                        set: { on in
                            model.setEncryptFiles(on) { message in
                                if let message { model.lastError = message }
                            }
                        }
                    ))
                    .labelsHidden()
                    .tint(TD.primary)
                }
                .padding(.vertical, 11)

                Divider().overlay(TD.line.opacity(0.6))

                Button {
                    showingEncryption = true
                } label: {
                    SettingsRow(
                        icon: "key.fill",
                        tint: TD.warning,
                        title: "密钥备份",
                        subtitle: backupSubtitle,
                        value: keyBackedUp ? "已创建" : "未创建",
                        showsChevron: true
                    )
                }
                .buttonStyle(.plain)
            }
            .tdCard(padding: 14)
        }
    }

    private var networkSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "网络")
            VStack(spacing: 0) {
                Button {
                    showingProxy = true
                } label: {
                    SettingsRow(
                        icon: "wifi",
                        tint: TD.primary,
                        title: "代理",
                        subtitle: proxySubtitle,
                        value: "\(model.proxies.count) 个",
                        showsChevron: true
                    )
                }
                .buttonStyle(.plain)

                Divider().overlay(TD.line.opacity(0.6))

                HStack(spacing: 12) {
                    TDIconBadge(systemName: "photo.on.rectangle.angled", tint: TD.primary)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("滑动时预取相邻照片")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(TD.text)
                        Text("只缓存前后各两张，打开时不预热。")
                            .font(.system(size: 12))
                            .foregroundStyle(TD.muted)
                    }
                    Spacer(minLength: 8)
                    Toggle("", isOn: Binding(
                        get: { model.settings?.prefetchNeighbors ?? true },
                        set: { on in
                            model.setPrefetchNeighbors(on) { message in
                                if let message { model.lastError = message }
                            }
                        }
                    ))
                    .labelsHidden()
                    .tint(TD.primary)
                }
                .padding(.vertical, 11)
            }
            .tdCard(padding: 14)
        }
    }

    private var storageSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "存储与回收")
            VStack(spacing: 0) {
                Button {
                    showingSaved = true
                } label: {
                    SettingsRow(
                        icon: "arrow.down.circle.fill",
                        tint: TD.primary,
                        title: "已下载到本机",
                        subtitle: "下载后自动解开封条，保存原文件。",
                        value: formatBytes(savedTotalBytes),
                        showsChevron: true
                    )
                }
                .buttonStyle(.plain)

                Divider().overlay(TD.line.opacity(0.6))

                Button {
                    showingUploads = true
                } label: {
                    SettingsRow(
                        icon: "arrow.up.circle.fill",
                        tint: TD.primary,
                        title: "上传任务",
                        subtitle: "这一台设备最近发出的上传。",
                        value: "\(model.uploads.count) 条",
                        showsChevron: true
                    )
                }
                .buttonStyle(.plain)
            }
            .tdCard(padding: 14)
        }
    }

    private var diagnosticsSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TDSectionHeader(title: "诊断与日志")
            VStack(spacing: 0) {
                Button {
                    showingLogs = true
                } label: {
                    SettingsRow(
                        icon: "doc.text.magnifyingglass",
                        tint: TD.primary,
                        title: "查看引擎日志",
                        subtitle: "这一台设备最近的日志尾巴，启动、上传和下载都记在这里。",
                        showsChevron: true
                    )
                }
                .buttonStyle(.plain)

                Divider().overlay(TD.line.opacity(0.6))

                Button {
                    model.exportLogs { path, error in
                        DispatchQueue.main.async {
                            logNote = path.map { "已导出：\($0)" } ?? (error ?? "导出失败")
                        }
                    }
                } label: {
                    SettingsRow(
                        icon: "square.and.arrow.up",
                        tint: TD.primary,
                        title: "导出日志到“文件”",
                        subtitle: logNote ?? "导出一个 .log 到「文件」App 的 TeleDrive 目录，方便分享。"
                    )
                }
                .buttonStyle(.plain)

                Divider().overlay(TD.line.opacity(0.6))

                Button {
                    model.exportLogs { path, error in
                        DispatchQueue.main.async {
                            if let path {
                                logShareURL = URL(fileURLWithPath: path)
                                showingLogShare = true
                            } else {
                                logNote = error ?? "导出失败"
                            }
                        }
                    }
                } label: {
                    SettingsRow(
                        icon: "square.and.arrow.up.on.square",
                        tint: TD.primary,
                        title: "分享日志文件",
                        subtitle: "把日志作为 .log 文件发给别人：系统分享面板里可以选微信、文件、隔空投送。"
                    )
                }
                .buttonStyle(.plain)
            }
            .tdCard(padding: 14)
        }
    }

    private var footer: some View {
        Text("TeleDrive " + Bundle.main.versionString)
            .font(.system(size: 11))
            .foregroundStyle(TD.muted.opacity(0.8))
            .frame(maxWidth: .infinity, alignment: .center)
            .padding(.top, 2)
    }
}

/// One labelled row inside a settings card. The trailing value and chevron are optional so the
/// same view serves toggle rows, navigation rows and plain information rows.
private struct SettingsRow: View {
    let icon: String
    let tint: Color
    let title: String
    var subtitle: String? = nil
    var value: String? = nil
    var showsChevron: Bool = false

    var body: some View {
        HStack(spacing: 12) {
            TDIconBadge(systemName: icon, tint: tint)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(TD.text)
                if let subtitle, !subtitle.isEmpty {
                    Text(subtitle)
                        .font(.system(size: 12))
                        .foregroundStyle(TD.muted)
                        .fixedSize(horizontal: false, vertical: true)
                        .multilineTextAlignment(.leading)
                }
            }
            Spacer(minLength: 8)
            if let value, !value.isEmpty {
                Text(value)
                    .font(.system(size: 13))
                    .foregroundStyle(TD.muted)
            }
            if showsChevron {
                Image(systemName: "chevron.right")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(TD.muted.opacity(0.5))
            }
        }
        .padding(.vertical, 11)
        .contentShape(Rectangle())
    }
}

/// The log viewer. A plain read-only tail: the file is capped on the Kotlin side, so there is no
/// point paging a whole dump into SwiftUI.
private struct EngineLogSheet: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var shareURL: URL?
    @State private var showingShare = false

    var body: some View {
        NavigationStack {
            ScrollView {
                Text(text.isEmpty ? "日志还没有内容。" : text)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(TD.text)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(14)
            }
            .background(TD.bg.ignoresSafeArea())
            .navigationTitle("引擎日志")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        model.exportLogs { path, _ in
                            DispatchQueue.main.async {
                                if let path {
                                    shareURL = URL(fileURLWithPath: path)
                                    showingShare = true
                                }
                            }
                        }
                    } label: {
                        Label("分享", systemImage: "square.and.arrow.up")
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .sheet(isPresented: $showingShare) {
                if let shareURL {
                    LogShareView(url: shareURL)
                }
            }
            .task { text = model.readLogTail() }
        }
    }
}

/// The system share sheet for an exported log file.
private struct LogShareView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
