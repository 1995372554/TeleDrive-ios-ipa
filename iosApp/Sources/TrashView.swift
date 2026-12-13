import SwiftUI
import Shared

/// The trash, as the desktop build has it: a file moves here instead of vanishing, it can be put
/// back, and the channel only loses it when it is deleted from this screen.
///
/// The list has no state of its own. The facade keeps trashed rows in memory alongside the live
/// ones and leaves them out of the files-changed event, so the drive list cannot show them while
/// this screen reads them straight from the model on every pass.
struct TrashView: View {
    let drive: DriveSnapshot

    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss

    /// The desktop default, and only a default: nothing is deleted until this screen is opened,
    /// because iOS has no background execution to run a sweep the user never sees.
    private let retentionDays: Int32 = 30

    @State private var pendingDelete: TrashEntrySnapshot?
    @State private var confirmingEmpty = false
    /// The folder waiting for a permanent-delete confirmation.
    @State private var pendingFolderDelete: TrashedFolderSnapshot?
    /// Folders the user opened to see what is inside them.
    @State private var expandedFolders: Set<String> = []

    private var entries: [TrashEntrySnapshot] {
        model.trashEntries(chatId: drive.chatId)
    }

    private var folders: [TrashedFolderSnapshot] {
        model.trashedFolders(chatId: drive.chatId)
    }

    /// Trashed files that belong to no trashed folder: those are the ones worth listing on their own,
    /// because the rest are already visible inside the folder that took them down with it.
    private var looseEntries: [TrashEntrySnapshot] {
        let covered = folders.map { $0.path }
        return entries.filter { entry in
            let path = entry.folderPath
            return !covered.contains { path == $0 || path.hasPrefix($0 + "/") }
        }
    }

    private func children(of folder: TrashedFolderSnapshot) -> [TrashEntrySnapshot] {
        entries.filter { entry in
            let path = entry.folderPath
            return path == folder.path || path.hasPrefix(folder.path + "/")
        }
    }

