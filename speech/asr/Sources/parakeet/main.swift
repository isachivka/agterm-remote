import FluidAudio
import Foundation

struct ResultLine: Encodable {
    var text: String?
    var error: String?
}

let cache = AsrModels.defaultCacheDirectory(for: .v3)
guard AsrModels.modelsExist(at: cache) else {
    FileHandle.standardError.write(Data("Missing FluidAudio Parakeet v3 cache.\n".utf8))
    exit(1)
}
let manager = AsrManager(config: .default)
let assets = try await AsrModels.load(from: cache, version: .v3)
try await manager.loadModels(assets)
while let file = readLine() {
    let line: ResultLine
    do {
        var state = TdtDecoderState.make(decoderLayers: await manager.decoderLayerCount)
        let transcript = try await manager.transcribe(URL(fileURLWithPath: file), decoderState: &state)
        line = ResultLine(text: transcript.text)
    } catch {
        line = ResultLine(error: error.localizedDescription)
    }
    let data = try JSONEncoder().encode(line)
    print(String(decoding: data, as: UTF8.self))
    fflush(stdout)
}
