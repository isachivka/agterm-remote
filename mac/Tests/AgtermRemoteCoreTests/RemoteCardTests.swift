import Foundation
import Testing
@testable import AgtermRemoteCore

/// The card in the Notch Limits panel offers what the menu offers. While it is there the menu-bar icon is
/// not, so an action missing here is an action nobody can reach.
struct RemoteCardTests {
    private let phone = PairedPhone(fingerprint: "ab:cd", name: "Pixel 9")

    private func card(
        paired: Bool = true, address: String? = "studio-mac.example:8443", failure: String? = nil,
        agterm: Bool = true, login: Bool = true, sessions: VoiceCard.Sessions = .none,
    ) -> [String: Any] {
        RemoteCard(
            paired: paired ? [phone] : [], address: address, proven: paired ? Date(timeIntervalSince1970: 0) : nil,
            launchesAtLogin: login, bridge: .running(pid: 1), failure: failure, agtermIsRunning: agterm,
            voice: VoiceCard(status: "Off", configured: true, micIsOn: false, changing: false, sessions: sessions),
        ).json
    }

    private func flat(_ items: Any?) -> [[String: Any]] {
        (items as? [[String: Any]] ?? []).flatMap { [$0] + flat($0["items"]) }
    }

    private func labels(_ card: [String: Any]) -> [String] { flat(card["items"]).compactMap { $0["label"] as? String } }

    @Test func aPairedPhoneIsNamedAndVoiceIsThePill() throws {
        let card = card()
        #expect(card["status"] as? String == "Paired with Pixel 9")
        #expect(card["tone"] as? String == "ok")
        let items = try #require(card["items"] as? [[String: Any]])
        #expect(items.map { $0["label"] as? String } == ["Voice · Off", nil])
        #expect(labels(card).contains("studio-mac.example:8443"))
        #expect(labels(card).contains("Unpair Pixel 9"))
    }

    @Test func withoutAPhoneThePillIsTheNextStepAndVoiceStaysReachable() throws {
        let unpaired = card(paired: false)
        #expect(unpaired["status"] as? String == "No phone paired yet")
        #expect((unpaired["items"] as? [[String: Any]])?.first?["label"] as? String == "Pair a phone…")
        #expect(labels(unpaired).contains("Voice · Off"))

        let fresh = card(paired: false, address: nil)
        let pill = try #require((fresh["items"] as? [[String: Any]])?.first)
        #expect(pill["label"] as? String == "Settings…")
        #expect(pill["disabled"] as? Bool == false)
    }

    @Test func everyMenuActionIsOnTheCardAndComesBackAsItself() {
        for paired in [true, false] {
            let presses = flat(card(paired: paired)["items"])
                .compactMap { ($0["id"] as? String).flatMap(RemoteCard.press) }
            for action in MenuAction.allCases where paired || action != .unpair {
                #expect(presses.contains(.menu(action)), "\(action) cannot be reached, paired: \(paired)")
            }
            #expect(presses.contains(.toggleMic))
        }
    }

    /// The panel refuses a card with an id used twice, and then the card is not there at all.
    @Test func noIdIsUsedTwice() {
        let rows = [VoiceCard.Session(id: "1", group: "A", title: "checkout", reachable: true)]
        for paired in [true, false] {
            for address in ["studio-mac.example:8443", nil] {
                let ids = flat(card(paired: paired, address: address, sessions: .list(rows, selected: "1"))["items"])
                    .compactMap { $0["id"] as? String }
                #expect(Set(ids).count == ids.count)
            }
        }
    }

    @Test func troubleIsSaidOnTheLine() {
        #expect(card(failure: "address already in use\nmore")["status"] as? String == "address already in use")
        #expect(card(failure: "x")["tone"] as? String == "alert")
        #expect(card(agterm: false)["status"] as? String == "agterm is not running")
    }

    @Test func startAtLoginIsACheckmark() {
        for on in [true, false] {
            let item = flat(card(login: on)["items"]).first { $0["id"] as? String == MenuAction.startAtLogin.rawValue }
            #expect(item?["type"] as? String == "toggle")
            #expect(item?["on"] as? Bool == on)
            #expect(item?["label"] as? String == "Start at login")
        }
    }

    @Test func sessionsAreGroupedWithTheChosenOneChecked() {
        let rows = [
            VoiceCard.Session(id: "1", group: "shop", title: "checkout", reachable: true),
            VoiceCard.Session(id: "2", group: "docs", title: "guide", reachable: false),
            VoiceCard.Session(id: "3", group: "shop", title: "cart", reachable: true),
        ]
        let items = flat(card(sessions: .list(rows, selected: "1"))["items"])
        #expect(items.contains { $0["label"] as? String == "Session · checkout" })
        #expect(items.filter { ["shop", "docs"].contains($0["label"] as? String) }.count == 2)
        let toggles = items.filter { ($0["id"] as? String)?.hasPrefix("voice.session:") == true }
        #expect(toggles.filter { $0["on"] as? Bool == true }.map { $0["label"] as? String } == ["checkout"])
        #expect(toggles.first { $0["label"] as? String == "guide" }?["disabled"] as? Bool == true)
        #expect(RemoteCard.press("voice.session:3") == .session("3"))
    }
}
