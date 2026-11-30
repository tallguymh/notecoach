import Foundation
import Shared

/// iOS-side storage for reference scores (the same JSON the Android app
/// keeps), plus the tuning profile. Uses the app's Documents directory so
/// songs can be shared/inspected in Files.
final class ReferenceStore {
    static let shared = ReferenceStore()

    private var dir: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("references", isDirectory: true)
    }

    private var tuningFile: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("tuning/active.json")
    }

    func list() -> [SongInfo] {
        let fm = FileManager.default
        guard let files = try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) else {
            return []
        }
        return files
            .filter { $0.pathExtension == "json" }
            .compactMap { url -> SongInfo? in
                guard let data = try? Data(contentsOf: url),
                      let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      let title = o["title"] as? String else { return nil }
                let notes = (o["notes"] as? [[String: Any]])?.count ?? 0
                let bpm = o["bpm"] as? Int ?? 100
                return SongInfo(
                    id: url.deletingPathExtension().lastPathComponent,
                    title: title,
                    noteCount: notes,
                    bpm: bpm,
                )
            }
            .sorted { $0.title < $1.title }
    }

    /// Persists a score to Documents/references/<id>.json in the exact format
    /// the Android app uses (shared Kotlin serializer).
    @discardableResult
    func save(_ score: ReferenceScore, id: String) -> String {
        let fm = FileManager.default
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent("\(id).json")
        let tmp = dir.appendingPathComponent(".\(id).json.tmp")
        let text = ScoreJsonKt.referenceScoreToJson(score: score)
        try? text.write(to: tmp, atomically: false, encoding: .utf8)
        try? fm.removeItem(at: url)
        try? fm.moveItem(at: tmp, to: url)
        return id
    }

    func load(id: String) -> ReferenceScore? {
        let url = dir.appendingPathComponent("\(id).json")
        guard let data = try? Data(contentsOf: url) else { return nil }
        let text = String(data: data, encoding: .utf8) ?? ""
        // Parse via the shared JSON parser (it lives in the Android module,
        // so for now we go through the file the same way the Kotlin side does).
        return referenceScoreFromJsonFile(text)
    }

    /// The shared Kotlin JSON parser — byte-compatible with Android's.
    private func referenceScoreFromJsonFile(_ text: String) -> ReferenceScore? {
        ScoreJsonKt.parseReferenceScoreJson(text: text)
    }

    func tuning() -> TuningProfile? {
        guard let data = try? Data(contentsOf: tuningFile) else { return nil }
        let text = String(data: data, encoding: .utf8) ?? ""
        return TuningProfile.companion.fromJson(text: text)
    }
}
