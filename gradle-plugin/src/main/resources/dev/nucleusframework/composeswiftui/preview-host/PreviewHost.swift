// Host app run by the `renderComposeSwiftUIPreviews` Gradle task as a process of the Mac, an app of iOS in the
// plugin's simulator or one of the Mac. It stays running between renders, half an hour at most without one: it watches a request file (written by the task, or by the IDE for live literal edits), renders a
// batch of previews at once, each in its own window, and writes `<output>/<key>.png` as soon as a preview stops
// changing, with `<key>.layout.json` (the frame and source of every view, for the IDE's click-to-code). The task
// relaunches it when the app changes. Interactive requests run a live preview streamed to the IDE
// (PreviewInteractive.swift).
// These files never change with the previews (they are looked up by name), so the host is only compiled once. This
// file is shared by both platforms; the windows are UIKit's (PreviewHostUIKit.swift) or AppKit's (PreviewHostAppKit.swift).
//
// Protocol: the app writes `{"pid": …}` to the state file once started. For each request (a new `seq`), its stdout
// and stderr go to the request's `response` file: `CSUI-BEGIN <key>` before a preview is composed, `CSUI-DONE <json>`
// once its image is written, `CSUI-ERROR <key> <message>` (newlines as `\n`) for a preview that can't be rendered, and `CSUI-END` at the
// end. A Kotlin exception ends the app: its message is the end of the response.

import Foundation
import ImageIO
import SwiftUI
import UniformTypeIdentifiers

struct PreviewJob: Decodable {
    let key: String
    let id: String
    let title: String
    let parameterized: Bool
    /// Only this value of the preview parameter, or -1 for all of them.
    let index: Int
    let width: Int
    let height: Int
    let sizeThatFits: Bool
    let colorScheme: String
    let dynamicTypeSize: String
    let locale: String
    let layoutDirection: String
    let backgroundColor: Int64
}

/// A literal edited in the IDE, shown without recompiling (see the Kotlin `LiteralPatch`).
struct PatchSpec: Decodable {
    let file: String
    let offset: Int
    let function: String?
    let kind: String
    let old: String
    let new: String
}

struct PreviewRequest: Decodable {
    let seq: Int64
    let response: String
    let output: String
    let jobs: [PreviewJob]
    let batchSize: Int
    let settleMilliseconds: Int
    /// Several hosts share this request: a folder where each preview is the host's that first makes a file of its name.
    let claims: String?
    let interactive: Bool
    /// Interactive mode in the IDE: the port the live preview streams on.
    let port: Int?
    let patches: [PatchSpec]?
}

/// One host to render: a job, and the value of its preview parameter.
struct PreviewUnit {
    let job: PreviewJob
    let index: Int
    let key: String
    let title: String

    /// Only called for units made by `Host.units`, which skips previews missing from the framework.
    @MainActor
    func makeHost() -> ComposeSwiftUIHost {
        let host = ComposeSwiftUIPreviews.shared.host(id: job.id, index: Int32(index))!
        host.inspectable = true
        return host
    }
}

/// The window of one preview, UIKit's or AppKit's: the batch renderer and the live preview only see this.
@MainActor
protocol PreviewSurface: AnyObject {
    /// The preview's bounds, in points.
    var bounds: CGRect { get }
    /// Pixels per point of the final image.
    var scale: CGFloat { get }
    /// Whether [pointer] reaches the views like a real finger or mouse.
    var pointerAvailable: Bool { get }
    /// Resizes a `sizeThatFits` preview to its content.
    func fitContent()
    /// Gives the image of a live preview if it changed since the last call, or in any case with [force]. On any thread.
    func follow(scale: CGFloat, force: Bool, _ then: @escaping @Sendable (CGImage?) -> Void)
    /// Looks at the preview again, small, and gives what the looks finished so far found.
    func look() -> PreviewLooks
    /// What the preview is drawn from.
    var layer: CALayer? { get }
    /// The final image, given on another thread. The preview stays as it is until then.
    func image(_ then: @escaping @Sendable (CGImage?) -> Void)
    func close()
    /// A press, drag or release at [point] (points from the top left).
    func pointer(_ phase: PointerPhase, at point: CGPoint)
    /// The scroll view under [point] scrolls by [delta], within its content.
    func scroll(at point: CGPoint, by delta: CGPoint)
    /// Typing into the focused field.
    func type(_ text: String)
    func deleteBackward()
}

