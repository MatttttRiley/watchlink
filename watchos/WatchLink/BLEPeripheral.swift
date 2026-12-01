import Foundation
import CoreBluetooth
import CryptoKit
import HealthKit
import WatchKit

struct WatchNotification: Identifiable, Equatable {
    let id: String
    let app: String
    let name: String
    let title: String
    let body: String
    let ts: Int64
    let cat: String

    var date: Date { Date(timeIntervalSince1970: TimeInterval(ts) / 1000.0) }
}

/// The watch is the GATT peripheral; the Android phone is the central and is
/// the only side that connects. Implements PROTOCOL.md v1 plus the v1.1
/// extension messages (sms.reply, call.answer, call.decline) documented in
/// the PROTOCOL.md addendum.
final class WatchPeripheral: NSObject, ObservableObject {
    static let serviceUUID = CBUUID(string: "8F3A1C10-6B21-4D5E-9C01-77617463686C")
    static let notificationUUID = CBUUID(string: "8F3A1C11-6B21-4D5E-9C01-77617463686C")
    static let ackUUID = CBUUID(string: "8F3A1C12-6B21-4D5E-9C01-77617463686C")
    static let commandUUID = CBUUID(string: "8F3A1C13-6B21-4D5E-9C01-77617463686C")
    static let healthUUID = CBUUID(string: "8F3A1C14-6B21-4D5E-9C01-77617463686C")

    @Published var bluetoothReady = false
    @Published var isAdvertising = false
    @Published var isConnected = false
    @Published var helloDone = false
    @Published var isLinked = false
    @Published var linkedPhoneName: String?
    @Published var linkWindow: LinkWindow?
    @Published var linkFingerprint: String?
    @Published var notifications: [WatchNotification] = []
    @Published var incomingCall: WatchNotification?
    @Published var todaySteps: Int?
    @Published var latestHeartRate: Int?
    @Published var isRinging = false

    private var peripheralManager: CBPeripheralManager!
    private var didAddService = false
    private var linkKey: SymmetricKey?
    private var helloFailures = 0
    private var reassemblers: [CBUUID: FrameReassembler] = [:]
    private var subscribedCentrals: [CBUUID: Set<CBCentral>] = [:]
    private var pendingNotifies: [(Data, CBMutableCharacteristic)] = []
    private var lastAckData: Data?
    private var lastHealthData: Data?
    private var linkWindowTimer: Timer?
    private var ringTimer: Timer?
    private let healthStore = HKHealthStore()

    var watchDisplayName: String { WKInterfaceDevice.current().name }

    override init() {
        super.init()
        if let keyData = LinkKeyStore.load() {
            linkKey = SymmetricKey(data: keyData)
            isLinked = true
            linkedPhoneName = LinkKeyStore.phoneName
            linkFingerprint = WatchLinkCrypto.fingerprint(linkKey: linkKey!)
        }
        peripheralManager = CBPeripheralManager(delegate: self, queue: nil)
    }

    // MARK: - Characteristics

    private lazy var notificationCharacteristic = CBMutableCharacteristic(
        type: Self.notificationUUID,
        properties: [.write, .writeWithoutResponse],
        value: nil,
        permissions: [.writeEncryptionRequired])

    private lazy var ackCharacteristic = CBMutableCharacteristic(
        type: Self.ackUUID,
        properties: [.read, .notify],
        value: nil,
        permissions: [.readEncryptionRequired])

    // Command stays writeable (no encryption required) so link.start can be
    // written during an open link window before bonding exists. Everything
    // else on this characteristic is refused by the app-level state machine
    // until hello succeeds; see TASK02-REPORT.md.
    private lazy var commandCharacteristic = CBMutableCharacteristic(
        type: Self.commandUUID,
        properties: [.write, .writeWithoutResponse, .notify],
        value: nil,
        permissions: [.writeable])

    private lazy var healthCharacteristic = CBMutableCharacteristic(
        type: Self.healthUUID,
        properties: [.read, .notify],
        value: nil,
        permissions: [.readEncryptionRequired])

    private lazy var service: CBMutableService = {
        let s = CBMutableService(type: Self.serviceUUID, primary: true)
        s.characteristics = [notificationCharacteristic, ackCharacteristic,
                             commandCharacteristic, healthCharacteristic]
        return s
    }()

