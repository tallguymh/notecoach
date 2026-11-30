import SwiftUI
import Shared
import PhotosUI
import UniformTypeIdentifiers

// MARK: - Settings (full: URL/key/test/local)

struct SettingsScreen: View {
    @ObservedObject private var store = SettingsStore.shared
    @State private var testing = false
    @State private var testResult: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Server") {
                    TextField("Server URL", text: $store.apiUrl)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("API key", text: $store.apiKey)
                    HStack {
                        Button("Save & test") { Task { await test() } }
                        if testing { ProgressView() }
                    }
                    if let testResult {
                        Text(testResult)
                            .foregroundStyle(testResult.contains("✓") ? .green : .red)
                    }
                    Button("Use local server (this Mac, via USB)") {
                        store.apiUrl = "http://localhost:8788"
                    }
                    .foregroundStyle(.blue)
                    Text("With adb reverse tcp:8788 tcp:8788, the phone reaches a backend running on this Mac at localhost.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Section("Tuning") {
                    NavigationLink("Tune to your piano") { TuningScreen() }
                }
                Section("Practice") {
                    Toggle("Check every note", isOn: $store.strictChecking)
                    Text(store.strictChecking
                         ? "Grades every note as you play"
                         : "Follows silently — only alerts on a section drift")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Toggle("Record diagnostics (bug icon)", isOn: $store.diagRecording)
                }
                Section("About") {
                    LabeledContent("Version", value: "0.2.0")
                    LabeledContent("Engine", value: "NoteCoach flux v2 (shared Kotlin)")
                    LabeledContent("Targets", value: "iPhone · iPad · Android")
                }
            }
            .navigationTitle("Settings")
        }
    }

    private func test() async {
        testing = true
        testResult = nil
        let ok = ((try? await store.apiClient().health())?.boolValue) ?? false
        testResult = ok ? "Connected ✓" : "Cannot reach the API at \(store.apiUrl)"
        testing = false
    }
}

// MARK: - Tuning ("Tune to your piano")

/// Guided calibration: strike each highlighted key; the shared TuningCalibrator
/// builds the per-key deviation profile from the live mic frames.
struct TuningScreen: View {
    @State private var calibrator: TuningCalibrator?
    @State private var progress: TuningCalibrator.Progress?
    @State private var mic: IosMicStream?
    @State private var frameTask: Task<Void, Never>?
    @State private var error: String?
    @State private var done = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 20) {
            if let p = progress, let target = p.target, !done {
                Text("Strike this key").font(.caption)
                Text(noteName(Int(target)))
                    .font(.system(size: 72, weight: .bold, design: .rounded))
                    .foregroundStyle(.tint)
                Text(p.liveCents != nil
                     ? String(format: "%+.0f¢", p.liveCents!.doubleValue)
                     : "waiting…")
                    .font(.title3)
                if let live = p.liveCents, abs(live.doubleValue) < 20 {
                    Text("sounds in tune").font(.caption).foregroundStyle(.green)
                }
                ProgressView(value: Double(p.capturedCount), total: Double(p.total))
                    .padding(.horizontal)
                Text("\(p.capturedCount) / \(p.total) keys")
                    .font(.caption).foregroundStyle(.secondary)
                HStack {
                    Button("Skip") { calibrator?.skipTarget() }
                    Button("Redo last") { calibrator?.recaptureLast() }
                        .disabled(p.capturedCount == 0)
                }
            } else if done {
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 64)).foregroundStyle(.green)
                Text("All keys captured.")
                Button("Save baseline") {
                    if let profile = calibrator?.profile(name: "Piano baseline", nowMs: Int64(Date().timeIntervalSince1970 * 1000)) {
                        saveProfile(profile)
                    }
                    dismiss()
                }
                .buttonStyle(.borderedProminent)
            } else {
                ProgressView("Starting microphone…")
            }
            if let error { Text(error).foregroundStyle(.red).font(.caption) }
        }
        .padding()
        .navigationTitle("Tune to your piano")
        .onAppear { start() }
        .onDisappear { stop() }
    }

    private func start() {
        guard calibrator == nil else { return }
        let targets = TuningProfile.companion.fullTargets()
        let cal = TuningCalibrator(targets: targets, toleranceCents: 45.0, samplesPerKey: 8)
        let stream = IosMicStream(tuning: nil)
        calibrator = cal
        mic = stream
        progress = cal.progress()
        if !IosMicStreamKt.ensureAudioSessionActive() {
            error = "Microphone permission needed — enable it in Settings."
            return
        }
        let scope = HelpersKt.createMainScope()
        guard stream.start(scope: scope) else {
            error = "Could not start the microphone."
            return
        }
        frameTask = Task {
            // Kotlin Flows don't conform to AsyncSequence — the shared bridge
            // helper collects them into a Swift closure.
            _ = HelpersKt.collectFrames(stream, onFrame: { frame in
                cal.onFrame(f: frame)
                let p = cal.progress()
                Task { @MainActor in
                    progress = p
                    if p.target == nil && !done { done = true }
                }
            })
        }
    }

    private func stop() {
        frameTask?.cancel()
        mic?.stop()
    }

    private func saveProfile(_ profile: TuningProfile) {
        let fm = FileManager.default
        let dir = fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("tuning", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        try? profile.toJson().write(to: dir.appendingPathComponent("active.json"),
                                   atomically: true, encoding: .utf8)
    }
}

