import SwiftUI

// ───────────────────── timed messages: opens later, or self-destructs after it's opened ─────────────────────
//
// Mirror of android-app/.../TimedMessage.kt.
//
// "Opens later" is the seal's own timelock: reveal_at is signed into the seal and the gateways
// withhold the key until then, so it can't be opened early whatever app the other person runs.
// The time counts from Send (a preset) or is a picked date.
//
// "Self-destruct" counts from the moment the other person first SEES the message, not from Send,
// as in Telegram's secret chats. Only their phone knows that moment, so it can't be a gateway
// deadline: the time travels sealed inside the message, in front of its text (BurnMark), and the
// apps keep to it. In a 1:1 chat the sender's copy starts the same countdown when the read
// receipt comes back; in a group every copy, the sender's too, starts when it is first shown.
// (Until 2026-12-06 self-destruct was a deadline counted from Send, signed into the seal as
// destroy_at and kept by the gateways; anything sent that way still burns as it did.)

/// Self-destruct "View once": shown until the reader leaves the chat, then gone.
let BURN_VIEW_ONCE: Int64 = -1

/// The longest burn the apps accept, so a silly number can't overflow a deadline.
private let MAX_BURN: Int64 = 30 * 86_400

/// A message that burns a set time after it is first seen carries that time in front of its text,
/// sealed with it: DLE, the seconds (or -1 for view once), DLE, then the text. Inside a group
/// message it sits in front of the body, after the group envelope (Groups.swift), and in front of
/// a photo's caption.
enum BurnMark {
    private static let mark: Character = "\u{10}"

    static func wrap(_ after: Int64, _ text: String) -> String {
        after == 0 ? text : "\(mark)\(after)\(mark)\(text)"
    }

    /// (seconds after it's opened, or BURN_VIEW_ONCE, or 0 for none, and the text without the mark).
    static func split(_ text: String) -> (Int64, String) {
        guard text.first == mark else { return (0, text) }
        let rest = text.dropFirst()
        guard let end = rest.firstIndex(of: mark), let n = Int64(rest[rest.startIndex..<end]) else { return (0, text) }
        if n != BURN_VIEW_ONCE && n <= 0 { return (0, text) }
        return (min(n, MAX_BURN), String(rest[rest.index(after: end)...]))
    }
}

/// A message whose time ran out off screen is dropped this long after it (its burn takes 1.5 s on screen).
let BURN_SWEEP_SECS: Int64 = 3

/// What the opened-message list keeps of a message's text (only its id is ever read): nothing, for
/// one meant to disappear.
func keptText(_ text: String, _ burnAfter: Int64, _ destroyAt: Int64) -> String {
    burnAfter != 0 || destroyAt > 0 ? "" : text
}

/// When a message that burns `after` seconds after it's opened, opened at `now`, burns. View once: at once.
func burnDeadline(_ after: Int64, _ now: Int64) -> Int64 { after == BURN_VIEW_ONCE ? now : now + after }

/// "10 sec", "5 min", "1 hour", "24 hours", "7 days", "View once".
func burnShort(_ after: Int64) -> String {
    if after == BURN_VIEW_ONCE { return "View once" }
    if after < 60 { return "\(after) sec" }
    if after < 3600 { return "\(after / 60) min" }
    if after <= 86_400 { return after == 3600 ? "1 hour" : "\(after / 3600) hours" }
    return "\(after / 86_400) days"
}

/// "today at 7:30 AM", "tomorrow at 9:00 AM", "Fri 12 Dec at 3:00 PM".
func opensLabel(_ at: Int64, _ now: Int64) -> String {
    let when = Date(timeIntervalSince1970: TimeInterval(at))
    let time = DateFormatter()
    time.dateFormat = "h:mm a"
    let t = time.string(from: when)
    let cal = Calendar.current
    let today = Date(timeIntervalSince1970: TimeInterval(now))
    if cal.isDate(when, inSameDayAs: today) { return "today at \(t)" }
    if let tomorrow = cal.date(byAdding: .day, value: 1, to: today), cal.isDate(when, inSameDayAs: tomorrow) {
        return "tomorrow at \(t)"
    }
    let day = DateFormatter()
    day.dateFormat = "EEE d MMM"
    return "\(day.string(from: when)) at \(t)"
}

private let laterPresets: [(String, Int64)] = [
    ("1 min", 60), ("5 min", 300), ("10 min", 600), ("1 hour", 3_600),
    ("1 day", 86_400), ("3 days", 259_200), ("1 week", 604_800),
]
private let burnPresets: [Int64] = [BURN_VIEW_ONCE, 10, 30, 60, 300, 3_600, 86_400, 604_800]

