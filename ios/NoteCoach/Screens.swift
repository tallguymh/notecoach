import SwiftUI
import Shared
import Combine

/// The library screen: lists local songs with search.
struct LibraryScreen: View {
    @State private var songs: [SongInfo] = []
    @State private var searchText = ""
    @State private var syncing = false
    @State private var syncMessage: String?
    @State private var showFilePicker = false
    @State private var importError: String?

    var filtered: [SongInfo] {
        let q = searchText.trimmingCharacters(in: .whitespaces)
        if q.isEmpty { return songs }
        return songs.filter { $0.title.localizedCaseInsensitiveContains(q) }
    }

    var body: some View {
        NavigationStack {
            Group {
                if songs.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "music.note")
                            .font(.system(size: 56))
                            .foregroundStyle(.tint)
                        Text("No songs yet")
                            .font(.headline)
                        Text("Songs appear here once synced or imported.\nPractice is fully offline — the library syncs when the app connects to the same server as the Android app.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                    }
                    .padding()
                } else {
                    List {
                        ForEach(filtered, id: \.id) { song in
                            NavigationLink(value: song) {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(song.title)
                                        .font(.headline)
                                    Text("\(song.noteCount) notes · \(song.bpm) BPM")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("Library")
            .searchable(text: $searchText, prompt: "Search library…")
            .navigationDestination(for: SongInfo.self) { song in
                PracticeScreen(song: song)
            }
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button {
                        showFilePicker = true
                    } label: {
                        Label("Import MIDI", systemImage: "doc.badge.plus")
                    }
                    Button {
                        Task { await sync() }
                    } label: {
                        if syncing {
                            ProgressView()
                        } else {
                            Label("Sync", systemImage: "arrow.clockwise")
                        }
                    }
                    .disabled(syncing)
                }
            }
            .refreshable { await sync() }
            .fileImporter(
                isPresented: $showFilePicker,
                allowedContentTypes: [.midi, .audio],
                allowsMultipleSelection: false,
            ) { result in
                switch result {
                case .success(let urls):
                    guard let url = urls.first else { return }
                    if url.startAccessingSecurityScopedResource() {
                        defer { url.stopAccessingSecurityScopedResource() }
                        importMidiFile(url)
                    }
                case .failure(let error):
                    importError = error.localizedDescription
                }
            }
            .alert("Import failed", isPresented: .constant(importError != nil)) {
                Button("OK") { importError = nil }
            } message: {
                Text(importError ?? "")
            }
        }
        .onAppear { songs = ReferenceStore.shared.list() }
    }

    private func importMidiFile(_ url: URL) {
        guard let data = try? Data(contentsOf: url) else { return }
        let name = url.deletingPathExtension().lastPathComponent
        if let score = HelpersKt.parseMidiData(data: data, title: name) {
            let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(12).description
            ReferenceStore.shared.save(score, id: id)
            songs = ReferenceStore.shared.list()
            syncMessage = "Imported \(name)"
        } else {
            importError = "Could not read that file as MIDI."
        }
    }

    private func sync() async {
        syncing = true
        syncMessage = nil
        do {
            let api = ApiClient(baseUrl: Defaults.shared.apiUrl, apiKey: Defaults.shared.apiKey, deviceId: SettingsStore.deviceId)
            let remote = try await api.songs()
            var added = 0
            for s in remote {
                let song = try await api.cloudSong(id: s.id)
                let score = ReferenceScore(
                    title: song.title,
                    bpm: Int32(song.bpm),
                    notes: song.notes.map { NoteEvent(midi: $0.midi, startMs: $0.startMs, durationMs: $0.durationMs, velocity: $0.velocity) },
                    beatsPerBar: Int32(song.beatsPerBar),
                    beatUnit: Int32(song.beatUnit),
                    ppq: 480,
                    tempoMap: [],
                )
                ReferenceStore.shared.save(score, id: s.id)
                added += 1
            }
            songs = ReferenceStore.shared.list()
            syncMessage = added > 0 ? "Synced \(added) song\(added == 1 ? "" : "s") from the cloud." : "Already up to date."
        } catch {
            syncMessage = "Sync failed — check your connection."
        }
        syncing = false
    }
}

/// A row-level song summary (mirrors the shared ReferenceStore listing).
struct SongInfo: Identifiable, Hashable {
    let id: String
    let title: String
    let noteCount: Int
    let bpm: Int
}

/// Practice screen for a specific song: the shared PracticeCore running on
/// the iOS mic, with live verdicts, drift detection and the mode switch.
/// This is the product's heart.
struct PracticeScreen: View {
    let song: SongInfo

    @State private var isRunning = false
    @State private var lastMessage: String?
    @State private var heard: String = "—"
    @State private var nextNote: String = "—"
    @State private var nextBar: Int = 1
    @State private var cursor: Int = 0
    @State private var total: Int = 1
    @State private var strictChecking = true
    @State private var driftFlash = false
    @State private var practiceCore: PracticeCore?
    @State private var pollTimer: Timer?
    @State private var score: ReferenceScore?
    @State private var verdictMap: [NoteEvent: Verdict] = [:]
    @State private var loopStart: Int?
    @State private var loopActive: (Int, Int)?

    var body: some View {
        VStack(spacing: 16) {
            // Next-note card: the one thing a learner glances at.
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(nextNote)
                            .font(.system(size: 48, weight: .bold, design: .rounded))
                        Text("bar \(nextBar) · next note")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("Hear it") {
                        Task { try? await practiceCore?.hearExpected() }
                    }
                    .buttonStyle(.bordered)
                    .font(.caption)
                }
            }
            .padding()
            .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))