    var body: some View {
        List {
            if entries.isEmpty && folders.isEmpty {
                Text("回收站是空的。在驱动器里把文件移到回收站，它们会出现在这里。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                if !folders.isEmpty {
                    Section {
                        ForEach(folders, id: \.path) { folder in
                            folderRow(folder)
                        }
                    } header: {
                        Text("文件夹")
                    } footer: {
                        Text("展开可以看到里面的文件；恢复时整个文件夹连同文件一起回来。")
                            .font(.caption2)
                    }
                }
                if !looseEntries.isEmpty {
                Section {
                    ForEach(looseEntries, id: \.messageId) { entry in
                        row(entry)
                            .swipeActions(edge: .trailing) {
                                Button(role: .destructive) {
                                    pendingDelete = entry
                                } label: {
                                    Label("删除", systemImage: "trash.slash")
                                }
                                Button {
                                    restore(entry)
                                } label: {
                                    Label("恢复", systemImage: "arrow.uturn.backward")
                                }
                                .tint(Color.accentColor)
                            }
                    }
                } footer: {
                    Text("文件还在 Telegram 频道里，只是从列表里藏了起来，所以仍然占空间。超过 \(retentionDays) 天的会自动删除。")
                }
                }
            }
        }
        .navigationTitle("回收站")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("完成") { dismiss() }
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                Menu {
                    Button {
                        sweepExpired()
                    } label: {
                        Label("清理超过 \(retentionDays) 天的文件", systemImage: "clock.badge.xmark")
                    }
                    .disabled(entries.isEmpty)
                    Button(role: .destructive) {
                        confirmingEmpty = true
                    } label: {
                        Label("清空回收站", systemImage: "trash.slash")
                    }
                    .disabled(entries.isEmpty && folders.isEmpty)
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
            }
        }
        .task { sweepExpired() }
        .refreshable { sweepExpired() }
        .confirmationDialog(
            "清空回收站？",
            isPresented: $confirmingEmpty,
            titleVisibility: .visible
        ) {
            Button("全部删除", role: .destructive) {
                model.emptyTrash(chatId: drive.chatId) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把 \(entries.count) 个文件从 Telegram 频道里删掉，其他设备上也看不到，无法恢复。")
        }
        .confirmationDialog(
            pendingDelete.map { "永久删除“\($0.fileName)”？" } ?? "永久删除？",
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("永久删除", role: .destructive) {
                guard let entry = pendingDelete else { return }
                model.deleteFromTrash(chatId: drive.chatId, messageIds: [entry.messageId]) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把文件从 Telegram 频道里删掉，其他设备上也看不到，无法恢复。")
        }
        .confirmationDialog(
            pendingFolderDelete.map { "永久删除文件夹“\($0.name)”？" } ?? "永久删除文件夹？",
            isPresented: Binding(
                get: { pendingFolderDelete != nil },
                set: { if !$0 { pendingFolderDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("永久删除", role: .destructive) {
                guard let folder = pendingFolderDelete else { return }
                pendingFolderDelete = nil
                model.deleteFolderForever(chatId: drive.chatId, path: folder.path) { message in
                    if let message { model.lastError = message }
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("文件夹和其中的文件都会从 Telegram 频道里删掉，其他设备上也看不到。")
        }
    }

    /// A folder row that opens to show what went to the trash with it.
    ///
    /// The expansion is what makes the screen trustworthy: "3 个文件" is a claim, and the user
    /// deciding whether to restore or to delete is entitled to see which three before choosing.
    @ViewBuilder
    private func folderRow(_ folder: TrashedFolderSnapshot) -> some View {
        DisclosureGroup(
            isExpanded: Binding(
                get: { expandedFolders.contains(folder.path) },
                set: { open in
                    if open {
                        expandedFolders.insert(folder.path)
                    } else {
                        expandedFolders.remove(folder.path)
                    }
                }
            )
        ) {
            // The actions live inside the disclosure, not in its label: a button in a
            // DisclosureGroup label competes with the tap that expands it and usually loses.
            HStack(spacing: 12) {
                Button {
                    model.restoreFolder(chatId: drive.chatId, path: folder.path) { message in
                        if let message { model.lastError = message }
                    }
                } label: {
                    Label("恢复整个文件夹", systemImage: "arrow.uturn.backward")
                        .font(.caption)
                }
                .buttonStyle(.borderless)
                .tint(Color.accentColor)
                Button(role: .destructive) {
                    pendingFolderDelete = folder
                } label: {
                    Label("永久删除", systemImage: "trash.slash")
                        .font(.caption)
                }
                .buttonStyle(.borderless)
                .tint(Color.red)
            }
            let inside = children(of: folder)
            if inside.isEmpty {
                Text("这个文件夹是空的。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(inside, id: \.messageId) { entry in
                    HStack(spacing: 8) {
                        Image(systemName: entry.locked ? "lock.fill" : mimeSymbol(entry.mimeType))
                            .font(.caption)
                            .foregroundStyle(entry.locked ? Color.orange : Color.secondary)
                            .frame(width: 18)
                        Text(entry.fileName)
                            .font(.callout)
                            .lineLimit(1)
                        Spacer()
                        Text(formatBytes(entry.sizeBytes))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
            }
        } label: {
            HStack(spacing: 10) {
                Image(systemName: "folder")
                    .foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 2) {
                    Text(folder.name)
                        .lineLimit(1)
                    Text("\(folder.fileCount) 个文件 · \(formatBytes(folder.sizeBytes)) · 移到回收站 \(formatTime(folder.trashedAt))")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
            }
            .swipeActions(edge: .trailing) {
                Button(role: .destructive) {
                    pendingFolderDelete = folder
                } label: {
                    Label("永久删除", systemImage: "trash.slash")
                }
                Button {
                    model.restoreFolder(chatId: drive.chatId, path: folder.path) { message in
                        if let message { model.lastError = message }
                    }
                } label: {
                    Label("恢复", systemImage: "arrow.uturn.backward")
                }
                .tint(Color.accentColor)
            }
        }
    }

    private func row(_ entry: TrashEntrySnapshot) -> some View {
        HStack(spacing: 10) {
            Image(systemName: entry.locked ? "lock.fill" : mimeSymbol(entry.mimeType))
                .font(.body)
                .foregroundStyle(entry.locked ? Color.orange : Color.secondary)
                .frame(width: 24)
            VStack(alignment: .leading, spacing: 2) {
                Text(entry.fileName)
                    .lineLimit(1)
                Text(subtitle(entry))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            Spacer()
            // On the row, not only behind a swipe: the swipe exists, but a trash screen whose only
            // way back is a gesture the user has to discover is a screen that looks broken.
            Button {
                restore(entry)
            } label: {
                Label("恢复", systemImage: "arrow.uturn.backward")
                    .labelStyle(.titleAndIcon)
                    .font(.caption)
            }
            .buttonStyle(.borderless)
            .tint(Color.accentColor)
            Button(role: .destructive) {
                pendingDelete = entry
            } label: {
                Image(systemName: "trash.slash")
                    .font(.caption)
            }
            .buttonStyle(.borderless)
            .tint(Color.red)
        }
        .contentShape(Rectangle())
    }

    /// Where it came from, when it went, how big it is - the three things the desktop trash shows,
    /// in the order that answers "is this the one I want back".
    private func subtitle(_ entry: TrashEntrySnapshot) -> String {
        var parts: [String] = []
        if !entry.folderPath.isEmpty { parts.append(entry.folderPath) }
        parts.append("移到回收站 \(formatTime(entry.trashedAt))")
        parts.append(formatBytes(entry.sizeBytes))
        return parts.joined(separator: " · ")
    }

    private func restore(_ entry: TrashEntrySnapshot) {
        model.restoreFromTrash(chatId: drive.chatId, messageIds: [entry.messageId]) { message in
            if let message { model.lastError = message }
        }
    }

    private func sweepExpired() {
        model.clearExpiredTrash(chatId: drive.chatId, retentionDays: retentionDays) { _ in }
    }
}
