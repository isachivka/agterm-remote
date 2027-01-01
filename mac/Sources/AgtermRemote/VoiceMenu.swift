import AgtermRemoteCore
import AppKit
import AVFoundation

struct Settings: Decodable {
    var config: String?
    var mailbox: String?
    var setup: String?
}

struct Destination: Decodable {
    let group, title, id: String
    let peer, name: String?
}

struct Selection: Codable {
    var session: String?
    var bindings: [String: Binding]?
    struct Binding: Codable {
        let pid: Int
        let id: String
    }
}

@MainActor
final class VoiceMenu: NSObject, NSMenuDelegate {
    let folder = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent(".config/agterm-voice")
    weak var entry: NSMenuItem?
    var worker: Process? { didSet { onChange() } }
    var changing = false { didSet { onChange() } }
    /// Something the panel's card says about voice may have moved.
    var onChange: () -> Void = {}
    /// The last catalogue read for the card, and whether one was read at all.
    private var catalogue: [Destination]?
    private var catalogueWasRead = false
    private var catalogueTimer: Timer?
    var quitting = false
    var status = "Off" { didSet { onChange() } }
    var address = ""
    var output: Pipe?
    var buffer = Data()

    func attach(to parent: NSMenu) {
        let line = parent.addItem(withTitle: "Voice · " + status, action: nil, keyEquivalent: "")
        let menu = NSMenu(title: "Voice")
        menu.delegate = self
        menu.autoenablesItems = false
        line.submenu = menu
        entry = line
        parent.addItem(.separator())
    }

    func show(_ text: String, _ symbol: String) {
        status = text
        entry?.title = "Voice · " + text
        entry?.image = NSImage(systemSymbolName: symbol, accessibilityDescription: text)
        // Only lifecycle labels are persisted. No audio, transcripts, or addresses.
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try? text.write(to: folder.appendingPathComponent("menu.status"), atomically: true, encoding: .utf8)
    }

    func settings() throws -> Settings {
        let file = folder.appendingPathComponent("menu.json")
        guard FileManager.default.fileExists(atPath: file.path) else { return Settings() }
        return try JSONDecoder().decode(Settings.self, from: Data(contentsOf: file))
    }

    func profile(_ settings: Settings) -> URL {
        folder.appendingPathComponent(settings.config ?? "config.toml")
            .deletingPathExtension().appendingPathExtension("agterm.json")
    }

    func selection(_ path: URL) throws -> Selection {
        guard FileManager.default.fileExists(atPath: path.path) else { return Selection() }
        return try JSONDecoder().decode(Selection.self, from: Data(contentsOf: path))
    }

    nonisolated func configure(_ proc: Process) {
        let home = FileManager.default.homeDirectoryForCurrentUser.path
        var env = ProcessInfo.processInfo.environment
        env["PATH"] = "\(home)/.local/bin:/opt/homebrew/bin:/usr/local/bin:/Applications/agterm.app/Contents/MacOS:/usr/bin:/bin:/usr/sbin:/sbin"
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        proc.environment = env
        proc.currentDirectoryURL = Bundle.main.resourceURL!.appendingPathComponent("speech")
        proc.executableURL = Bundle.main.resourceURL!.appendingPathComponent("agterm-remote-bridge")
        proc.standardInput = FileHandle.nullDevice
        proc.standardError = FileHandle.nullDevice
    }

    nonisolated func listSessions(_ path: URL) throws -> [Destination] {
        let p = Process()
        configure(p)
        p.arguments = ["voice-catalog", path.path]
        let pipe = Pipe()
        p.standardOutput = pipe
        try p.run()
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return try JSONDecoder().decode([Destination].self, from: data)
    }