            // Follow-along grand staff: the score scrolls under the playhead.
            if let sc = score {
                StaffFollowView(
                    notes: sc.notes.map { $0 as NoteEvent },
                    bpm: Int(sc.bpm),
                    timeMs: (practiceCore?.timeMs.value as? Int64) ?? 0,
                    expectedNote: practiceCore?.expectedNow,
                    verdictFor: verdictMap,
                )
                .frame(height: 260)
                .clipShape(RoundedRectangle(cornerRadius: 14))
            }

            // Status line
            Text(lastMessage ?? (isRunning
                ? "Waiting for you — play the highlighted note when you're ready."
                : "Press Start — NoteCoach waits and follows your playing."))
                .font(.body)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding()
                .background(
                    RoundedRectangle(cornerRadius: 12)
                        .fill(.quaternary.opacity(0.5))
                )

            HStack {
                Text("Heard: \(heard)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Spacer()
                Text("\(cursor) / \(total)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ProgressView(value: Double(cursor), total: Double(max(total, 1)))

            Toggle("Check every note", isOn: $strictChecking)
                .onChange(of: strictChecking) { practiceCore?.strictChecking = $0 }
                .padding(.horizontal)

            // Section loop: drill a passage without restarting the session.
            HStack(spacing: 10) {
                Button(loopStart == nil ? "Loop from here" : "Loop from note \(loopStart! + 1)") {
                    loopActive = nil
                    practiceCore?.clearLoop()
                    loopStart = cursor
                }
                .buttonStyle(.bordered)
                Button("Loop to here") {
                    if let a = loopStart {
                        practiceCore?.setLoop(startIndex: Int32(a), endIndexInclusive: Int32(cursor))
                        loopActive = (a, cursor)
                        loopStart = nil
                    }
                }
                .buttonStyle(.bordered)
                .disabled(loopStart == nil)
            }
            if let (a, b) = loopActive {
                HStack {
                    Text("Looping notes \(a + 1)–\(b + 1)")
                        .font(.caption).foregroundStyle(.blue)
                    Spacer()
                    Button("Clear loop") {
                        practiceCore?.clearLoop()
                        loopActive = nil
                    }
                    .font(.caption)
                }
            }

            Button {
                toggleSession()
            } label: {
                Text(isRunning ? "Stop" : "Start")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 6)
            }
            .buttonStyle(.borderedProminent)

            Spacer()
        }
        .padding()
        .navigationTitle(song.title)
        .navigationBarTitleDisplayMode(.inline)
        .overlay {
            if driftFlash {
                Color.red.opacity(0.3)
                    .ignoresSafeArea()
                    .transition(.opacity)
            }
        }
        .onAppear {
            if let loaded = ReferenceStore.shared.load(id: song.id) {
                score = loaded
                let tuning = ReferenceStore.shared.tuning()
                let mic = IosMicStream(tuning: tuning)
                practiceCore = PracticeCore(
                    reference: loaded,
                    melodyLine: true,
                    tuning: tuning,
                    mic: mic,
                    synth: nil,
                )
                total = Int(practiceCore?.totalNotes ?? 0)
                startPolling()
            }
        }
        .onDisappear {
            pollTimer?.invalidate()
            practiceCore?.stopSession()
        }
    }

    private func toggleSession() {
        guard let core = practiceCore else { return }
        if isRunning {
            core.stopSession()
            isRunning = false
        } else {
            let ok = IosMicStreamKt.ensureAudioSessionActive()
            if ok {
                core.startSession(scope: HelpersKt.createMainScope())
                isRunning = true
            } else {
                lastMessage = "Microphone permission needed — grant it in Settings."
            }
        }
    }

    /// Timer-based observation of the core's state — simple, reliable, and
    /// avoids the complex StateFlow→AsyncSequence interop. 10 Hz is plenty:
    /// the engine emits at ~43 Hz internally; 10 fps is smooth for UI.
    private func startPolling() {
        pollTimer?.invalidate()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { _ in
            guard let c = practiceCore else { return }
            cursor = Int(c.cursor.value as? Int32 ?? 0)
            strictChecking = c.strictChecking

            if let last = c.lastEvent.value as? FeedbackEvent {
                lastMessage = last.message
                if let exp = last.expected { verdictMap[exp] = last.verdict }
                if last.message.contains("Drifted") || last.message.contains("Back on track") {
                    withAnimation(.easeOut(duration: 0.2)) { driftFlash = true }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) {
                        withAnimation(.easeOut(duration: 0.6)) { driftFlash = false }
                    }
                }
            }

            if let h = c.latestHeard.value as? PlayedNote {
                heard = noteName(Int(truncatingIfNeeded: h.midi))
            }

            if let expected = c.expectedNow {
                nextNote = noteName(Int(expected.midi))
                nextBar = Int(c.follower.barOf(note: expected))
            } else if c.finished {
                nextNote = "Done"
            }
        }
    }
}



// MARK: - helpers

func noteName(_ midi: Int) -> String {
    let names = ["C", "C\u{266F}", "D", "D\u{266F}", "E", "F", "F\u{266F}", "G", "G\u{266F}", "A", "A\u{266F}", "B"]
    let name = names[midi % 12]
    let octave = midi / 12 - 1
    return "\(name)\(octave)"
}

