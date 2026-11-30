import SwiftUI
import Shared

// MARK: - Staff geometry (mirrors the Android StaffFollowView)

private let STEP_OF_PC: [Int] = [0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6]

/// Diatonic staff step where middle C (MIDI 60) is 0. One step = one line or space.
func staffStep(_ midi: Int) -> Int {
    let pc = ((midi % 12) + 12) % 12
    return (midi / 12 - 5) * 7 + STEP_OF_PC[pc]
}

private let SPLIT_MIDI = 60
private let TREBLE_BOTTOM_STEP = 2   // E4
private let BASS_BOTTOM_STEP = -10   // G2
private let STAFF_SPAN_STEPS = 8     // bottom .. top line of one staff
private let STAFF_GAP_STEPS = 7      // space between the two staves

private func isTreble(_ midi: Int) -> Bool { midi >= SPLIT_MIDI }

func verdictColor(_ v: Verdict) -> Color {
    if v == Verdict.correct { return Color(red: 0x4A / 255, green: 0xDE / 255, blue: 0x80 / 255) }
    if v == Verdict.wrongNote { return Color(red: 1, green: 0x6B / 255, blue: 0x6B / 255) }
    if v == Verdict.wrongOctave { return Color(red: 1, green: 0xA9 / 255, blue: 0x4D / 255) }
    if v == Verdict.extra { return Color(red: 1, green: 0xD4 / 255, blue: 0x3B / 255) }
    if v == Verdict.missed { return Color(red: 0x8A / 255, green: 0x93 / 255, blue: 0xA8 / 255) }
    return .gray
}

// MARK: - The follow-along grand staff

/// A scrolling grand staff that follows the session playhead — the SwiftUI
/// port of the Android `StaffFollowView`. Time-proportional horizontal layout,
/// two staves, drawn clefs, ledger lines, stems, noteheads coloured by verdict,
/// the expected note highlighted, and the playhead crossing both staves.
struct StaffFollowView: View {
    let notes: [NoteEvent]
    let bpm: Int
    let timeMs: Int64
    let expectedNote: NoteEvent?
    let verdictFor: [NoteEvent: Verdict]

    var body: some View {
        GeometryReader { geo in
            StaffCanvas(geo: geo.size, notes: notes, bpm: bpm, timeMs: timeMs,
                        expectedNote: expectedNote, verdictFor: verdictFor)
        }
    }

    /// The actual canvas — all geometry computed here, outside ViewBuilder.
    private struct StaffCanvas: View {
        let geo: CGSize
        let notes: [NoteEvent]
        let bpm: Int
        let timeMs: Int64
        let expectedNote: NoteEvent?
        let verdictFor: [NoteEvent: Verdict]