/// Whether the only things that move are animations without an end (a spinner): waiting longer brings nothing.
@MainActor
struct EndlessMotion {
    private var last: Int?
    private var endless = false, ending = false

    nonisolated init() {}

    /// Whether [layer] and what it holds are as they were at the last call, apart from animations that repeat for ever.
    mutating func isAlone(in layer: CALayer?) -> Bool {
        guard let layer else { return false }
        (endless, ending) = (false, false)
        var hasher = Hasher()
        visit(layer, &hasher)
        let now = hasher.finalize()
        defer { last = now }
        return now == last && endless && !ending
    }

    private mutating func visit(_ layer: CALayer, _ hasher: inout Hasher) {
        for key in layer.animationKeys() ?? [] {
            guard let animation = layer.animation(forKey: key) else { continue }
            if Self.isEndless(animation) { endless = true } else if !Self.isOver(animation, in: layer) { ending = true }
        }
        let bounds = layer.bounds, position = layer.position, transform = layer.transform
        for value in [bounds.minX, bounds.minY, bounds.width, bounds.height, position.x, position.y, transform.m11, transform.m12, transform.m21, transform.m22, transform.m41, transform.m42] {
            hasher.combine(value)
        }
        hasher.combine(ObjectIdentifier(layer))
        hasher.combine(layer.opacity)
        hasher.combine(layer.isHidden)
        hasher.combine((layer.contents as AnyObject?).map(ObjectIdentifier.init))
        for child in layer.sublayers ?? [] { visit(child, &hasher) }
    }

    private static func isEndless(_ animation: CAAnimation) -> Bool {
        // `.infinity`, and the large numbers used in its place.
        if animation.repeatCount > 10_000 || animation.repeatDuration > 10_000 { return true }
        return (animation as? CAAnimationGroup)?.animations?.contains(where: isEndless) ?? false
    }

    /// One kept on its layer once it has ended, or that isn't a motion.
    private static func isOver(_ animation: CAAnimation, in layer: CALayer) -> Bool {
        // Without an end in one go: a layer tied to another (`CAMatchMoveAnimation`), as in Liquid Glass. It moves nothing by itself.
        if animation.duration > 10_000 { return true }
        guard animation.beginTime > 0, animation.speed > 0 else { return false }
        let once = animation.duration * (animation.autoreverses ? 2 : 1)
        let length = animation.repeatDuration > 0 ? animation.repeatDuration : once * Double(max(animation.repeatCount, 1))
        return layer.convertTime(CACurrentMediaTime(), from: nil) > animation.beginTime + length / Double(animation.speed)
    }
}

struct PreviewLooks {
    /// How many looks there were, how many of the last ones saw the same image as the one before, and how many saw it change.
    var count, same, changes: Int
}

enum PointerPhase { case began, moved, ended }

@MainActor
enum Patches {
    /// Installs the literal patches of a request (`[PatchSpec]` or the JSON of the interactive command).
    static func apply(_ specs: Any?) {
        let decoded: [PatchSpec]
        switch specs {
        case let specs as [PatchSpec]: decoded = specs
        case let json as [[String: Any]]:
            decoded = (try? JSONDecoder().decode([PatchSpec].self, from: JSONSerialization.data(withJSONObject: json))) ?? []
        default: decoded = []
        }
        ComposeSwiftUIHostKt.setLiteralPatches(patches: decoded.map {
            LiteralPatch(file: $0.file, offset: Int32($0.offset), function: $0.function, kind: $0.kind, oldText: $0.old, newText: $0.new)
        })
    }
}

enum Host {
    static let environment = ProcessInfo.processInfo.environment
    static let requestPath = environment["COMPOSE_SWIFTUI_PREVIEW_REQUEST"] ?? ""
    static let statePath = environment["COMPOSE_SWIFTUI_PREVIEW_STATE"]
    /// How long the host stays without a request.
    static let idleSeconds = environment["COMPOSE_SWIFTUI_PREVIEW_IDLE"].flatMap(Double.init) ?? 30 * 60

    static func readRequest() -> PreviewRequest? {
        FileManager.default.contents(atPath: requestPath).flatMap { try? JSONDecoder().decode(PreviewRequest.self, from: $0) }
    }

    static let initialRequest = readRequest()

    /// `Run on Simulator` / `Run on Mac`: the preview of the initial request, live, in the foreground.
    @MainActor
    static var runUnit: PreviewUnit? {
        guard let request = initialRequest, request.interactive, request.port == nil else { return nil }
        return units(request.jobs).first
    }