/// What the clock in the message box is set to, for the NEXT message only.
struct TimedState: Equatable {
    /// The tab: false = opens later, true = self-destruct. The choice on the other tab is ignored.
    var selfDestruct = false
    /// Opens later: this many seconds after Send (a preset), or 0.
    var laterSecs: Int64 = 0
    /// Opens later at a picked date and time (unix secs), or 0.
    var laterAt: Int64 = 0
    /// Self-destruct: seconds after it's opened, BURN_VIEW_ONCE, or 0 for none.
    var burnAfter: Int64 = 0

    var armed: Bool { selfDestruct ? burnAfter != 0 : laterSecs > 0 || laterAt > 0 }

    /// The seal's reveal_at for a message sent at `now`, or 0.
    func revealAt(_ now: Int64) -> Int64 {
        if selfDestruct { return 0 }
        if laterAt > 0 { return laterAt }
        return laterSecs > 0 ? now + laterSecs : 0
    }

    /// What goes in the BurnMark, or 0.
    var burn: Int64 { selfDestruct ? burnAfter : 0 }

    /// After a send: nothing chosen, on the same tab.
    func cleared() -> TimedState { TimedState(selfDestruct: selfDestruct) }

    /// The line above the message box while the panel is closed, or nil.
    func label(_ now: Int64) -> String? {
        guard armed else { return nil }
        if selfDestruct { return burnAfter == BURN_VIEW_ONCE ? "View once" : "Disappears \(burnShort(burnAfter)) after opening" }
        if laterAt > 0 { return "Opens \(opensLabel(laterAt, now))" }
        let name = laterPresets.first { $0.1 == laterSecs }?.0 ?? burnShort(laterSecs)
        return "Opens \(name) after sending"
    }
}

private let laterBlue = Color(hex: 0x0D4F8B)
private let laterTint = Color(hex: 0xE4EEF9)
private let burnOrange = Color(hex: 0xC2410C)
private let burnTint = Color(hex: 0xFCEBE2)
private let chipPicked = Color(hex: 0x111827)
private let chipEdge = Color(hex: 0xDCE1E7)
private let bodyInk = Color(hex: 0x334155)

/// The clock's panel, above the message box: the two tabs and a close button, then ONE row of
/// times that scrolls sideways, then a line saying what the choice does. A choice is kept for the
/// next message (the clock shows a dot) until it is sent, or taken back by tapping it again.
/// `who` is the other person's name, nil in a group.
struct TimedPanel: View {
    @Binding var state: TimedState
    let who: String?
    let now: Int64
    let onClose: () -> Void
    @State private var pickingDate = false
    @State private var pickDate = Date().addingTimeInterval(3600)