        var body: some View {
            Canvas { ctx, size in
            let w = geo.width
            let h = geo.height
            let gutter = 46.0
            let stepPx = 6.5
            let beatPx = 64.0
            let beatMs = 60_000.0 / Double(max(bpm, 20))
            let pxPerMs = beatPx / beatMs
            let barMs = 4.0 * beatMs
            let endMs = (notes.map { $0.startMs + $0.durationMs }.max() ?? 0) + 4 * beatMs
            let scoreWidth = endMs * pxPerMs
            let viewportW = max(w - gutter, 1)
            let anchorOffset = gutter + viewportW * 0.28
            let desired = Double(timeMs) * pxPerMs - (anchorOffset - gutter)
            let maxScroll = max(0, scoreWidth - viewportW)
            let scroll = min(max(desired, 0), maxScroll)

            let rigSteps = Double(STAFF_SPAN_STEPS + STAFF_GAP_STEPS + STAFF_SPAN_STEPS)
            let rigTop = max((h - rigSteps * stepPx) / 2, 2 * stepPx)
            let trebleTop = rigTop
            let trebleBottom = rigTop + Double(STAFF_SPAN_STEPS) * stepPx
            let bassTop = trebleBottom + Double(STAFF_GAP_STEPS) * stepPx
            let bassBottom = bassTop + Double(STAFF_SPAN_STEPS) * stepPx
            let trebleMiddle = trebleBottom - Double(STAFF_SPAN_STEPS / 2) * stepPx
            let bassMiddle = bassBottom - Double(STAFF_SPAN_STEPS / 2) * stepPx

            func yOf(_ step: Int, treble: Bool) -> Double {
                if treble { return trebleMiddle - Double(step - 6) * stepPx }
                return bassMiddle - Double(step + 6) * stepPx
            }
            func xOf(_ tMs: Double) -> Double { gutter + tMs * pxPerMs - scroll }

            let noteW = 1.8 * stepPx
            let noteH = 1.95 * stepPx
            let clefX = 14.0


                let ink = Color.primary.opacity(0.85)
                let line = ink.opacity(0.7)
                let muted = ink.opacity(0.5)

                // background
                ctx.fill(
                    Path(CGRect(origin: .zero, size: size)),
                    with: .color(.secondary.opacity(0.12)),
                )

                // staff lines
                for i in 0...4 {
                    let yT = trebleBottom - Double(8 - i * 2) * stepPx
                    let yB = bassBottom - Double(8 - i * 2) * stepPx
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: 0, y: yT)); p.addLine(to: CGPoint(x: w, y: yT))
                    }, with: .color(line), lineWidth: 1)
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: 0, y: yB)); p.addLine(to: CGPoint(x: w, y: yB))
                    }, with: .color(line), lineWidth: 1)
                }

                // clefs (drawn geometry, no glyph fonts)
                let yG = trebleMiddle + 2 * stepPx // G4 line
                let sp = stepPx
                // stylized G-clef
                var gLower = Path()
                gLower.move(to: CGPoint(x: clefX + 1.6 * sp, y: yG + 4.2 * sp))
                gLower.addCurve(to: CGPoint(x: clefX - 1.2 * sp, y: yG + 2.2 * sp),
                                 control1: CGPoint(x: clefX + 0.2 * sp, y: yG + 4.6 * sp),
                                 control2: CGPoint(x: clefX - 1.2 * sp, y: yG + 3.4 * sp))
                gLower.addCurve(to: CGPoint(x: clefX + 1.4 * sp, y: yG - 1.6 * sp),
                                 control1: CGPoint(x: clefX - 1.2 * sp, y: yG + 0.6 * sp),
                                 control2: CGPoint(x: clefX + 1.4 * sp, y: yG + 0.2 * sp))
                gLower.addCurve(to: CGPoint(x: clefX - 1.6 * sp, y: yG - 0.2 * sp),
                                 control1: CGPoint(x: clefX + 1.4 * sp, y: yG - 3.4 * sp),
                                 control2: CGPoint(x: clefX - 1.6 * sp, y: yG - 2.2 * sp))
                gLower.addCurve(to: CGPoint(x: clefX + 1.1 * sp, y: yG + 0.9 * sp),
                                 control1: CGPoint(x: clefX - 1.6 * sp, y: yG + 1.4 * sp),
                                 control2: CGPoint(x: clefX + 0.4 * sp, y: yG + 1.7 * sp))
                ctx.stroke(gLower, with: .color(ink), style: StrokeStyle(lineWidth: 0.95 * sp, lineCap: .round, lineJoin: .round))
                var gUpper = Path()
                gUpper.move(to: CGPoint(x: clefX - 1.6 * sp, y: yG - 0.2 * sp))
                gUpper.addCurve(to: CGPoint(x: clefX + 0.8 * sp, y: yG - 6.4 * sp),
                                 control1: CGPoint(x: clefX - 2.0 * sp, y: yG - 2.6 * sp),
                                 control2: CGPoint(x: clefX + 0.6 * sp, y: yG - 4.0 * sp))
                gUpper.addCurve(to: CGPoint(x: clefX - 0.8 * sp, y: yG - 6.6 * sp),
                                 control1: CGPoint(x: clefX + 1.0 * sp, y: yG - 8.2 * sp),
                                 control2: CGPoint(x: clefX - 0.6 * sp, y: yG - 8.4 * sp))
                ctx.stroke(gUpper, with: .color(ink), style: StrokeStyle(lineWidth: 0.95 * sp, lineCap: .round, lineJoin: .round))
                ctx.fill(Path(ellipseIn: CGRect(x: clefX + 1.1 * sp - 0.75 * sp,
                                                y: yG + 0.9 * sp - 0.75 * sp,
                                                width: 1.5 * sp, height: 1.5 * sp)),
                           with: .color(ink))

                // bass clef: body crescent + dot on F line + two dots
                let yF = bassTop + 2 * stepPx
                ctx.fill(Path(ellipseIn: CGRect(x: clefX - 1.4 * sp, y: yF + 0.2 * sp,
                                                width: 3.6 * sp, height: 4.4 * sp)),
                           with: .color(ink))
                ctx.fill(Path(ellipseIn: CGRect(x: clefX - 2.0 * sp, y: yF - 1.6 * sp,
                                                width: 3.8 * sp, height: 4.4 * sp)),
                           with: .color(.secondary.opacity(0.12)))
                ctx.fill(Path(ellipseIn: CGRect(x: clefX - 1.05 * sp, y: yF - 1.05 * sp,
                                                width: 2.1 * sp, height: 2.1 * sp)),
                           with: .color(ink))
                for dy in [-1.0, 1.0] {
                    ctx.fill(Path(ellipseIn: CGRect(x: clefX + 2.6 * sp - 0.42 * sp,
                                                    y: yF + dy * sp - 0.42 * sp,
                                                    width: 0.84 * sp, height: 0.84 * sp)),
                               with: .color(ink))
                }

                // beat grid + barlines + measure numbers
                let tMin = max(0, scroll / pxPerMs)
                let tMax = (scroll + viewportW) / pxPerMs
                let firstBeat = max(0, Int(floor(tMin / beatMs)))
                let lastBeat = Int(ceil(tMax / beatMs))
                for b in firstBeat...lastBeat {
                    let x = xOf(Double(b) * beatMs)
                    if x < gutter - 2 || x > w + 2 { continue }
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: x, y: trebleTop)); p.addLine(to: CGPoint(x: x, y: bassBottom))
                    }, with: .color(line.opacity(0.3)), lineWidth: 0.6)
                }
                let firstBar = max(0, Int(floor(tMin / barMs)))
                let lastBar = Int(ceil(tMax / barMs))
                for m in firstBar...lastBar {
                    let x = xOf(Double(m) * barMs)
                    if x < gutter - 2 || x > w + 2 { continue }
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: x, y: trebleTop)); p.addLine(to: CGPoint(x: x, y: bassBottom))
                    }, with: .color(line), lineWidth: 1.4)
                    let label = "\(m + 1)"
                    ctx.draw(
                        Text(label).font(.system(size: 1.35 * stepPx)).foregroundStyle(muted),
                        at: CGPoint(x: x + 0.7 * stepPx, y: trebleTop - 0.4 * stepPx),
                        anchor: .topLeading,
                    )
                }

                // expected-note highlight
                if let expected = expectedNote {
                    let treble = isTreble(Int(expected.midi))
                    let topY = treble ? trebleTop : bassTop
                    let bottomY = treble ? trebleBottom : bassBottom
                    let x = xOf(expected.startMs)
                    let hw = max(expected.durationMs * pxPerMs, noteW * 2.2)
                    ctx.fill(
                        Path(roundedRect: CGRect(
                            x: x - noteW * 0.9,
                            y: topY - noteH,
                            width: hw + noteW * 1.8,
                            height: (bottomY - topY) + noteH * 2,
                        ), cornerRadius: noteH * 0.5),
                        with: .color(.accentColor.opacity(0.16)),
                    )
                }

                // notes
                for note in notes {
                    let x = xOf(note.startMs)
                    if x < gutter - noteW * 4 || x > w + noteW * 4 { continue }
                    let treble = isTreble(Int(note.midi))
                    let step = staffStep(Int(note.midi))
                    let y = yOf(step, treble: treble)
                    let bottomLine = treble ? TREBLE_BOTTOM_STEP : BASS_BOTTOM_STEP
                    let topLine = bottomLine + STAFF_SPAN_STEPS
                    let middleStep = bottomLine + STAFF_SPAN_STEPS / 2
                    let verdict = verdictFor[note]
                    let isCurrent = note == expectedNote
                    let color: Color = verdict != nil ? verdictColor(verdict!) : (isCurrent ? .accentColor : ink.opacity(0.88))

                    // ledger lines
                    if step < bottomLine {
                        var l = bottomLine - 2
                        while l >= step {
                            ctx.stroke(Path { p in
                                p.move(to: CGPoint(x: x - noteW * 0.95, y: yOf(l, treble: treble)))
                                p.addLine(to: CGPoint(x: x + noteW * 0.95, y: yOf(l, treble: treble)))
                            }, with: .color(line), lineWidth: 1.2)
                            l -= 2
                        }
                    } else if step > topLine {
                        var l = topLine + 2
                        while l <= step {
                            ctx.stroke(Path { p in
                                p.move(to: CGPoint(x: x - noteW * 0.95, y: yOf(l, treble: treble)))
                                p.addLine(to: CGPoint(x: x + noteW * 0.95, y: yOf(l, treble: treble)))
                            }, with: .color(line), lineWidth: 1.2)
                            l += 2
                        }
                    }

                    // stem
                    let stemUp = step <= middleStep
                    let sx = stemUp ? x + noteW / 2 - 0.5 : x - noteW / 2 + 0.5
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: sx, y: y))
                        p.addLine(to: CGPoint(x: sx, y: stemUp ? y - 6 * stepPx : y + 6 * stepPx))
                    }, with: .color(color), style: StrokeStyle(lineWidth: 1.3, lineCap: .butt))

                    // notehead (hollow for long values), rotated -18°
                    let hollow = note.durationMs >= beatMs * 1.8
                    let headRect = CGRect(x: x - noteW / 2, y: y - noteH / 2, width: noteW, height: noteH)
                    let head = Path(ellipseIn: headRect).applying(CGAffineTransform(rotationAngle: -0.314).translatedBy(x: x, y: y))
                    if hollow {
                        ctx.fill(head, with: .color(.secondary.opacity(0.12)))
                        ctx.stroke(head, with: .color(color), lineWidth: 1.4)
                    } else {
                        ctx.fill(head, with: .color(color))
                    }

                    // letter inside the head
                    let pc = Int(note.midi) % 12
                    let letter = ["C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"][pc]
                    ctx.draw(
                        Text(letter).font(.system(size: letter.count > 1 ? 1.15 * stepPx : 1.35 * stepPx, weight: .bold)),
                        at: CGPoint(x: x, y: y),
                        anchor: .center,
                    )
                }

                // playhead across both staves
                let phX = xOf(Double(timeMs))
                if phX >= gutter - 2 && phX <= w + 2 {
                    let phTop = trebleTop - noteH * 1.4
                    ctx.stroke(Path { p in
                        p.move(to: CGPoint(x: phX, y: phTop))
                        p.addLine(to: CGPoint(x: phX, y: bassBottom + noteH * 1.4))
                    }, with: .color(.accentColor), style: StrokeStyle(lineWidth: 1.6, lineCap: .round))
                    ctx.fill(Path(ellipseIn: CGRect(x: phX - 2.4, y: phTop - 2.4, width: 4.8, height: 4.8)),
                             with: .color(.accentColor))
                }

                // gutter divider + time signature
                ctx.stroke(Path { p in
                    p.move(to: CGPoint(x: gutter, y: trebleTop - noteH * 1.4))
                    p.addLine(to: CGPoint(x: gutter, y: bassBottom + noteH * 1.4))
                }, with: .color(line.opacity(0.45)), lineWidth: 1)
                let tsX = gutter * 0.76
                ctx.draw(Text("4").font(.system(size: 4.4 * stepPx, weight: .bold)).foregroundStyle(ink),
                         at: CGPoint(x: tsX, y: trebleMiddle - 2 * stepPx), anchor: .center)
                ctx.draw(Text("4").font(.system(size: 4.4 * stepPx, weight: .bold)).foregroundStyle(ink),
                         at: CGPoint(x: tsX, y: bassMiddle + 2 * stepPx), anchor: .center)
            }
        }
    }
}