    func fill(_ menu: NSMenu, rows: [Destination], selected: String?, path: URL) {
        menu.removeAllItems()
        var groups = [String: NSMenuItem]()
        for row in rows {
            if groups[row.group] == nil {
                let group = NSMenuItem(title: row.group, action: nil, keyEquivalent: "")
                let children = NSMenu(title: row.group)
                children.autoenablesItems = false
                group.submenu = children
                groups[row.group] = group
                menu.addItem(group)
            }
            let group = groups[row.group]!
            let label = row.title.count > 55 ? String(row.title.prefix(54)) + "…" : row.title
            let entry = NSMenuItem(title: label, action: #selector(choose(_:)), keyEquivalent: "")
            entry.representedObject = (path, row.id)
            entry.target = self
            entry.isEnabled = row.peer != nil
            entry.toolTip = row.name.map { "Left pane · " + $0 } ?? "No reachable Mailbox peer in the left pane"
            if row.id == selected {
                entry.state = .on
                group.state = .on
            }
            group.submenu?.addItem(entry)
        }
        if rows.isEmpty {
            menu.addItem(withTitle: "No sessions available", action: nil, keyEquivalent: "").isEnabled = false
        }
    }

    func sessionMenu(_ parent: NSMenu, _ settings: Settings) {
        let path = profile(settings)
        let entry = parent.addItem(withTitle: "Session", action: nil, keyEquivalent: "")
        let menu = NSMenu(title: "Session")
        menu.autoenablesItems = false
        entry.submenu = menu
        menu.addItem(withTitle: "Loading sessions…", action: nil, keyEquivalent: "").isEnabled = false
        Task { @MainActor in
            let rows = await Task.detached { try? self.listSessions(path) }.value
            do {
                guard let rows, let saved = try? self.selection(path) else {
                    menu.item(at: 0)?.title = "Cannot read agterm or Mailbox"
                    return
                }
                let current = rows.first { $0.id == saved.session }
                if let current {
                    entry.title = "Session · " + String(current.title.prefix(36))
                    if current.peer == nil { entry.title += " (offline)" }
                } else if saved.session != nil { entry.title = "Session · unavailable" }
                self.fill(menu, rows: rows, selected: saved.session, path: path)
            }
        }
    }

    @objc func choose(_ entry: NSMenuItem) {
        guard let (path, id) = entry.representedObject as? (URL, String) else { return }
        choose(id, in: path)
    }

    func choose(session id: String) {
        guard let settings = try? settings() else { return }
        choose(id, in: profile(settings))
        onChange()
    }

    /// **The panel does not say when somebody opens a menu**, so the sessions are read ahead of that while
    /// the card is in it, and not at all otherwise: each read starts the bridge's catalogue command.
    func keepCatalogue(_ on: Bool) {
        catalogueTimer?.invalidate()
        catalogueTimer = nil
        guard on else { return }
        readCatalogue()
        let timer = Timer(timeInterval: 30, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.readCatalogue() }
        }
        RunLoop.main.add(timer, forMode: .common)
        catalogueTimer = timer
    }

    private func readCatalogue() {
        guard let settings = try? settings(), settings.setup == "agterm" else { return }
        let path = profile(settings)
        Task { @MainActor in
            catalogue = await Task.detached { try? self.listSessions(path) }.value
            catalogueWasRead = true
            onChange()
        }
    }

    var card: VoiceCard {
        let settings = try? settings()
        let config = settings.map { folder.appendingPathComponent($0.config ?? "config.toml").path }
        var sessions = VoiceCard.Sessions.none
        if let settings, settings.setup == "agterm" {
            if let catalogue, let saved = try? selection(profile(settings)) {
                sessions = .list(catalogue.map {
                    .init(id: $0.id, group: $0.group, title: $0.title, reachable: $0.peer != nil)
                }, selected: saved.session)
            } else {
                sessions = catalogueWasRead ? .unreadable : .loading
            }
        }
        return VoiceCard(
            status: status, configured: config.map(FileManager.default.fileExists) ?? false,
            micIsOn: worker != nil, changing: changing, sessions: sessions)
    }

