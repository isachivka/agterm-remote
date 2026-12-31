import Foundation

/// This app as one line in the Notch Limits panel, as a value, so its reachability can be tested the way
/// the menu's is. The wire format: https://github.com/isachivka/notch-limits/blob/main/docs/api.md
public struct RemoteCard: Sendable {
    public var paired: [PairedPhone]
    /// What the phone dials, and when a phone last paired through it.
    public var address: String?
    public var proven: Date?
    public var launchesAtLogin: Bool
    public var bridge: BridgeState
    public var failure: String?
    public var agtermIsRunning: Bool
    public var voice: VoiceCard
    public var implemented: Set<MenuAction>

    public init(
        paired: [PairedPhone], address: String?, proven: Date?, launchesAtLogin: Bool, bridge: BridgeState,
        failure: String?, agtermIsRunning: Bool, voice: VoiceCard,
        implemented: Set<MenuAction> = Set(MenuAction.allCases),
    ) {
        self.paired = paired
        self.address = address
        self.proven = proven
        self.launchesAtLogin = launchesAtLogin
        self.bridge = bridge
        self.failure = failure
        self.agtermIsRunning = agtermIsRunning
        self.voice = voice
        self.implemented = implemented
    }

    /// The panel sorts lines by id, and this one goes under the English wall.
    public static let id = "remote"

    /// The pill repeats an action of the "…" menu, and the panel wants every id once.
    private static let pill = "pill:"

    /// What an `action` from the panel asks for.
    public enum Press: Equatable, Sendable {
        case menu(MenuAction)
        case toggleMic
        case session(String)
    }

    public static func press(_ item: String) -> Press? {
        if item == VoiceCard.mic { return .toggleMic }
        if item.hasPrefix(VoiceCard.session) { return .session(String(item.dropFirst(VoiceCard.session.count))) }
        let name = item.hasPrefix(pill) ? String(item.dropFirst(pill.count)) : item
        return MenuAction(rawValue: name).map(Press.menu)
    }

    /// The `card` object.
    public var json: [String: Any] {
        let (status, tone) = statusAndTone
        return [
            "id": Self.id, "title": "Agterm Remote", "icon": "terminal", "line": true,
            "status": status, "tone": tone, "items": [pill, ["type": "menu", "items": more]],
        ]
    }

    private var statusAndTone: (String, String) {
        if let failure { return (Self.oneLine(failure), "alert") }
        if !agtermIsRunning { return ("agterm is not running", "warn") }
        if let phone = paired.last { return ("Paired with \(MenuModel.describe(phone))", "ok") }
        return ("No phone paired yet", "idle")
    }

    private var actions: [MenuItem] {
        MenuModel.items(
            paired: paired, hasAddress: address != nil, launchesAtLogin: launchesAtLogin,
            bridge: bridge, implemented: implemented)
    }

    /// Voice once a phone is paired; until then, the next step of getting one paired.
    private var pill: [String: Any] {
        guard paired.isEmpty else { return voice.menu }
        let next: MenuAction = address == nil ? .setUp : .pairPhone
        var button = Self.button(actions.first { $0.action == next }!)
        button["id"] = Self.pill + next.rawValue
        button["primary"] = true
        return button
    }

    private var more: [[String: Any]] {
        var items: [[String: Any]] = []
        if let failure { items += [Self.text(Self.oneLine(failure)), Self.divider] }
        if !agtermIsRunning {
            items += [Self.text("agterm is not running — a phone can connect but has nothing to drive"), Self.divider]
        }
        if let address {
            let when = proven.map { "Paired \($0.formatted(date: .abbreviated, time: .shortened))" }
            items += [Self.text(address), Self.text(when ?? "Unproven: no phone has paired through it"), Self.divider]
        }
        if paired.isEmpty { items += [voice.menu, Self.divider] }
        for item in actions {
            if item.action == .startAtLogin {
                items += [Self.divider, [
                    "type": "toggle", "id": item.action.rawValue, "label": MenuModel.startLaunching,
                    "on": launchesAtLogin, "disabled": !item.enabled,
                ]]
            } else {
                items.append(Self.button(item))
            }
        }
        return items
    }

    private static var divider: [String: Any] { ["type": "divider"] }
    private static func text(_ label: String) -> [String: Any] { ["type": "text", "label": label] }
    private static func button(_ item: MenuItem) -> [String: Any] {
        ["type": "button", "id": item.action.rawValue, "label": item.title, "disabled": !item.enabled]
    }

    private static func oneLine(_ sentence: String) -> String {
        let first = sentence.split(separator: "\n").first.map(String.init) ?? sentence
        return first.count > 90 ? String(first.prefix(89)) + "…" : first
    }
}

/// The voice half of the card: what the menu bar's Voice submenu offers.
public struct VoiceCard: Equatable, Sendable {
    public struct Session: Equatable, Sendable {
        public let id, group, title: String
        /// Whether the session's agent can be reached.
        public let reachable: Bool

        public init(id: String, group: String, title: String, reachable: Bool) {
            self.id = id
            self.group = group
            self.title = title
            self.reachable = reachable
        }
    }

    public enum Sessions: Equatable, Sendable {
        /// This voice profile does not choose a session.
        case none
        case loading
        case unreadable
        case list([Session], selected: String?)
    }

    public var status: String
    public var configured: Bool
    public var micIsOn: Bool
    /// Between a press and the microphone's answer to it.
    public var changing: Bool
    public var sessions: Sessions

    public init(status: String, configured: Bool, micIsOn: Bool, changing: Bool, sessions: Sessions) {
        self.status = status
        self.configured = configured
        self.micIsOn = micIsOn
        self.changing = changing
        self.sessions = sessions
    }

    static let mic = "voice.mic"
    static let session = "voice.session:"

    var menu: [String: Any] {
        ["type": "menu", "label": "Voice · \(status)", "items": items]
    }

    private var items: [[String: Any]] {
        guard configured else { return [["type": "text", "label": "Voice profile not configured"]] }
        let mic: [String: Any] = [
            "type": "button", "id": Self.mic,
            "label": micIsOn ? "Turn Off Mac Mic" : "Turn On Mac Mic", "disabled": changing,
        ]
        switch sessions {
        case .none: return [mic]
        case .loading: return [["type": "text", "label": "Loading sessions…"], mic]
        case .unreadable: return [["type": "text", "label": "Cannot read agterm or Mailbox"], mic]
        case .list(let rows, let selected): return [picker(rows, selected), mic]
        }
    }

    private func picker(_ rows: [Session], _ selected: String?) -> [String: Any] {
        var label = "Session"
        if let current = rows.first(where: { $0.id == selected }) {
            label += " · \(current.title.prefix(36))" + (current.reachable ? "" : " (offline)")
        } else if selected != nil {
            label += " · unavailable"
        }
        var groups: [String] = []
        for row in rows where !groups.contains(row.group) { groups.append(row.group) }
        let menus: [[String: Any]] = groups.map { group in
            ["type": "menu", "label": group, "items": rows.filter { $0.group == group }.map { row in
                [
                    "type": "toggle", "id": Self.session + row.id, "on": row.id == selected,
                    "label": row.title.count > 55 ? row.title.prefix(54) + "…" : row.title,
                    "disabled": !row.reachable,
                ] as [String: Any]
            }]
        }
        return ["type": "menu", "label": label, "items": menus.isEmpty
            ? [["type": "text", "label": "No sessions available"]] : menus]
    }
}