    private var sd: Bool { state.selfDestruct }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 6) {
                tabs
                Button(action: onClose) {
                    Image(systemName: "xmark").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk)
                        .frame(width: 36, height: 36)
                }
                .accessibilityLabel("Close")
            }
            .padding(.leading, 14).padding(.trailing, 6)

            // Each tab has a row of its own, so switching tabs starts the row from the left.
            Group { if sd { burnRow } else { laterRow } }
                .id(sd)
                .transition(.opacity)

            if state.armed {
                note.padding(.horizontal, 14)
                    .transition(.opacity.combined(with: .move(edge: .bottom)))
            }
        }
        .padding(.top, 12).padding(.bottom, 2)
        .animation(.spring(response: 0.32, dampingFraction: 0.82), value: state)
        .sheet(isPresented: $pickingDate) { dateSheet }
    }

    /// The two tabs: the coloured half slides across to the one picked.
    private var tabs: some View {
        GeometryReader { g in
            let half = (g.size.width - 6) / 2
            ZStack(alignment: .leading) {
                RoundedRectangle(cornerRadius: 10).fill(sd ? burnOrange : laterBlue)
                    .frame(width: half).offset(x: sd ? half : 0)
                HStack(spacing: 0) {
                    tab("Opens later", "lock", on: !sd) { state.selfDestruct = false }
                    tab("Self-destruct", "sun.max", on: sd) { state.selfDestruct = true }
                }
            }
            .frame(width: g.size.width - 6, height: g.size.height - 6)
            .padding(3)
        }
        .frame(height: 42)
        .background(Color(hex: 0xF3F5F8))
        .clipShape(RoundedRectangle(cornerRadius: 13))
        .overlay(RoundedRectangle(cornerRadius: 13).stroke(Color(hex: 0xE4E8ED), lineWidth: 1))
    }

    private func tab(_ label: String, _ icon: String, on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 7) {
                Image(systemName: icon).font(.system(size: 15, weight: .semibold))
                Text(label).font(.system(size: 14, weight: on ? .bold : .semibold)).lineLimit(1)
            }
            .foregroundColor(on ? .white : .dvSub)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    /// One row of times, scrolled sideways. A choice further along than the screen shows (7 days,
    /// a picked date) is brought into view.
    private func row<Content: View>(picked: Int?, @ViewBuilder _ content: () -> Content) -> some View {
        let inner = content() // built here: ScrollViewReader keeps its closure
        return ScrollViewReader { proxy in
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) { inner }
                    .padding(.horizontal, 14)
            }
            .onAppear {
                if let picked, picked >= 4 { proxy.scrollTo(picked, anchor: .trailing) }
            }
        }
    }

    /// Opens later: seven presets and "Pick date".
    private var laterRow: some View {
        let picked: Int? = state.laterAt > 0 ? laterPresets.count : laterPresets.firstIndex(where: { $0.1 == state.laterSecs })
        return row(picked: picked) {
            ForEach(Array(laterPresets.enumerated()), id: \.offset) { i, p in
                let on = state.laterAt == 0 && state.laterSecs == p.1
                chip(p.0, on: on) {
                    state.laterSecs = on ? 0 : p.1
                    state.laterAt = 0
                }
                .id(i)
            }
            let at = state.laterAt
            chip(at > 0 ? dayMonth(at) : "Pick date", on: at > 0, icon: "calendar") {
                // A picked date is taken back like a preset; otherwise pick one.
                if at > now {
                    state.laterAt = 0
                } else {
                    pickDate = Date().addingTimeInterval(3600)
                    pickingDate = true
                }
            }
            .id(laterPresets.count)
        }
    }

    /// Self-destruct: view once and seven times after it's opened.
    private var burnRow: some View {
        row(picked: burnPresets.firstIndex(of: state.burnAfter)) {
            ForEach(Array(burnPresets.enumerated()), id: \.offset) { i, secs in
                let on = state.burnAfter == secs
                chip(secs == 86_400 ? "24 hours" : burnShort(secs), on: on) {
                    state.burnAfter = on ? 0 : secs
                }
                .id(i)
            }
        }
    }

    private func chip(_ label: String, on: Bool, icon: String? = nil, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if let icon { Image(systemName: icon).font(.system(size: 13, weight: .semibold)) }
                Text(label).font(.system(size: 14, weight: on ? .bold : .semibold)).lineLimit(1).fixedSize()
            }
            .foregroundColor(on ? .white : .dvInk)
            .padding(.horizontal, 14)
            .frame(height: 38)
            .background(on ? chipPicked : Color.white)
            .clipShape(RoundedRectangle(cornerRadius: 11))
            .overlay(RoundedRectangle(cornerRadius: 11).stroke(on ? chipPicked : chipEdge, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    /// What the choice does, in one line: when it opens, or when it goes.
    private var note: some View {
        let text: (String, String) = {
            if !sd { return ("Opens \(opensLabel(state.revealAt(now), now))", " — locked for \(who ?? "everyone") until then.") }
            if state.burnAfter == BURN_VIEW_ONCE { return ("View once", " — gone when \(who ?? "each person") leaves the chat.") }
            return ("Gone \(burnShort(state.burnAfter)) after \(who ?? "each person") opens it", " — not from sending.")
        }()
        return HStack(spacing: 10) {
            Image(systemName: sd ? "sun.max" : "lock").font(.system(size: 13, weight: .semibold)).foregroundColor(.white)
                .frame(width: 26, height: 26).background(sd ? burnOrange : laterBlue)
                .clipShape(RoundedRectangle(cornerRadius: 7))
            (Text(text.0).font(.system(size: 13, weight: .bold)).foregroundColor(.dvInk)
                + Text(text.1).font(.system(size: 13)).foregroundColor(bodyInk))
                .lineLimit(2)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 10).padding(.vertical, 8)
        .background(sd ? burnTint : laterTint)
        .clipShape(RoundedRectangle(cornerRadius: 12))
    }

    private func dayMonth(_ at: Int64) -> String {
        let f = DateFormatter()
        f.dateFormat = "d MMM"
        return f.string(from: Date(timeIntervalSince1970: TimeInterval(at)))
    }

    /// "Pick date": a calendar and a clock. Only a time in the future is accepted.
    private var dateSheet: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Text("Pick date & time").font(.system(size: 18, weight: .bold)).foregroundColor(.dvInk)
                Spacer()
                Button("Cancel") { pickingDate = false }.foregroundColor(.dvSub)
            }
            DatePicker("", selection: $pickDate, in: Date().addingTimeInterval(60)...,
                       displayedComponents: [.date, .hourAndMinute])
                .datePickerStyle(.graphical)
                .labelsHidden()
                .tint(.dvBlue)
            Button(action: {
                let at = Int64(pickDate.timeIntervalSince1970)
                guard at > Int64(Date().timeIntervalSince1970) else { return }
                state.selfDestruct = false
                state.laterAt = at
                state.laterSecs = 0
                pickingDate = false
            }) {
                Text("Opens " + pickDate.formatted(date: .abbreviated, time: .shortened))
                    .font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                    .frame(maxWidth: .infinity).padding(.vertical, 14)
                    .background(Color.dvBlue).clipShape(RoundedRectangle(cornerRadius: 10))
            }
            Spacer(minLength: 0)
        }
        .padding(20)
        .presentationDetents([.height(580)])
    }
}