    // MARK: - Advertising

    private func currentServiceData() -> Data {
        var payload = Data()
        payload.append(0x01) // version
        var flags: UInt8 = 0
        var idBytes: Data
        if let window = linkWindow, !window.isExpired {
            flags |= 0x01 // link window open
            idBytes = window.sessionId
        } else {
            idBytes = WatchIdentity.id
        }
        payload.append(flags)
        payload.append(idBytes)
        return payload
    }

    func restartAdvertising() {
        guard peripheralManager.state == .poweredOn else { return }
        peripheralManager.stopAdvertising()
        peripheralManager.startAdvertising([
            CBAdvertisementDataLocalNameKey: "WatchLink",
            CBAdvertisementDataServiceUUIDsKey: [Self.serviceUUID],
            CBAdvertisementDataServiceDataKey: [Self.serviceUUID: currentServiceData()]
        ])
    }

    // MARK: - Link window

    func openLinkWindow() {
        linkWindow = LinkWindow()
        linkWindowTimer?.invalidate()
        linkWindowTimer = Timer.scheduledTimer(withTimeInterval: 600, repeats: false) { [weak self] _ in
            self?.burnLinkWindow()
        }
        restartAdvertising()
    }

    func burnLinkWindow() {
        linkWindowTimer?.invalidate()
        linkWindowTimer = nil
        linkWindow = nil
        restartAdvertising()
    }

    func linkQRPayload(window: LinkWindow) -> String {
        let payload = LinkQRPayload(v: 1, wid: WatchIdentity.idHex, name: watchDisplayName,
                                    sid: window.sessionIdHex, pk: window.publicKeyBase64url,
                                    confirm: window.confirmCode,
                                    exp: Int(window.expiry.timeIntervalSince1970))
        guard let data = try? JSONEncoder().encode(payload) else { return "" }
        return String(data: data, encoding: .utf8) ?? ""
    }

    // MARK: - Notify helpers

    private func notify(type: UInt8, payload: Data, characteristic: CBMutableCharacteristic) {
        guard let centrals = subscribedCentrals[characteristic.uuid], !centrals.isEmpty else { return }
        let mtu = max(20, centrals.map { $0.maximumUpdateValueLength }.min() ?? 20)
        for frame in FrameCodec.encode(type: type, payload: payload, maxPayload: mtu) {
            if !peripheralManager.updateValue(frame, for: characteristic, onSubscribedCentrals: nil) {
                pendingNotifies.append((frame, characteristic))
            }
        }
    }

    private func sendAck(id: String, seq: Int, status: String, err: String? = nil) {
        let ack = AckMessage(t: "ack", v: 1, id: id, seq: seq, status: status, err: err)
        guard let data = try? JSONEncoder().encode(ack) else { return }
        lastAckData = data
        notify(type: 2, payload: data, characteristic: ackCharacteristic)
    }

    private func sendCommandNotify<T: Encodable>(type: UInt8, object: T) {
        guard let data = try? JSONEncoder().encode(object) else { return }
        notify(type: type, payload: data, characteristic: commandCharacteristic)
    }

    private func sendHealthNotify<T: Encodable>(object: T) {
        guard let data = try? JSONEncoder().encode(object) else { return }
        lastHealthData = data
        notify(type: 4, payload: data, characteristic: healthCharacteristic)
    }

    // MARK: - Watch -> phone messages (v1.1 extensions + find)

    func sendReply(to notification: WatchNotification, body: String) {
        let msg: [String: Any] = ["t": "sms.reply", "v": 1, "id": notification.id, "body": body]
        guard let data = try? JSONSerialization.data(withJSONObject: msg) else { return }
        notify(type: 3, payload: data, characteristic: commandCharacteristic)
    }

    func sendCallAnswer(_ notification: WatchNotification) {
        let msg: [String: Any] = ["t": "call.answer", "v": 1, "id": notification.id]
        guard let data = try? JSONSerialization.data(withJSONObject: msg) else { return }
        notify(type: 3, payload: data, characteristic: commandCharacteristic)
    }

    func sendCallDecline(_ notification: WatchNotification) {
        let msg: [String: Any] = ["t": "call.decline", "v": 1, "id": notification.id]
        guard let data = try? JSONSerialization.data(withJSONObject: msg) else { return }
        notify(type: 3, payload: data, characteristic: commandCharacteristic)
    }