    /// Serves requests until the app is terminated: each new `seq` is rendered, its output in its response file.
    @MainActor
    static func serve() async {
        // Only a foreground app renders: the state tells the caller when the host isn't.
        func writeState(active: Bool) {
            guard let statePath else { return }
            try? "{\"pid\": \(getpid()), \"active\": \(active)}".write(toFile: statePath, atomically: true, encoding: .utf8)
        }
        writeState(active: true)
        PreviewHostPlatform.observeActivity(writeState)
        var last: Int64 = -1
        var lastUse = Date()
        let changes = folderChanges(of: requestPath)
        while true {
            if InteractiveSession.current != nil { lastUse = Date() }
            // Nobody can reach a host whose state is gone (a `clean`), and one nobody uses holds memory for nothing.
            if let statePath, !FileManager.default.fileExists(atPath: statePath) || Date().timeIntervalSince(lastUse) > idleSeconds {
                try? FileManager.default.removeItem(atPath: statePath)
                exit(0)
            }
            if let request = readRequest(), request.seq != last {
                last = request.seq
                defer { lastUse = Date() }
                // Kotlin's uncaught exception message goes to stderr: into the response too.
                freopen(request.response, "w", stdout)
                setvbuf(stdout, nil, _IOLBF, 0)
                dup2(fileno(stdout), STDERR_FILENO)
                Patches.apply(request.patches ?? [])
                if request.interactive, let port = request.port, let unit = units(request.jobs).first {
                    InteractiveSession.start(unit, port: UInt16(port))
                } else {
                    await BatchRenderer(request: request).run()
                }
                print("CSUI-END")
                fflush(stdout)
            }
            // A request is seen at once, and nothing runs until there is one.
            await changes.next(within: 1)
        }
    }

    /// The changes of the folder of the file at [path], which is replaced as a whole each time.
    @MainActor
    private static func folderChanges(of path: String) -> FolderChanges {
        FolderChanges((path as NSString).deletingLastPathComponent)
    }

    /// Expands parameterized previews into one unit per value of their provider.
    @MainActor
    static func units(_ jobs: [PreviewJob]) -> [PreviewUnit] {
        jobs.flatMap { job -> [PreviewUnit] in
            let count = Int(ComposeSwiftUIPreviews.shared.count(id: job.id))
            if count < 0 {
                let failure = ComposeSwiftUIPreviews.shared.countFailure ?? "The PreviewParameterProvider failed"
                print("CSUI-ERROR \(job.key) \(failure.replacingOccurrences(of: "\n", with: "\\n"))")
                return []
            }
            if count == 0 && !job.parameterized {
                // The framework was linked before this preview was added.
                print("CSUI-ERROR \(job.key) not in the framework yet")
                return []
            }
            guard job.parameterized else { return [PreviewUnit(job: job, index: 0, key: job.key, title: job.title)] }
            if count == 0 {
                print("CSUI-ERROR \(job.key) The PreviewParameterProvider has no values")
                return []
            }
            let indices = job.index >= 0 ? job.index..<min(job.index + 1, count) : 0..<count
            return indices.map { i in
                PreviewUnit(job: job, index: i, key: "\(job.key)#\(i)", title: "\(job.title) (\(i + 1) of \(count))")
            }
        }
    }
}

/// Waits for files to come or go in a folder.
@MainActor
private final class FolderChanges {
    private var source: DispatchSourceFileSystemObject?
    private var changed = false
    private var waiting: CheckedContinuation<Void, Never>?

    init(_ folder: String) {
        let file = open(folder, O_EVTONLY)
        guard file >= 0 else { return }
        let source = DispatchSource.makeFileSystemObjectSource(fileDescriptor: file, eventMask: .write, queue: .main)
        source.setEventHandler { [weak self] in MainActor.assumeIsolated { self?.wake() } }
        source.setCancelHandler { Darwin.close(file) }
        source.resume()
        self.source = source
    }

    private func wake() {
        changed = true
        waiting?.resume()
        waiting = nil
    }

    /// Returns at the next change, at once if there was one since the last call, or after [seconds].
    func next(within seconds: Double) async {
        if !changed {
            let timeout = DispatchWorkItem { [weak self] in MainActor.assumeIsolated { self?.wake() } }
            DispatchQueue.main.asyncAfter(deadline: .now() + (source == nil ? 0.025 : seconds), execute: timeout)
            await withCheckedContinuation { waiting = $0 }
            timeout.cancel()
        }
        changed = false
    }
}