    private func choose(_ id: String, in path: URL) {
        do {
            var saved = try selection(path)
            saved.session = id
            try JSONEncoder().encode(saved).write(to: path, options: .atomic)
        } catch {
            show("Could not save destination", "exclamationmark.triangle")
        }
    }

    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        guard let settings = try? settings(),
              FileManager.default.fileExists(atPath: folder.appendingPathComponent(settings.config ?? "config.toml").path) else {
            menu.addItem(withTitle: "Voice profile not configured", action: nil, keyEquivalent: "").isEnabled = false
            return
        }
        if settings.setup == "agterm" { sessionMenu(menu, settings) }
        let toggle = menu.addItem(withTitle: worker == nil ? "Turn On Mac Mic" : "Turn Off Mac Mic",
                                  action: #selector(self.toggle), keyEquivalent: "")
        toggle.target = self
        toggle.isEnabled = !changing
    }

    @objc func toggle() {
        guard !changing else { return }
        if worker == nil { start() } else { stop() }
    }

    func start() {
        changing = true
        show("Starting", "ellipsis.circle")
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized: launch()
        case .notDetermined:
            show("Allow microphone access", "mic.badge.plus")
            AVCaptureDevice.requestAccess(for: .audio) { allowed in
                DispatchQueue.main.async {
                    if allowed { self.launch() } else { self.denied() }
                }
            }
        default: denied()
        }
    }

    func denied() {
        changing = false
        show("Microphone access required", "exclamationmark.triangle")
    }

    func launch() {
        let proc = Process()
        let pipe = Pipe()
        do {
            let settings = try settings()
            let config = folder.appendingPathComponent(settings.config ?? "config.toml")
            guard FileManager.default.isReadableFile(atPath: config.path) else {
                changing = false
                show("Configuration missing", "exclamationmark.triangle")
                return
            }
            configure(proc)
            var args = ["voice-mic", "-c", config.path]
            address = settings.mailbox ?? ""
            if settings.setup == "agterm" {
                address = ""
                args += ["--agterm-profile", profile(settings).path]
            } else if !address.isEmpty { args += ["--mailbox", address] }
            proc.arguments = args
            proc.standardInput = FileHandle.nullDevice
            proc.standardOutput = pipe
            proc.standardError = FileHandle.nullDevice
            buffer.removeAll()
            pipe.fileHandleForReading.readabilityHandler = { [weak self, weak proc] handle in
                let data = handle.availableData
                if data.isEmpty { handle.readabilityHandler = nil; return }
                DispatchQueue.main.async {
                    guard let self, let proc, self.worker === proc, !self.changing else { return }
                    self.consume(data)
                }
            }
            proc.terminationHandler = { [weak self] finished in
                DispatchQueue.main.async { self?.finished(finished) }
            }
            try proc.run()
            worker = proc
            output = pipe
            changing = false
        } catch {
            pipe.fileHandleForReading.readabilityHandler = nil
            changing = false
            show("Could not start client", "exclamationmark.triangle")
        }
    }

    func consume(_ data: Data) {
        buffer.append(data)
        while let newline = buffer.firstIndex(of: 10) {
            let line = String(decoding: buffer[..<newline], as: UTF8.self)
            buffer.removeSubrange(...newline)
            switch line {
            case "[listening]": show("Ready", "mic.fill")
            case "[recording]": show("Recording", "waveform.circle.fill")
            case "[stopped]": show("Transcribing", "waveform")
            case "[queued]": show("Sent", "paperplane.fill")
            case "[confirm]": show("Confirm", "questionmark.circle")
            case "[paused]": show("Paused", "pause.circle")
            case "[speaking]": show("Speaking", "speaker.wave.2.fill")
            default: break
            }
        }
    }

    func stop() {
        guard let proc = worker else { return }
        changing = true
        show("Stopping", "ellipsis.circle")
        if proc.isRunning { proc.interrupt() }
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            if self?.worker === proc && proc.isRunning { proc.terminate() }
        }
    }

    func finished(_ proc: Process) {
        guard worker === proc else { return }
        let failed = !changing && proc.terminationStatus != 0
        output?.fileHandleForReading.readabilityHandler = nil
        output = nil
        worker = nil
        changing = false
        show(failed ? "Client stopped unexpectedly" : "Off", failed ? "exclamationmark.triangle" : "mic.slash")
        if quitting { NSApp.reply(toApplicationShouldTerminate: true) }
    }


    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard worker != nil else { return .terminateNow }
        quitting = true
        if !changing { stop() }
        return .terminateLater
    }
}