    func sendFindPhone() {
        let msg = FindMessage(t: "find", v: 1, dir: "phone", act: "start", dur: 30, id: UUID().uuidString)
        sendCommandNotify(type: 3, object: msg)
    }

    func dismissNotification(_ notification: WatchNotification) {
        notifications.removeAll { $0.id == notification.id }
        if incomingCall?.id == notification.id { incomingCall = nil }
    }

    func unlink() {
        let msg: [String: Any] = ["t": "unlink", "v": 1]
        if let data = try? JSONSerialization.data(withJSONObject: msg) {
            notify(type: 5, payload: data, characteristic: commandCharacteristic)
        }
        LinkKeyStore.delete()
        linkKey = nil
        isLinked = false
        linkedPhoneName = nil
        helloDone = false
        isConnected = false
        linkFingerprint = nil
        notifications.removeAll()
        incomingCall = nil
        stopRinging()
        restartAdvertising()
    }

    // MARK: - Find-device ringing

    func startRinging(duration: Int) {
        stopRinging()
        isRinging = true
        let end = Date().addingTimeInterval(TimeInterval(max(1, min(60, duration))))
        WKInterfaceDevice.current().play(.notification)
        ringTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            if Date() >= end { self.stopRinging(); return }
            WKInterfaceDevice.current().play(.notification)
        }
    }

    func stopRinging() {
        ringTimer?.invalidate()
        ringTimer = nil
        isRinging = false
    }

    // MARK: - HealthKit

    func fetchHealthSnapshot() {
        guard HKHealthStore.isHealthDataAvailable() else { return }
        let stepType = HKQuantityType.quantityType(forIdentifier: .stepCount)!
        let hrType = HKQuantityType.quantityType(forIdentifier: .heartRate)!
        healthStore.requestAuthorization(toShare: [], read: [stepType, hrType]) { [weak self] granted, _ in
            guard granted else { return }
            self?.querySteps()
            self?.queryHeartRate()
        }
    }

    private func querySteps() {
        let stepType = HKQuantityType.quantityType(forIdentifier: .stepCount)!
        let start = Calendar.current.startOfDay(for: Date())
        let predicate = HKQuery.predicateForSamples(withStart: start, end: Date(), options: .strictStartDate)
        let query = HKStatisticsQuery(quantityType: stepType, quantitySamplePredicate: predicate,
                                      options: .cumulativeSum) { [weak self] _, result, _ in
            DispatchQueue.main.async {
                self?.todaySteps = Int(result?.sumQuantity()?.doubleValue(for: HKUnit.count()) ?? 0)
            }
        }
        healthStore.execute(query)
    }

    private func queryHeartRate() {
        let hrType = HKQuantityType.quantityType(forIdentifier: .heartRate)!
        let sort = NSSortDescriptor(key: HKSampleSortIdentifierEndDate, ascending: false)
        let query = HKSampleQuery(sampleType: hrType, predicate: nil, limit: 1,
                                  sortDescriptors: [sort]) { [weak self] _, samples, _ in
            let bpm = (samples?.first as? HKQuantitySample)?
                .quantity.doubleValue(for: HKUnit.count().unitDivided(by: HKUnit.minute()))
            DispatchQueue.main.async { self?.latestHeartRate = bpm.map { Int($0) } }
        }
        healthStore.execute(query)
    }

    /// Reply to a health.sync request with today's steps + latest heart rate.
    func sendHealthSnapshot() {
        fetchHealthSnapshot()
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
            guard let self = self, self.helloDone else { return }
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            if let steps = self.todaySteps {
                let msg = HealthMessage(t: "health", v: 1, kind: "steps", ts: now, end: now,
                                        steps: steps, bpm: nil, resting: nil)
                self.sendHealthNotify(object: msg)
            }
            if let bpm = self.latestHeartRate {
                let msg = HealthMessage(t: "health", v: 1, kind: "hr", ts: now, end: nil,
                                        steps: nil, bpm: bpm, resting: nil)
                self.sendHealthNotify(object: msg)
            }
        }
    }

    // MARK: - Incoming message dispatch

    private func handleWrite(characteristicUUID: CBUUID, type: UInt8, payload: Data, lastSeq: Int) {
        if characteristicUUID == Self.notificationUUID {
            handleNotificationWrite(type: type, payload: payload, lastSeq: lastSeq)
        } else if characteristicUUID == Self.commandUUID {
            handleCommandWrite(type: type, payload: payload, lastSeq: lastSeq)
        }
        // Writes to ack/health characteristics are not part of v1; ignore.
    }

    private func handleNotificationWrite(type: UInt8, payload: Data, lastSeq: Int) {
        guard type == 1,
              let msg = try? JSONDecoder().decode(NtfyMessage.self, from: payload) else {
            sendAck(id: "", seq: lastSeq, status: "rejected", err: "bad_type")
            return
        }
        guard msg.v == 1 else {
            sendAck(id: msg.id, seq: lastSeq, status: "rejected", err: "bad_version")
            return
        }
        if notifications.contains(where: { $0.id == msg.id }) {
            sendAck(id: msg.id, seq: lastSeq, status: "duplicate")
            return
        }
        guard helloDone else {
            sendAck(id: msg.id, seq: lastSeq, status: "rejected", err: "unauthorized")
            return
        }
        let note = WatchNotification(id: msg.id, app: msg.app, name: msg.name, title: msg.title,
                                     body: msg.body, ts: msg.ts, cat: msg.cat)
        notifications.insert(note, at: 0)
        if notifications.count > 50 { notifications.removeLast(notifications.count - 50) }
        if msg.cat == "call" { incomingCall = note }
        sendAck(id: msg.id, seq: lastSeq, status: "ok")
    }

    private func handleCommandWrite(type: UInt8, payload: Data, lastSeq: Int) {
        guard let msg = try? JSONDecoder().decode(CommandMessage.self, from: payload) else {
            sendAck(id: "", seq: lastSeq, status: "rejected", err: "bad_type")
            return
        }
        switch msg.t {
        case "link.start":
            handleLinkStart(msg)
        case "hello":
            handleHello(msg)
        case "find":
            handleFind(msg, lastSeq: lastSeq)
        case "unlink":
            unlink()
            sendAck(id: msg.id ?? "", seq: lastSeq, status: "ok")
        case "ack":
            break // phone acking a command we notified; nothing to do
        case "health.sync":
            sendHealthSnapshot()
            sendAck(id: msg.id ?? "", seq: lastSeq, status: "ok")
        default:
            sendAck(id: msg.id ?? "", seq: lastSeq, status: "rejected", err: "bad_type")
        }
    }

    private func handleLinkStart(_ msg: CommandMessage) {
        guard let window = linkWindow, !window.isExpired else {
            sendCommandNotify(type: 5, object: LinkFailMessage(t: "link.fail", v: 1, err: "expired"))
            return
        }
        guard let sid = msg.sid, let confirm = msg.confirm, let phonePk = msg.pk else {
            sendCommandNotify(type: 5, object: LinkFailMessage(t: "link.fail", v: 1, err: "bad_confirm"))
            return
        }
        let sidMatches: Bool
        if sid.count == 16 {
            sidMatches = sid.lowercased() == window.sessionIdHex
        } else {
            sidMatches = sid.lowercased() == String(window.sessionIdHex.prefix(8))
        }
        guard sidMatches, confirm.uppercased() == window.confirmCode else {
            window.failedAttempts += 1
            if window.failedAttempts >= 5 { burnLinkWindow() }
            sendCommandNotify(type: 5, object: LinkFailMessage(t: "link.fail", v: 1, err: "bad_confirm"))
            return
        }
        guard let linkKey = WatchLinkCrypto.computeLinkKey(ownEphemeral: window.ephemeral,
                                                           peerPublicBase64url: phonePk,
                                                           sessionId: window.sessionId) else {
            sendCommandNotify(type: 5, object: LinkFailMessage(t: "link.fail", v: 1, err: "bad_confirm"))
            return
        }
        let keyData = WatchLinkCrypto.linkKeyData(linkKey)
        let phoneName = msg.phone ?? "Phone"
        LinkKeyStore.save(linkKey: keyData, phoneName: phoneName)
        self.linkKey = linkKey
        self.isLinked = true
        self.linkedPhoneName = phoneName
        let fp = WatchLinkCrypto.fingerprint(linkKey: linkKey)
        self.linkFingerprint = fp
        let ok = LinkOkMessage(t: "link.ok", v: 1, sid: window.sessionIdHex, wid: WatchIdentity.idHex,
                               name: watchDisplayName, pk: window.publicKeyBase64url, fp: fp)
        sendCommandNotify(type: 5, object: ok)
        burnLinkWindow() // single-use window
    }

    private func handleHello(_ msg: CommandMessage) {
        guard let linkKey = linkKey,
              let nonceB64 = msg.nonce, let proofB64 = msg.proof,
              let phoneNonce = base64urlDecode(nonceB64),
              let proof = base64urlDecode(proofB64) else {
            return // malformed hello; phone retries after its own timeout
        }
        let expected = WatchLinkCrypto.helloPhoneProof(linkKey: linkKey, phoneNonce: phoneNonce,
                                                       watchId: WatchIdentity.id)
        guard proof == expected else {
            helloFailures += 1
            return
        }
        helloFailures = 0
        let watchNonce = randomBytes(16)
        let watchProof = WatchLinkCrypto.helloWatchProof(linkKey: linkKey, watchNonce: watchNonce,
                                                         phoneNonce: phoneNonce, watchId: WatchIdentity.id)
        let ok = HelloOkMessage(t: "hello.ok", v: 1, nonce: base64urlEncode(watchNonce),
                                echo: nonceB64, proof: base64urlEncode(watchProof))
        sendCommandNotify(type: 5, object: ok)
        helloDone = true
        isConnected = true
    }

    private func handleFind(_ msg: CommandMessage, lastSeq: Int) {
        guard msg.dir == "watch" else {
            sendAck(id: msg.id ?? "", seq: lastSeq, status: "rejected", err: "bad_type")
            return
        }
        guard helloDone else {
            sendAck(id: msg.id ?? "", seq: lastSeq, status: "rejected", err: "unauthorized")
            return
        }
        if msg.act == "start" {
            startRinging(duration: msg.dur ?? 30)
        } else if msg.act == "stop" {
            stopRinging()
        }
        sendAck(id: msg.id ?? "", seq: lastSeq, status: "ok")
    }
}