/// The preview with the environment of its `@Preview` arguments.
struct PreviewContent: View {
    let unit: PreviewUnit
    let host: ComposeSwiftUIHost

    var body: some View {
        let job = unit.job
        let base = ComposeView { host }
            .environment(\.locale, job.locale.isEmpty ? Locale.current : Locale(identifier: job.locale))
            .modifier(OptionalLayoutDirection(direction: job.layoutDirection))
            .modifier(OptionalDynamicTypeSize(size: job.dynamicTypeSize))
        if job.backgroundColor != 0 {
            base.background(Color(argb: job.backgroundColor))
        } else {
            base
        }
    }
}

private struct OptionalLayoutDirection: ViewModifier {
    let direction: String

    func body(content: Content) -> some View {
        switch direction {
        case "rightToLeft": content.environment(\.layoutDirection, .rightToLeft)
        case "leftToRight": content.environment(\.layoutDirection, .leftToRight)
        default: content
        }
    }
}

private struct OptionalDynamicTypeSize: ViewModifier {
    let size: String

    private static let sizes: [String: DynamicTypeSize] = [
        "xSmall": .xSmall, "small": .small, "medium": .medium, "large": .large, "xLarge": .xLarge,
        "xxLarge": .xxLarge, "xxxLarge": .xxxLarge, "accessibility1": .accessibility1,
        "accessibility2": .accessibility2, "accessibility3": .accessibility3, "accessibility4": .accessibility4,
        "accessibility5": .accessibility5,
    ]

    func body(content: Content) -> some View {
        if let size = Self.sizes[size] {
            content.dynamicTypeSize(size)
        } else {
            content
        }
    }
}

private extension Color {
    init(argb: Int64) {
        func channel(_ shift: Int64) -> Double { Double((argb >> shift) & 0xFF) / 255 }
        self.init(.sRGB, red: channel(16), green: channel(8), blue: channel(0), opacity: channel(24))
    }
}

enum ImageEncoding {
    static func png(_ image: CGImage) -> Data? { encode(image, type: .png, properties: [:]) }

    static func jpeg(_ image: CGImage, quality: Double) -> Data? {
        encode(image, type: .jpeg, properties: [kCGImageDestinationLossyCompressionQuality: quality])
    }

    private static func encode(_ image: CGImage, type: UTType, properties: [CFString: Any]) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, type.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, properties as CFDictionary)
        return CGImageDestinationFinalize(destination) ? data as Data : nil
    }
}

/// The views of a preview for the IDE and agents: each node's frame in the window, its strings and the call sites that produced it.
@MainActor
enum PreviewLayoutCapture {
    static func capture(host: ComposeSwiftUIHost, bounds: CGRect) -> [String: Any] {
        let sources = (try? JSONSerialization.jsonObject(with: Data(host.inspect().utf8)) as? [[String: Any]]) ?? []
        var nodes: [[String: Any]] = []
        for source in sources {
            guard let id = (source["id"] as? NSNumber)?.int64Value, let frame = ComposeInspection.frames[id],
                  frame.width > 0, frame.height > 0, frame.intersects(bounds) else { continue }
            var node: [String: Any] = [
                "x": frame.minX, "y": frame.minY, "width": frame.width, "height": frame.height,
                "calls": source["calls"] ?? [],
            ]
            if let text = source["text"] { node["text"] = text }
            nodes.append(node)
        }
        return ["width": bounds.width, "height": bounds.height, "nodes": nodes]
    }
}

/// Renders the request: `batchSize` previews at once, each composed in its own window and drawn as soon as nothing has
/// changed for a while, but for animations without an end, or at the settle limit. The images are read off the main thread. The next
/// preview then takes its place: a slow one doesn't hold the others back. The images are encoded and written on other
/// threads, while the main one goes on. What several hosts are asked for at once goes to the first that is free.
@MainActor
private final class BatchRenderer {
    private static let interval = 0.016
    /// How long a preview stays the same before it is done.
    private static let quiet = 0.2
    /// The same, for what surrounds an animation without an end.
    private static let quietAround = 0.4
    private static let longestTurn = 0.05

    private let request: PreviewRequest
    private let output: URL
    private var slots: [Slot] = []