// MARK: - Import: photograph sheet music → server OMR job → library

struct ImportScreen: View {
    var onSaved: (() -> Void)?
    @State private var pickerItem: PhotosPickerItem?
    @State private var status = ""
    @State private var busy = false
    @State private var jobId: String?

    init(onSaved: (() -> Void)? = nil) { self.onSaved = onSaved }

    var body: some View {
        VStack(spacing: 16) {
            Text("Scan sheet music")
                .font(.title2.bold())
            Text("Photograph a page; the server converts it to MIDI and adds it to your library. You'll review it in the editor.")
                .font(.subheadline).foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            PhotosPicker(selection: $pickerItem, matching: .images) {
                Label("Choose photo", systemImage: "camera.viewfinder")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy)
            if busy { ProgressView(status) }
            if let jobId { Text("job \(jobId)").font(.caption).foregroundStyle(.secondary) }
        }
        .padding()
        .navigationTitle("Import")
        .onChange(of: pickerItem) { item in
            guard let item else { return }
            Task { await upload(item) }
        }
    }

    private func upload(_ item: PhotosPickerItem) async {
        busy = true
        status = "Uploading…"
        defer { busy = false }
        guard let data = try? await item.loadTransferable(type: Data.self) else {
            status = "Could not read the photo."
            return
        }
        do {
            let api = SettingsStore.shared.apiClient()
            let pair = KotlinPair(first: "page.png" as NSString, second: HelpersKt.nsDataToByteArray(data: data))
            let pages = [pair] as NSArray
            let job = try await api.createSongJob(title: "Scan", pages: pages as? [KotlinPair<NSString, KotlinByteArray>] ?? [], bpm: 120)
            jobId = job
            status = "Converting…"
            let songId = try await pollJob(api, job)
            let song = try await api.cloudSong(id: songId)
            let score = ReferenceScore(
                title: song.title, bpm: Int32(song.bpm),
                notes: song.notes.map { NoteEvent(midi: $0.midi, startMs: $0.startMs, durationMs: $0.durationMs, velocity: $0.velocity) },
                beatsPerBar: Int32(song.beatsPerBar), beatUnit: Int32(song.beatUnit),
                ppq: 480, tempoMap: [],
            )
            ReferenceStore.shared.save(score, id: songId)
            status = "Done — added to the library."
            onSaved?()
        } catch {
            status = "Conversion failed: \(error.localizedDescription)"
        }
    }

    private func pollJob(_ api: ApiClient, _ jobId: String) async throws -> String {
        for _ in 0..<120 {
            let job = try await api.songJob(jobId: jobId)
            if job.status == "done", let sid = job.songId { return sid }
            if job.status == "failed" { throw NSError(domain: "import", code: 1, userInfo: [NSLocalizedDescriptionKey: job.error ?? "unknown error"]) }
            try await Task.sleep(nanoseconds: 5_000_000_000)
        }
        throw NSError(domain: "import", code: 2, userInfo: [NSLocalizedDescriptionKey: "timed out"])
    }
}

// MARK: - Editor (review/fix a converted score)

struct EditorScreen: View {
    let songId: String
    @State private var score: ReferenceScore?
    @State private var bpmText = "120"
    @State private var saved = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack {
            if let score {
                Form {
                    Section("Title & tempo") {
                        // title is read-only here; tempo editable
                        TextField("BPM", text: $bpmText)
                            .keyboardType(.numberPad)
                    }
                    Section("Notes (\(score.notes.count))") {
                        ForEach(Array(score.notes.enumerated()), id: \.offset) { _, note in
                            HStack {
                                Text(noteName(Int(note.midi)))
                                Spacer()
                                Text("\(Int(note.startMs))ms")
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .onDelete { idx in
                            var notes = score.notes
                            notes.remove(atOffsets: idx)
                            self.score = score.doCopy(title: score.title, bpm: score.bpm, notes: notes, beatsPerBar: score.beatsPerBar, beatUnit: score.beatUnit, ppq: score.ppq, tempoMap: score.tempoMap)
                        }
                    }
                }
                Button("Save") {
                    guard let bpm = Int32(bpmText) else { return }
                    let s = score.doCopy(title: score.title, bpm: bpm, notes: score.notes, beatsPerBar: score.beatsPerBar, beatUnit: score.beatUnit, ppq: score.ppq, tempoMap: score.tempoMap)
                    ReferenceStore.shared.save(s, id: songId)
                    saved = true
                    dismiss()
                }
                .buttonStyle(.borderedProminent)
                .padding()
            } else {
                ProgressView("Loading…")
            }
        }
        .navigationTitle("Editor")
        .onAppear {
            score = ReferenceStore.shared.load(id: songId)
            if let s = score { bpmText = "\(s.bpm)" }
        }
    }
}
