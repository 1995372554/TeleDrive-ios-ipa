import SwiftUI

/// Colours and small building blocks shared by the redesigned screens.
///
/// The values mirror `design/teledrive-app/tokens.css` so the shipped UI and the design
/// sheets stay in step: a cool paper background, white cards, one cobalt action colour,
/// and a dark ink gradient for the ledger block.
enum TD {
    static let bg = Color(hex: 0xF1F4FA)
    static let surface = Color(hex: 0xFFFFFF)
    static let surface2 = Color(hex: 0xE7EDF6)
    static let text = Color(hex: 0x0E1626)
    static let muted = Color(hex: 0x586A83)
    static let line = Color(hex: 0xD7E0EE)
    static let primary = Color(hex: 0x2454DB)
    static let accent = Color(hex: 0x8A4F0E)
    static let success = Color(hex: 0x0F6B47)
    static let warning = Color(hex: 0xB97C10)
    static let danger = Color(hex: 0xA62B1C)
    static let ink = Color(hex: 0x0C1A33)
    static let ink2 = Color(hex: 0x17305A)
    static let onInk = Color(hex: 0xEFF4FF)
    static let onInkMuted = Color(hex: 0xA5B8D8)

    static let ledgerGradient = LinearGradient(
        colors: [Color(hex: 0x0B1930), Color(hex: 0x12294F), Color(hex: 0x1A3A6C)],
        startPoint: .topLeading,
        endPoint: .bottomTrailing
    )

    static let cardShadow = Color(hex: 0x0C1A33).opacity(0.06)
}

extension Color {
    init(hex: UInt32, alpha: Double = 1) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255,
            opacity: alpha
        )
    }
}

/// A white rounded surface. Cards carry the whole layout, so the padding and the shadow live
/// here once instead of at every call site.
private struct TDCard: ViewModifier {
    var padding: CGFloat = 16
    var radius: CGFloat = 18

    func body(content: Content) -> some View {
        content
            .padding(padding)
            .background(TD.surface, in: RoundedRectangle(cornerRadius: radius, style: .continuous))
            .shadow(color: TD.cardShadow, radius: 10, x: 0, y: 4)
    }
}

extension View {
    func tdCard(padding: CGFloat = 16, radius: CGFloat = 18) -> some View {
        modifier(TDCard(padding: padding, radius: radius))
    }
}

/// The tinted square that sits left of a settings row label.
struct TDIconBadge: View {
    let systemName: String
    var tint: Color = TD.primary
    var size: CGFloat = 34

    var body: some View {
        Image(systemName: systemName)
            .font(.system(size: 14, weight: .semibold))
            .foregroundStyle(tint)
            .frame(width: size, height: size)
            .background(tint.opacity(0.10), in: RoundedRectangle(cornerRadius: size * 0.32, style: .continuous))
    }
}

/// Small status capsule, e.g. 当前 / 在线 / 带封条.
struct TDPill: View {
    let text: String
    var tint: Color = TD.primary
    var filled: Bool = false

    var body: some View {
        Text(text)
            .font(.system(size: 10, weight: .bold))
            .foregroundStyle(filled ? Color.white : tint)
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(
                Capsule().fill(filled ? tint : tint.opacity(0.10))
            )
    }
}

/// Section heading with an optional trailing text button.
struct TDSectionHeader: View {
    let title: String
    var actionTitle: String? = nil
    var action: (() -> Void)? = nil

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(title)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(TD.muted)
            Spacer()
            if let actionTitle, let action {
                Button(actionTitle, action: action)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(TD.primary)
                    .buttonStyle(.plain)
            }
        }
    }
}

/// The big 30pt page title used at the root of each tab.
struct TDTitle: View {
    let text: String
    let lede: String

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(text)
                .font(.system(size: 30, weight: .bold))
                .foregroundStyle(TD.text)
            Text(lede)
                .font(.system(size: 13))
                .foregroundStyle(TD.muted)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// The Telegram mark: white paper plane on the cobalt gradient tile.
struct TDBrandMark: View {
    var size: CGFloat = 34

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: size * 0.30, style: .continuous)
                .fill(
                    LinearGradient(
                        colors: [Color(hex: 0x3E74F2), Color(hex: 0x1A3FAE)],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                )
                .frame(width: size, height: size)
            Image(systemName: "paperplane.fill")
                .font(.system(size: size * 0.44, weight: .bold))
                .foregroundStyle(.white)
                .rotationEffect(.degrees(-8))
        }
        .accessibilityHidden(true)
    }
}
