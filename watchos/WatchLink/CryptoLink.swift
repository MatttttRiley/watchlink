import Foundation
import CryptoKit
import Security

// MARK: - Base64url / hex

func base64urlEncode(_ data: Data) -> String {
    data.base64EncodedString()
        .replacingOccurrences(of: "+", with: "-")
        .replacingOccurrences(of: "/", with: "_")
        .replacingOccurrences(of: "=", with: "")
}

func base64urlDecode(_ string: String) -> Data? {
    var b64 = string
        .replacingOccurrences(of: "-", with: "+")
        .replacingOccurrences(of: "_", with: "/")
    let remainder = b64.count % 4
    if remainder != 0 { b64 += String(repeating: "=", count: 4 - remainder) }
    return Data(base64Encoded: b64)
}

func hexEncode(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

func hexDecode(_ string: String) -> Data? {
    guard string.count % 2 == 0 else { return nil }
    var data = Data()
    var index = string.startIndex
    while index < string.endIndex {
        let next = string.index(index, offsetBy: 2)
        guard let byte = UInt8(string[index..<next], radix: 16) else { return nil }
        data.append(byte)
        index = next
    }
    return data
}

func randomBytes(_ count: Int) -> Data {
    var bytes = [UInt8](repeating: 0, count: count)
    _ = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
    return Data(bytes)
}

// MARK: - Watch identity

enum WatchIdentity {
    private static let key = "watchlink.watchIdHex"

    /// 8-byte watch id, stable per watch. Visible in advertising; not a secret.
    static var id: Data {
        if let hex = UserDefaults.standard.string(forKey: key),
           let data = hexDecode(hex), data.count == 8 {
            return data
        }
        let data = randomBytes(8)
        UserDefaults.standard.set(hexEncode(data), forKey: key)
        return data
    }

    static var idHex: String { hexEncode(id) }
}

// MARK: - Link key storage (keychain)

enum LinkKeyStore {
    private static let service = "com.philbert.watchlink"
    private static let account = "linkKey"
    private static let phoneNameKey = "watchlink.phoneName"

    static func save(linkKey: Data, phoneName: String) {
        delete()
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: linkKey
        ]
        SecItemAdd(query as CFDictionary, nil)
        UserDefaults.standard.set(phoneName, forKey: phoneNameKey)
    }

    static func load() -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data, data.count == 32 else { return nil }
        return data
    }

    static func delete() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
        UserDefaults.standard.removeObject(forKey: phoneNameKey)
    }

    static var phoneName: String? {
        UserDefaults.standard.string(forKey: phoneNameKey)
    }
}

// MARK: - Link crypto (ECDH + HKDF + HMAC, per PROTOCOL.md)

enum WatchLinkCrypto {
    static func computeLinkKey(ownEphemeral: P256.KeyAgreement.PrivateKey,
                               peerPublicBase64url: String,
                               sessionId: Data) -> SymmetricKey? {
        guard let peerData = base64urlDecode(peerPublicBase64url),
              let peerKey = try? P256.KeyAgreement.PublicKey(rawRepresentation: peerData),
              let shared = try? ownEphemeral.sharedSecretFromKeyAgreement(with: peerKey) else {
            return nil
        }
        return shared.hkdfDerivedSymmetricKey(using: SHA256.self,
                                              salt: sessionId,
                                              sharedInfo: Data("watchlink-link-v1".utf8),
                                              outputByteCount: 32)
    }

    static func linkKeyData(_ key: SymmetricKey) -> Data {
        key.withUnsafeBytes { Data($0) }
    }

    static func fingerprint(linkKey: SymmetricKey) -> String {
        let mac = HMAC<SHA256>.authenticationCode(for: Data("watchlink-fp-v1".utf8), using: linkKey)
            .withUnsafeBytes { Data($0) }
        let n = (Int(mac[0]) << 16) | (Int(mac[1]) << 8) | Int(mac[2])
        return String(format: "%06d", n % 1_000_000)
    }

    static func helloPhoneProof(linkKey: SymmetricKey, phoneNonce: Data, watchId: Data) -> Data {
        var input = Data("watchlink-hello-phone-v1".utf8)
        input.append(phoneNonce)
        input.append(watchId)
        return HMAC<SHA256>.authenticationCode(for: input, using: linkKey)
            .withUnsafeBytes { Data($0) }
    }

    static func helloWatchProof(linkKey: SymmetricKey, watchNonce: Data, phoneNonce: Data, watchId: Data) -> Data {
        var input = Data("watchlink-hello-watch-v1".utf8)
        input.append(watchNonce)
        input.append(phoneNonce)
        input.append(watchId)
        return HMAC<SHA256>.authenticationCode(for: input, using: linkKey)
            .withUnsafeBytes { Data($0) }
    }
}

// MARK: - Link window (10 minutes, single-use)

final class LinkWindow {
    let sessionId: Data
    let confirmCode: String
    let expiry: Date
    let ephemeral: P256.KeyAgreement.PrivateKey
    var failedAttempts = 0