    init(request: PreviewRequest) {
        self.request = request
        output = URL(fileURLWithPath: request.output)
    }

    private final class Slot {
        let unit: PreviewUnit
        let surface: PreviewSurface
        let host: ComposeSwiftUIHost
        /// How long the app has had for this preview: a turn that takes long, busy with others, counts for [longestTurn].
        var elapsed = 0.0
        /// How long each look has seen the same.
        var same = 0.0
        var motion = EndlessMotion()
        /// How long nothing but animations without an end has moved.
        var alone = 0.0
        var finishing = false

        init(unit: PreviewUnit, surface: PreviewSurface, host: ComposeSwiftUIHost) {
            self.unit = unit
            self.surface = surface
            self.host = host
        }
    }

    func run() async {
        var waiting = Host.units(request.jobs)[...]
        let limit = Double(request.settleMilliseconds) / 1000
        var last = Date()
        while !waiting.isEmpty || !slots.isEmpty {
            // One at a time: the ones on their way are looked at in between.
            if slots.count < max(request.batchSize, 1) {
                while let unit = waiting.popFirst() {
                    guard claim(unit) else { continue }
                    compose(unit)
                    break
                }
            }
            let now = Date(), turn = min(now.timeIntervalSince(last), Self.longestTurn)
            last = now
            for slot in slots where !slot.finishing {
                slot.surface.fitContent()
                let looks = slot.surface.look()
                slot.elapsed += turn
                slot.same = looks.same == 0 ? 0 : slot.same + turn
                slot.alone = looks.changes > 1 && slot.motion.isAlone(in: slot.surface.layer) ? slot.alone + turn : 0
                if (looks.same >= 2 && slot.same >= Self.quiet) || slot.alone >= Self.quietAround || slot.elapsed >= limit { finish(slot) }
            }
            try? await Task.sleep(for: .seconds(Self.interval))
        }
    }

    private func claim(_ unit: PreviewUnit) -> Bool {
        guard let claims = request.claims else { return true }
        let file = open(claims + "/" + unit.key, O_CREAT | O_EXCL | O_WRONLY, 0o644)
        // Neither the ones taken, nor any of a request that ended before this host was up: its folder is gone.
        guard file >= 0 else { return errno != EEXIST && errno != ENOENT }
        Darwin.close(file)
        return true
    }

    private func compose(_ unit: PreviewUnit) {
        print("CSUI-BEGIN \(unit.key)")
        fflush(stdout)
        let host = unit.makeHost()
        slots.append(Slot(unit: unit, surface: PreviewHostPlatform.makeSurface(unit: unit, host: host, interactive: false), host: host))
    }

    private func finish(_ slot: Slot) {
        slot.finishing = true
        // The composition threw: nothing is drawn, an empty image would pass for the preview.
        if let failure = slot.host.failure { return end(slot, error: failure) }
        let surface = slot.surface, key = slot.unit.key
        let file = output.appendingPathComponent("\(key).png"), layoutFile = output.appendingPathComponent("\(key).layout.json")
        let layout = try? JSONSerialization.data(withJSONObject: PreviewLayoutCapture.capture(host: slot.host, bounds: surface.bounds))
        let result: [String: Any] = [
            "key": key,
            "id": slot.unit.job.id,
            "title": slot.unit.title,
            "file": file.lastPathComponent,
            "width": Int(surface.bounds.width),
            "height": Int(surface.bounds.height),
            "milliseconds": Int(slot.elapsed * 1000),
        ]
        let done = (try? JSONSerialization.data(withJSONObject: result)).flatMap { String(data: $0, encoding: .utf8) } ?? ""
        surface.image { image in
            var error: String?
            do {
                guard let image, let png = ImageEncoding.png(image) else { throw CocoaError(.fileWriteUnknown) }
                try png.write(to: file)
                try layout?.write(to: layoutFile)
            } catch let failure {
                error = "\(failure)"
            }
            DispatchQueue.main.async { MainActor.assumeIsolated { self.end(slot, error: error, done: done) } }
        }
    }

    private func end(_ slot: Slot, error: String?, done: String = "") {
        if let error {
            print("CSUI-ERROR \(slot.unit.key) \(error.replacingOccurrences(of: "\n", with: "\\n"))")
        } else {
            print("CSUI-DONE \(done)")
        }
        fflush(stdout)
        slot.surface.close()
        slots.removeAll { $0 === slot }
    }
}
