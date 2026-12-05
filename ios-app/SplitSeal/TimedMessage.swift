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

/// "10 seconds", "5 minutes", "1 hour", "24 hours", "7 days".
func burnLong(_ after: Int64) -> String {
    func n(_ v: Int64, _ unit: String) -> String { v == 1 ? "1 \(unit)" : "\(v) \(unit)s" }
    if after < 60 { return n(after, "second") }
    if after < 3600 { return n(after / 60, "minute") }
    if after <= 86_400 { return n(after / 3600, "hour") } // a day reads as "24 hours"
    return n(after / 86_400, "day")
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
private let burnRows: [[Int64]] = [
    [BURN_VIEW_ONCE, 10, 30],
    [60, 300, 3_600],
    [86_400, 604_800],
]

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
private let laterTint = Color(hex: 0xE7F0FA)
private let burnOrange = Color(hex: 0xC2410C)
private let burnTint = Color(hex: 0xFDEEE6)
private let chipPicked = Color(hex: 0x111827)
private let chipEdge = Color(hex: 0xDCE1E7)
private let bodyInk = Color(hex: 0x334155)
private let faint = Color(hex: 0x6B7785)

/// The clock's panel: slides up above the message box. Two tabs, Opens later and Self-destruct;
/// a choice is kept for the next message (the clock shows a dot) until it is sent or taken back
/// by tapping it again. `who` is the other person's name, nil in a group.
struct TimedPanel: View {
    @Binding var state: TimedState
    let who: String?
    let now: Int64
    let onClose: () -> Void
    @State private var pickingDate = false
    @State private var pickDate = Date().addingTimeInterval(3600)

    private var sd: Bool { state.selfDestruct }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // Pull the handle (or the title) down to put the panel away.
            VStack(alignment: .leading, spacing: 0) {
                Capsule().fill(Color(hex: 0xD5DAE0)).frame(width: 40, height: 4)
                    .frame(maxWidth: .infinity).padding(.bottom, 8)
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Timed message").font(.system(size: 19, weight: .bold)).foregroundColor(.dvInk)
                        Text(sd ? "The message erases itself once it's been read." : "Control when this message can be read.")
                            .font(.system(size: 13)).foregroundColor(faint)
                            .id(sd).transition(.opacity)
                    }
                    Spacer()
                    Button(action: onClose) {
                        Image(systemName: "xmark").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                            .frame(width: 34, height: 34)
                    }
                    .accessibilityLabel("Close")
                    .offset(x: 8, y: -4)
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 12).onEnded { if $0.translation.height > 56 { onClose() } })

            tabs.padding(.top, 12)

            VStack(alignment: .leading, spacing: 8) {
                (Text(sd ? "DISAPPEARS AFTER OPENING" : "OPENS AFTER").font(.system(size: 11, weight: .bold)).kerning(0.6)
                    .foregroundColor(faint)
                    + Text(sd ? "  ·  starts on first view" : "  ·  from when you send it").font(.system(size: 11))
                    .foregroundColor(.dvSub))
                if sd { burnGrid } else { laterGrid }
            }
            .id(sd)
            .transition(.opacity)
            .padding(.top, 14)

            if state.armed {
                card.padding(.top, 12)
                    .transition(.opacity.combined(with: .scale(scale: 0.96, anchor: .top)))
            }

            Text(footer)
                .font(.system(size: 12)).foregroundColor(.dvSub)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.horizontal, 8).padding(.top, 10)
        }
        .padding(.horizontal, 16).padding(.top, 8).padding(.bottom, 4)
        .animation(.spring(response: 0.32, dampingFraction: 0.82), value: state)
        .sheet(isPresented: $pickingDate) { dateSheet }
    }

    private var footer: String {
        if sd { return "Screenshots can't be blocked — self-destruct only removes the message itself." }
        if let who { return "Works even if \(who) is offline — the timer runs on send." }
        return "Works even if they're offline — the timer runs on send."
    }

    /// The two tabs: the coloured half slides across to the one picked.
    private var tabs: some View {
        GeometryReader { g in
            let half = (g.size.width - 8) / 2
            ZStack(alignment: .leading) {
                RoundedRectangle(cornerRadius: 11).fill(sd ? burnOrange : laterBlue)
                    .frame(width: half).offset(x: sd ? half : 0)
                HStack(spacing: 0) {
                    tab("Opens later", "lock", on: !sd) { state.selfDestruct = false }
                    tab("Self-destruct", "sun.max", on: sd) { state.selfDestruct = true }
                }
            }
            .frame(width: g.size.width - 8, height: g.size.height - 8)
            .padding(4)
        }
        .frame(height: 50)
        .background(Color(hex: 0xF3F5F8))
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color(hex: 0xE4E8ED), lineWidth: 1))
    }

    private func tab(_ label: String, _ icon: String, on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 16, weight: .semibold))
                Text(label).font(.system(size: 15, weight: on ? .bold : .semibold))
            }
            .foregroundColor(on ? .white : .dvSub)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    /// Opens later: seven presets and "Pick date", four to a row.
    private var laterGrid: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                ForEach(laterPresets.prefix(4), id: \.1) { p in laterChip(p.0, p.1) }
            }.fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 8) {
                ForEach(laterPresets.dropFirst(4), id: \.1) { p in laterChip(p.0, p.1) }
                let picked = state.laterAt > 0
                chip(picked ? dayMonth(state.laterAt) : "Pick date", on: picked, icon: "calendar") {
                    // A picked date is taken back like a preset; otherwise pick one.
                    if picked && state.laterAt > now {
                        state.laterAt = 0
                    } else {
                        pickDate = Date().addingTimeInterval(3600)
                        pickingDate = true
                    }
                }
            }.fixedSize(horizontal: false, vertical: true)
        }
    }

    private func laterChip(_ label: String, _ secs: Int64) -> some View {
        let on = state.laterAt == 0 && state.laterSecs == secs
        return chip(label, on: on) {
            state.laterSecs = on ? 0 : secs
            state.laterAt = 0
        }
    }

    /// Self-destruct: view once and seven times after it's opened, three to a row.
    private var burnGrid: some View {
        VStack(spacing: 8) {
            ForEach(Array(burnRows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 8) {
                    ForEach(row, id: \.self) { secs in
                        chip(secs == 86_400 ? "24 hours" : burnShort(secs),
                             sub: secs == BURN_VIEW_ONCE ? "gone after reading" : nil,
                             on: state.burnAfter == secs) {
                            state.burnAfter = state.burnAfter == secs ? 0 : secs
                        }
                    }
                }.fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func chip(_ label: String, sub: String? = nil, on: Bool, icon: String? = nil,
                      _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 1) {
                HStack(spacing: 4) {
                    if let icon { Image(systemName: icon).font(.system(size: 13, weight: .medium)) }
                    Text(label).font(.system(size: icon == nil ? 14 : 13, weight: on ? .bold : .medium))
                        .lineLimit(1).minimumScaleFactor(0.8)
                }
                if let sub {
                    Text(sub).font(.system(size: 10)).foregroundColor(on ? .white.opacity(0.75) : faint)
                        .lineLimit(1).minimumScaleFactor(0.8)
                }
            }
            .foregroundColor(on ? .white : .dvInk)
            .padding(.horizontal, 2).padding(.vertical, 6)
            .frame(maxWidth: .infinity, minHeight: 46, maxHeight: .infinity)
            .background(on ? chipPicked : Color.white)
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(on ? chipPicked : chipEdge, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    /// What the choice means, in words: when it opens, or when it goes.
    private var card: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: sd ? "sun.max" : "lock").font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                .frame(width: 34, height: 34).background(sd ? burnOrange : laterBlue)
                .clipShape(RoundedRectangle(cornerRadius: 9))
            VStack(alignment: .leading, spacing: 2) {
                Text(cardTitle).font(.system(size: 15, weight: .bold)).foregroundColor(.dvInk)
                Text(cardBody).font(.system(size: 13)).foregroundColor(bodyInk)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(sd ? burnTint : laterTint)
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }

    private var cardTitle: String {
        if !sd { return "Opens \(opensLabel(state.revealAt(now), now))" }
        return state.burnAfter == BURN_VIEW_ONCE ? "Disappears after one view"
            : "Disappears \(burnLong(state.burnAfter)) after opening"
    }

    private var cardBody: String {
        if !sd { return "\(who ?? "Everyone") sees a locked placeholder with a countdown until then." }
        let once = state.burnAfter == BURN_VIEW_ONCE
        switch (once, who) {
        case (true, .some(let w)): return "\(w) can see it once — it's gone when they leave the chat."
        case (true, .none): return "Each person can see it once — it's gone when they leave the chat."
        case (false, .some(let w)): return "The countdown starts the moment \(w) opens it — not when you send it."
        case (false, .none): return "Each person's countdown starts when they open it — not when you send it."
        }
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
