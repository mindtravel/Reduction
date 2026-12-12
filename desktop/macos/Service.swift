import Foundation

final class LocalService {
    private static let profile = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Library/Application Support/Reduction/Beta", isDirectory: true)
    private static func directory(_ variable: String, child: String) -> URL {
        if let path = ProcessInfo.processInfo.environment[variable], path.hasPrefix("/") {
            return URL(fileURLWithPath: path, isDirectory: true)
        }
        return profile.appendingPathComponent(child, isDirectory: true)
    }
    private let dataDirectory = LocalService.directory("REDUCTION_DATA_DIR", child: "data")
    private let configDirectory = LocalService.directory("REDUCTION_CONFIG_DIR", child: "config")
    let url: URL
    let microphoneToken = UUID().uuidString
    var logURL: URL { dataDirectory.appendingPathComponent("macos.log") }

    init() {
        let port = ProcessInfo.processInfo.environment["REDUCTION_MAC_PORT"].flatMap(UInt16.init) ?? 8780
        url = URL(string: "http://127.0.0.1:\(port)/")!
    }

    private let child = Process()
    private let lifetime = Pipe()
    private var output = Data()
    private var stopping = false
    private var ready = false

    func start(onReady: @escaping () -> Void, onExit: @escaping (Int32) -> Void) throws {
        let files = FileManager.default
        let data = logURL.deletingLastPathComponent()
        let scratch = data.appendingPathComponent("macos-cache", isDirectory: true)
        try files.createDirectory(at: configDirectory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try files.createDirectory(at: scratch, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        if !files.fileExists(atPath: logURL.path) {
            guard files.createFile(atPath: logURL.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
                throw CocoaError(.fileWriteUnknown)
            }
        }
        let log = try FileHandle(forWritingTo: logURL)
        try log.seekToEnd()

        let resources = Bundle.main.resourceURL!
        let executable = Bundle.main.executableURL!.path
        child.executableURL = resources.appendingPathComponent("runtime/bin/java")
        child.arguments = [
            "-Djava.io.tmpdir=\(scratch.path)", "-Djava.net.preferIPv4Stack=true",
            "-cp", resources.appendingPathComponent("service/*").path,
            "com.mindtravel.reduction.app.desktophost.DesktopEntryKt", String(url.port!)
        ]
        var environment = ProcessInfo.processInfo.environment
        let home = files.homeDirectoryForCurrentUser
        let userPaths = [home.appendingPathComponent(".local/bin").path, home.appendingPathComponent(".docker/bin").path,
                         home.appendingPathComponent(".opencode/bin").path,
                         "/opt/homebrew/bin", "/usr/local/bin"]
        environment["PATH"] = (userPaths + [environment["PATH"] ?? "/usr/bin:/bin:/usr/sbin:/sbin"]).joined(separator: ":")
        environment["REDUCTION_DESKTOP_PARENTED"] = "1"
        environment["REDUCTION_ROOT"] = resources.path
        environment["REDUCTION_DATA_DIR"] = data.path
        environment["REDUCTION_CONFIG_DIR"] = configDirectory.path
        environment["REDUCTION_TOOLS_DIR"] = LocalService.directory("REDUCTION_TOOLS_DIR", child: "tools").path
        environment["REDUCTION_MAC_EXECUTABLE"] = executable
        environment["REDUCTION_NODE"] = resources.appendingPathComponent("node").path
        environment["REDUCTION_PYTHON"] = resources.appendingPathComponent("python/bin/python3").path
        environment["REDUCTION_CARD_PANDOC"] = resources.appendingPathComponent("python/lib/python3.12/site-packages/pypandoc/files/pandoc").path
        environment["TMPDIR"] = scratch.path
        environment["REDUCTION_MAC_ARTICLE"] = executable
        environment["REDUCTION_MAC_MIC_TOKEN"] = microphoneToken
        child.environment = environment
        child.currentDirectoryURL = home
        child.standardInput = lifetime
        child.standardError = log

        let stdout = Pipe()
        child.standardOutput = stdout
        stdout.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let bytes = handle.availableData
            guard !bytes.isEmpty else {
                handle.readabilityHandler = nil
                return
            }
            DispatchQueue.main.async {
                guard let self, !self.stopping else { return }
                do {
                    try log.seekToEnd()
                    try log.write(contentsOf: bytes)
                } catch {
                    NSLog("Reduction: 无法写入桌面日志：%@", error.localizedDescription)
                }
                guard !self.ready else { return }
                self.output.append(bytes)
                if self.output.range(of: Data("Reduction 已启动：".utf8)) != nil {
                    self.ready = true
                    self.output.removeAll()
                    onReady()
                }
            }
        }
        child.terminationHandler = { [weak self] process in
            DispatchQueue.main.async {
                guard let self, !self.stopping else { return }
                onExit(process.terminationStatus)
            }
        }
        try child.run()
    }

    func stop() {
        guard !stopping else { return }
        stopping = true
        lifetime.fileHandleForWriting.closeFile()
    }

    func pet(completion: @escaping (PetState?) -> Void) {
        let base = url.appendingPathComponent("pet")
        let request = URLRequest(url: base, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 4)
        URLSession.shared.dataTask(with: request) { data, response, _ in
            let state: PetState?
            if let data, (response as? HTTPURLResponse)?.statusCode == 200 {
                state = try? JSONDecoder().decode(PetState.self, from: data)
            } else {
                state = nil
            }
            DispatchQueue.main.async { completion(state) }
        }.resume()
    }
}

struct PetState: Decodable {
    let state: String
    let line: String
    let lineId: Int
    let kind: String
    let ready: Bool
}