    init() {
        sessionId = randomBytes(8)
        ephemeral = P256.KeyAgreement.PrivateKey()
        let alphabet = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
        confirmCode = String((0..<4).map { _ in alphabet[Int.random(in: 0..<alphabet.count)] })
        expiry = Date().addingTimeInterval(600)
    }

    var isExpired: Bool { Date() >= expiry }
    var publicKeyBase64url: String { base64urlEncode(ephemeral.publicKey.rawRepresentation) }
    var sessionIdHex: String { hexEncode(sessionId) }
    /// Printed under the QR: WL1-<first 4 bytes of session id>-<confirm>.
    var manualCode: String { "WL1-" + String(sessionIdHex.prefix(8)).uppercased() + "-" + confirmCode }
}

// MARK: - Protocol messages

struct LinkQRPayload: Codable {
    let v: Int
    let wid: String
    let name: String
    let sid: String
    let pk: String
    let confirm: String
    let exp: Int
}

struct NtfyMessage: Codable {
    let t: String
    let v: Int
    let id: String
    let app: String
    let name: String
    let title: String
    let body: String
    let ts: Int64
    let cat: String
}

struct AckMessage: Codable {
    let t: String
    let v: Int
    let id: String
    let seq: Int
    let status: String
    let err: String?
}

struct CommandMessage: Codable {
    let t: String
    let v: Int?
    let pk: String?
    let confirm: String?
    let sid: String?
    let phone: String?
    let nonce: String?
    let proof: String?
    let dir: String?
    let act: String?
    let dur: Int?
    let id: String?
    let since: Int64?
    let kinds: [String]?
    let body: String?
}

struct LinkOkMessage: Codable {
    let t: String
    let v: Int
    let sid: String
    let wid: String
    let name: String
    let pk: String
    let fp: String
}

struct LinkFailMessage: Codable {
    let t: String
    let v: Int
    let err: String
}

struct HelloOkMessage: Codable {
    let t: String
    let v: Int
    let nonce: String
    let echo: String
    let proof: String
}

struct FindMessage: Codable {
    let t: String
    let v: Int
    let dir: String
    let act: String
    let dur: Int?
    let id: String
}

struct HealthMessage: Codable {
    let t: String
    let v: Int
    let kind: String
    let ts: Int64
    let end: Int64?
    let steps: Int?
    let bpm: Int?
    let resting: Int?
}

// MARK: - Frame codec (PROTOCOL.md framing)

enum FrameCodec {
    /// Split a payload into frames for an ATT payload cap of `maxPayload` bytes.
    static func encode(type: UInt8, payload: Data, maxPayload: Int) -> [Data] {
        let fragmentSize = max(1, maxPayload - 8)
        let total = max(1, (payload.count + fragmentSize - 1) / fragmentSize)
        var frames: [Data] = []
        for seq in 0..<total {
            let start = seq * fragmentSize
            let end = min(start + fragmentSize, payload.count)
            let fragment = payload[start..<end]
            var flags: UInt8 = 0b00000100 // bit 2: UTF-8 JSON
            if total > 1 { flags |= 0b00000001 } // bit 0: chunked
            if seq < total - 1 { flags |= 0b00000010 } // bit 1: more follow
            var frame = Data()
            frame.append(flags)
            frame.append(type)
            frame.append(UInt8((seq >> 8) & 0xFF)); frame.append(UInt8(seq & 0xFF))
            frame.append(UInt8((total >> 8) & 0xFF)); frame.append(UInt8(total & 0xFF))
            frame.append(UInt8((fragment.count >> 8) & 0xFF)); frame.append(UInt8(fragment.count & 0xFF))
            frame.append(fragment)
            frames.append(frame)
        }
        return frames
    }
}

final class FrameReassembler {
    private var buffer = Data()
    private var expectedTotal = 0
    private var nextSeq = 0
    private var messageType: UInt8 = 0
    private var deadline = Date.distantPast

    enum Result {
        case incomplete
        case complete(type: UInt8, payload: Data, lastSeq: Int)
        case error
    }

    func feed(_ data: Data) -> Result {
        guard data.count >= 8 else { return .error }
        let type = data[1]
        let seq = (Int(data[2]) << 8) | Int(data[3])
        let total = (Int(data[4]) << 8) | Int(data[5])
        let length = (Int(data[6]) << 8) | Int(data[7])
        guard data.count == 8 + length, total >= 1, seq < total else { return .error }
        if seq == 0 {
            // A new sequence 0 replaces any partial buffer.
            buffer = Data()
            expectedTotal = total
            nextSeq = 0
            messageType = type
            deadline = Date().addingTimeInterval(5)
        } else {
            if buffer.isEmpty || seq != nextSeq || total != expectedTotal || type != messageType {
                return .error
            }
            if Date() > deadline {
                buffer = Data()
                return .error
            }
        }
        buffer.append(data[8...])
        nextSeq = seq + 1
        if seq == total - 1 {
            let payload = buffer
            buffer = Data()
            expectedTotal = 0
            nextSeq = 0
            return .complete(type: type, payload: payload, lastSeq: seq)
        }
        return .incomplete
    }

    func reset() {
        buffer = Data()
        expectedTotal = 0
        nextSeq = 0
    }
}
