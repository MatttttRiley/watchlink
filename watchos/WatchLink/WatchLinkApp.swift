import SwiftUI
import WatchKit

/// Root app: shows the link screen until the phone links, then the
/// notifications list. Also shows the full-screen call banner when a call
/// arrives, and the find-device ringing screen while the phone is ringing.
@main
struct WatchLinkApp: App {
    @StateObject private var peripheral = BLEPeripheral.shared

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(peripheral)
        }
    }
}

struct ContentView: View {
    @EnvironmentObject var peripheral: BLEPeripheral

    var body: some View {
        Group {
            if peripheral.linked {
                NotificationsView()
            } else {
                LinkView()
            }
        }
        .fullScreenCover(item: $peripheral.incomingCall) { call in
            CallBannerView(call: call)
        }
        .fullScreenCover(isPresented: $peripheral.findRinging) {
            FindRingingView()
        }
    }
}

// MARK: - Link screen

struct LinkView: View {
    @EnvironmentObject var peripheral: BLEPeripheral
    @State private var now = Date()
    private let timer = Timer.publish(every: 1, on: .main, in: .common).autoconnect

    var body: some View {
        ScrollView {
            VStack(alignment: .center, spacing: 12) {
                Text("WatchLink")
                    .font(.headline)
                Text("Link your phone")
                    .font(.title3).bold()

                Button("Start linking") {
                    peripheral.startLinkWindow()
                }
                .buttonStyle(.borderedProminent)
                .disabled(peripheral.linkWindow != nil)

                if let window = peripheral.linkWindow {
                    // No QR image in v1: CoreImage (CIQRCodeGenerator) is not
                    // available on watchOS, so the link screen shows the
                    // manual code instead. The Android app accepts the manual
                    // code (see PROTOCOL.md); a QR needs a pure-Swift encoder.
                    Text(window.manualCode)
                        .font(.system(.title3, design: .monospaced))
                        .multilineTextAlignment(.center)
                    Text("Code expires in \(max(0, Int(window.expiry.timeIntervalSince(now))))s")
                        .font(.caption).foregroundStyle(.secondary)
                    Text("Type this code in WatchLink on your Android phone, then check the 6-digit fingerprint matches.")
                        .font(.caption).foregroundStyle(.secondary)
                    if let fp = peripheral.linkFingerprint {
                        Text("Fingerprint: \(fp)").font(.headline)
                    }
                } else {
                    Text("Tap Start linking, then enter the code on your Android phone.")
                        .font(.caption).foregroundStyle(.secondary)
                }

                if let error = peripheral.linkError {
                    Text(error).font(.caption).foregroundStyle(.red)
                }
            }
            .padding()
        }
        .onReceive(timer) { now = $0 }
        .navigationTitle("WatchLink")
    }
}

// MARK: - Notifications list

struct NotificationsView: View {
    @EnvironmentObject var peripheral: BLEPeripheral

    var body: some View {
        List {
            HStack {
                Circle()
                    .fill(peripheral.connected ? Color.green : Color.red)
                    .frame(width: 10, height: 10)
                Text(peripheral.connected ? "Connected" : "Disconnected")
                    .font(.caption)
                Spacer()
                NavigationLink("Health") { HealthGlanceView() }
            }

            if peripheral.notifications.isEmpty {
                Text("No notifications yet.")
                    .font(.caption).foregroundStyle(.secondary)
            } else {
                ForEach(peripheral.notifications) { note in
                    NavigationLink {
                        NotificationDetailView(note: note)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(note.title).font(.headline).lineLimit(1)
                            Text(note.body).font(.caption).lineLimit(2)
                            Text(note.receivedAt, style: .time)
                                .font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                }
            }

            Button("Find my phone") {
                peripheral.sendFindPhone()
            }
            .buttonStyle(.bordered)
        }
        .navigationTitle("Notifications")
    }
}

// MARK: - Notification detail (reply / dismiss)

struct NotificationDetailView: View {
    @EnvironmentObject var peripheral: BLEPeripheral
    let note: StoredNotification
    @State private var replySent = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(note.title).font(.headline)
                Text(note.body).font(.body)
                Text(note.receivedAt, style: .time)
                    .font(.caption2).foregroundStyle(.secondary)

                if note.replyable {
                    Button(replySent ? "Reply sent" : "Reply") {
                        WKExtension.shared().visibleInterfaceController?
                            .presentTextInputController(
                                withSuggestions: ["On my way", "OK", "Can't talk now"],
                                allowedInputMode: .plain
                            ) { results in
                                guard let text = results?.first as? String else { return }
                                peripheral.sendReply(to: note, text: text)
                                replySent = true
                            }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(replySent)
                }

                Button("Dismiss on watch") {
                    peripheral.dismissNotification(note)
                    dismiss()
                }
                .buttonStyle(.bordered)
            }
            .padding()
        }
        .navigationTitle("Notification")
    }
}

// MARK: - Incoming call banner

struct CallBannerView: View {
    @EnvironmentObject var peripheral: BLEPeripheral
    let call: IncomingCall

    var body: some View {
        VStack(spacing: 16) {
            Text("Incoming call").font(.headline)
            Text(call.caller).font(.title2).bold().multilineTextAlignment(.center)
            Text("Audio stays on your phone.").font(.caption).foregroundStyle(.secondary)
            HStack(spacing: 20) {
                Button("Decline") {
                    peripheral.declineCall(call)
                }
                .buttonStyle(.bordered)
                .tint(.red)
                Button("Answer") {
                    peripheral.answerCall(call)
                }
                .buttonStyle(.borderedProminent)
                .tint(.green)
            }
        }
        .padding()
    }
}

// MARK: - Find-device ringing

struct FindRingingView: View {
    @EnvironmentObject var peripheral: BLEPeripheral

    var body: some View {
        VStack(spacing: 16) {
            Text("Your phone is looking for this watch")
                .font(.headline).multilineTextAlignment(.center)
            Button("Stop ringing") {
                peripheral.stopFindRinging()
            }
            .buttonStyle(.borderedProminent)
        }
        .padding()
    }
}

// MARK: - Health glance

struct HealthGlanceView: View {
    @EnvironmentObject var peripheral: BLEPeripheral

    var body: some View {
        VStack(spacing: 12) {
            Text("Today").font(.headline)
            Text("Steps: \(peripheral.todaySteps)").font(.title3)
            if let hr = peripheral.latestHeartRate {
                Text("Heart rate: \(Int(hr)) bpm").font(.title3)
            } else {
                Text("Heart rate: —").font(.title3)
            }
            Text("Synced to your phone when connected.")
                .font(.caption).foregroundStyle(.secondary)
        }
        .padding()
        .onAppear { peripheral.refreshHealthGlance() }
    }
}
