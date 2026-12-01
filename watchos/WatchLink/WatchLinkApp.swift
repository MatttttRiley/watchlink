import SwiftUI
import WatchKit
import CoreImage

@main
struct WatchLinkApp: App {
    @StateObject private var peripheral = WatchPeripheral()

    var body: some Scene {
        WindowGroup {
            NavigationStack {
                if peripheral.isLinked {
                    MainView(peripheral: peripheral)
                } else {
                    LinkView(peripheral: peripheral)
                }
            }
        }
    }
}

struct MainView: View {
    @ObservedObject var peripheral: WatchPeripheral
    @State private var selected: WatchNotification?

    var body: some View {
        List {
            Section {
                HStack {
                    Circle()
                        .fill(peripheral.helloDone ? Color.green : Color.gray)
                        .frame(width: 8, height: 8)
                    Text(peripheral.helloDone ? "Connected"
                         : (peripheral.isConnected ? "Paired — hello pending" : "Waiting for phone"))
                    Spacer()
                    if let phone = peripheral.linkedPhoneName {
                        Text(phone).foregroundStyle(.secondary)
                    }
                }
                HStack {
                    VStack(alignment: .leading) {
                        Text("Steps").font(.caption).foregroundStyle(.secondary)
                        Text("\(peripheral.todaySteps ?? 0)").font(.title3)
                    }
                    Spacer()
                    VStack(alignment: .trailing) {
                        Text("Heart rate").font(.caption).foregroundStyle(.secondary)
                        Text(peripheral.latestHeartRate.map { "\($0) bpm" } ?? "—").font(.title3)
                    }
                }
            }
            Section("Notifications") {
                if peripheral.notifications.isEmpty {
                    Text("No notifications yet").foregroundStyle(.secondary)
                }
                ForEach(peripheral.notifications) { note in
                    Button { selected = note } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(note.name).font(.caption).foregroundStyle(.secondary)
                            Text(note.title).font(.headline).lineLimit(1)
                            Text(note.body).font(.body).lineLimit(2)
                        }
                    }
                }
            }
            Section {
                Button("Find my phone") { peripheral.sendFindPhone() }
                Button("Sync health") { peripheral.sendHealthSnapshot() }
                Button("Unlink phone", role: .destructive) { peripheral.unlink() }
            }
        }
        .navigationTitle("WatchLink")
        .navigationDestination(item: $selected) { note in
            NotificationDetailView(peripheral: peripheral, notification: note)
        }
        .onAppear { peripheral.fetchHealthSnapshot() }
        .fullScreenCover(item: $peripheral.incomingCall) { call in
            CallBannerView(peripheral: peripheral, call: call)
        }
    }
}

struct NotificationDetailView: View {
    @ObservedObject var peripheral: WatchPeripheral
    let notification: WatchNotification
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                Text(notification.name).font(.caption).foregroundStyle(.secondary)
                Text(notification.title).font(.headline)
                Text(notification.body).font(.body)
                Text(notification.date, style: .time).font(.caption).foregroundStyle(.secondary)
                Button("Reply") { presentReply() }
                Button("Dismiss") {
                    peripheral.dismissNotification(notification)
                    dismiss()
                }
            }
        }
        .navigationTitle("Message")
    }

    private func presentReply() {
        WKExtension.shared().visibleInterfaceController?.presentTextInputController(
            withSuggestions: ["On my way", "OK", "Can't talk now", "Call me"],
            allowedInputMode: .plain
        ) { results in
            if let text = (results as? [String])?.first, !text.isEmpty {
                peripheral.sendReply(to: notification, body: text)
            }
        }
    }
}

struct CallBannerView: View {
    @ObservedObject var peripheral: WatchPeripheral
    let call: WatchNotification

    var body: some View {
        VStack(spacing: 16) {
            Text("Incoming call").font(.caption).foregroundStyle(.secondary)
            Text(call.title).font(.title2)
            Text(call.body).font(.body).lineLimit(2)
            Button("Answer") {
                peripheral.sendCallAnswer(call)
                peripheral.incomingCall = nil
            }
            .buttonStyle(.borderedProminent)
            Button("Decline", role: .destructive) {
                peripheral.sendCallDecline(call)
                peripheral.incomingCall = nil
            }
        }
        .padding()
    }
}

struct LinkView: View {
    @ObservedObject var peripheral: WatchPeripheral
    @State private var now = Date()
    private let timer = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                Text("Link your Android phone").font(.headline)
                if let window = peripheral.linkWindow {
                    if let image = qrImage(for: peripheral.linkQRPayload(window: window)) {
                        Image(uiImage: image)
                            .resizable()
                            .interpolation(.none)
                            .scaledToFit()
                            .frame(width: 140, height: 140)
                    }
                    Text(window.manualCode)
                        .font(.system(.body, design: .monospaced))
                    Text("Code expires in \(max(0, Int(window.expiry.timeIntervalSince(now))))s")
                        .font(.caption).foregroundStyle(.secondary)
                    Text("Scan the QR in WatchLink on your phone, or type the code. Then check the 6-digit fingerprint matches.")
                        .font(.caption).foregroundStyle(.secondary)
                    if let fp = peripheral.linkFingerprint {
                        Text("Fingerprint: \(fp)").font(.headline)
                    }
                } else {
                    Text("Open a link window, then scan the QR code with the WatchLink app on your Android phone.")
                        .font(.caption).foregroundStyle(.secondary)
                    Button("Show link code") { peripheral.openLinkWindow() }
                        .buttonStyle(.borderedProminent)
                }
            }
            .padding()
        }
        .onReceive(timer) { now = $0 }
        .navigationTitle("WatchLink")
    }

    private func qrImage(for string: String) -> UIImage? {
        guard let data = string.data(using: .utf8),
              let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(data, forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scale = 200 / output.extent.width
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}
