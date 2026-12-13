import Shared
import SwiftUI

/// Picks the folder something is being moved into.
///
/// A flat list of full paths rather than a drill-down tree: a move usually goes to a folder the
/// user can already name ("照片/2024"), and making them walk there one screen at a time to say it
/// again is the slower half of the same answer. The indentation carries the hierarchy, so the
/// shape is still readable.
///
/// The root is offered explicitly because "move to the top of the drive" is a real destination and
/// an empty list would otherwise look like a dead end.
struct MoveDestinationPicker: View {
    let folders: [String]
    let selection: String
    let onPick: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var filter = ""

    private var visible: [String] {
        let needle = filter.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !needle.isEmpty else { return folders }
        return folders.filter { $0.lowercased().contains(needle) }
    }

    var body: some View {
        NavigationView {
            List {
                Section {
                    row(title: "驱动器根目录", path: "", depth: 0)
                }
                if !folders.isEmpty {
                    Section {
                        ForEach(visible, id: \.self) { path in
                            row(title: leaf(of: path), path: path, depth: depth(of: path))
                        }
                    } header: {
                        Text("文件夹")
                    } footer: {
                        Text("已经在那里面的文件会留在原处。")
                            .font(.caption2)
                    }
                }
            }
            .searchable(text: $filter, prompt: "搜索文件夹")
            .navigationTitle("移动到")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }

    private func row(title: String, path: String, depth: Int) -> some View {
        Button {
            onPick(path)
            dismiss()
        } label: {
            HStack(spacing: 8) {
                Image(systemName: path.isEmpty ? "externaldrive" : "folder")
                    .foregroundStyle(.secondary)
                Text(title)
                    .lineLimit(1)
                Spacer()
                if path == selection {
                    Image(systemName: "checkmark")
                        .foregroundStyle(Color.accentColor)
                }
            }
            .padding(.leading, CGFloat(depth) * 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func leaf(of path: String) -> String {
        guard let cut = path.lastIndex(of: "/") else { return path }
        return String(path[path.index(after: cut)...])
    }

    /// How deep the path sits, so the flat list still reads as a tree.
    private func depth(of path: String) -> Int {
        path.filter { $0 == "/" }.count
    }
}