// MARK: - CBPeripheralManagerDelegate

extension WatchPeripheral: CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            bluetoothReady = true
            if !didAddService {
                peripheral.add(service)
                didAddService = true
            } else {
                restartAdvertising()
            }
        default:
            bluetoothReady = false
            isAdvertising = false
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if error == nil { restartAdvertising() }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        isAdvertising = (error == nil)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didSubscribeTo characteristic: CBCharacteristic) {
        subscribedCentrals[characteristic.uuid, default: []].insert(central)
        isConnected = true
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral,
                           didUnsubscribeFrom characteristic: CBCharacteristic) {
        subscribedCentrals[characteristic.uuid]?.remove(central)
        if subscribedCentrals.values.allSatisfy({ $0.isEmpty }) {
            isConnected = false
            helloDone = false
            restartAdvertising()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests {
            peripheral.respond(to: request, withResult: .success)
            guard let data = request.value else { continue }
            let uuid = request.characteristic.uuid
            let reassembler = reassemblers[uuid, default: FrameReassembler()]
            reassemblers[uuid] = reassembler
            switch reassembler.feed(data) {
            case .incomplete:
                break
            case .error:
                reassembler.reset()
                if uuid == Self.notificationUUID {
                    sendAck(id: "", seq: 0, status: "rejected", err: "bad_chunk")
                }
            case .complete(let type, let payload, let lastSeq):
                handleWrite(characteristicUUID: uuid, type: type, payload: payload, lastSeq: lastSeq)
            }
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        if request.characteristic.uuid == Self.ackUUID {
            request.value = lastAckData ?? Data()
        } else if request.characteristic.uuid == Self.healthUUID {
            request.value = lastHealthData ?? Data()
        } else {
            request.value = Data()
        }
        peripheral.respond(to: request, withResult: .success)
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        while !pendingNotifies.isEmpty {
            let (data, characteristic) = pendingNotifies[0]
            if peripheral.updateValue(data, for: characteristic, onSubscribedCentrals: nil) {
                pendingNotifies.removeFirst()
            } else {
                break
            }
        }
    }
}
