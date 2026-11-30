# NoteCoach for iPhone & iPad

Native SwiftUI shell over the **shared Kotlin engine** (`shared/`, the same
code Android runs — detectors, follower, tuning, MIDI, 107 tests guard it).

## Build & run

```sh
# 1. Build the Kotlin framework (any config; Xcode's preBuild script also does this):
./gradlew :shared:embedAndSignAppleFrameworkForXcode   # run from repo root, needs Xcode env

# 2. Generate + open the Xcode project:
cd ios && xcodegen generate && open NoteCoach.xcodeproj

# 3. Run: pick any iPhone/iPad simulator (or a signed device), Cmd+R.
```

CLI-only build (no Xcode GUI): 
```sh
xcodebuild -project ios/NoteCoach.xcodeproj -target NoteCoach -sdk iphonesimulator -arch arm64 \
  -configuration Debug CODE_SIGNING_ALLOWED=NO build
```

## What's in

- **Library** — local songs + cloud sync (pull from the server) + MIDI file import + pull-to-refresh.
- **Scan** — photograph a page → server OMR (Oemer) → library → editor review.
- **Practice** — grand-staff follow-along (Canvas), next-note card, verdict colors,
  drift flash, check-every-note vs silent-follow mode, section loops, Hear-note.
- **Settings** — server URL/key with Save & test, one-tap local-server (adb reverse),
  diagnostics toggle, tuning-to-piano calibration.
- **Editor** — review converted scores: note list, delete, tempo, save.

## Architecture

```
ios/NoteCoach/*.swift  ──►  Shared.framework (Kotlin/Native, arm64)
        │                        PracticeCore · ScoreFollower · FluxStrikeDetector
        │                        IosMicStream (AVAudioEngine) · TuningCalibrator · MidiParser
        ▼
   SwiftUI views
```

The mic path: AVAudioEngine tap → ring buffer → shared `FrameAnalyzer`
(FFT → salience → flux strike) → `PracticeCore` → SwiftUI state. Identical
analysis to Android, byte-for-byte the same Kotlin code.

## Notes

- Mic permission: `NSMicrophoneUsageDescription` in Info.plist; the session
  uses play-and-record/measurement mode (iOS's equivalent of UNPROCESSED).
- iPad: all orientations enabled; the tab layout adapts automatically.
- No simulator runtime installed? `xcodebuild -downloadPlatform iOS` (Apple's CDN
  was flaky at writing time) or Xcode → Settings → Components.
- Device testing needs an Apple ID in Xcode (free signing) — or run on the
  Android build, which is identical in behavior.
