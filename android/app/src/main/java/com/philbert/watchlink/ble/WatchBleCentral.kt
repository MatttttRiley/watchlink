package com.philbert.watchlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.philbert.watchlink.link.LinkStore
import com.philbert.watchlink.link.StoredLink
import com.philbert.watchlink.notify.BridgeController
import com.philbert.watchlink.notify.BridgeUiState
import com.philbert.watchlink.notify.NotificationAccess
import com.philbert.watchlink.notify.Phase
import com.philbert.watchlink.protocol.AdvPayload
import com.philbert.watchlink.protocol.CryptoBox
import com.philbert.watchlink.protocol.FrameCodec
import com.philbert.watchlink.protocol.FrameType
import com.philbert.watchlink.protocol.LinkOffer
import com.philbert.watchlink.protocol.LinkPayload
import com.philbert.watchlink.protocol.ManualCode
import com.philbert.watchlink.protocol.Messages
import com.philbert.watchlink.protocol.MiniJson
import com.philbert.watchlink.protocol.ProtocolException
import com.philbert.watchlink.protocol.Reassembler
import com.philbert.watchlink.protocol.WatchLinkProtocol
import com.philbert.watchlink.protocol.WatchNotification
import com.philbert.watchlink.protocol.long
import com.philbert.watchlink.protocol.str
import com.philbert.watchlink.stub.FutureStubs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest
import java.security.PrivateKey
import java.util.UUID
import java.util.ArrayDeque

/**
 * Android is the BLE central. It scans for the WatchLink service, connects,
 * writes notification frames, and reconnects with backoff when the link drops.
 * The watch never connects outbound. See PROTOCOL.md.
 */
class WatchBleCentral(
    private val app: Context,
    private val store: LinkStore,
) : BridgeController {
    private val thread = HandlerThread("WatchLinkBle").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val ringer = PhoneRinger(app)
    private val queue = ArrayDeque<WatchNotification>()
    private val ops = ArrayDeque<Op>()
    private val ackAssembly = Reassembler()
    private val commandAssembly = Reassembler()
    private val healthAssembly = Reassembler()

    private val _state = MutableStateFlow(initialState())
    override val state: StateFlow<BridgeUiState> = _state

    private var phase: Phase = _state.value.phase
    private var running = false
    private var receiverRegistered = false
    private var scanning = false
    private var closing = false
    private var subscribed = false
    private var notifyEnables = 0
    private var writeCap = 20
    private var backoffMs = 1_000L
    private var helloFailures = 0
    private var reconnectScheduled = false
    private var triedLastAddress = false
    private var gatt: BluetoothGatt? = null
    private var currentDevice: BluetoothDevice? = null
    private var inFlightOp: Op? = null
    private var outgoing: Outgoing? = null
    private var linkAttempt: LinkAttempt? = null
    private var pendingHelloNonce: ByteArray? = null
    private var reconnectRunnable: Runnable? = null
    private var scanTimeout: Runnable? = null
    private var ackTimeout: Runnable? = null
    private var mtuTimeout: Runnable? = null
    private var addressFallback: Runnable? = null
    private var findId: String? = null

    override fun start() {
        handler.post {
            if (running) {
                if (store.load() != null || linkAttempt != null) connectNow()
                return@post
            }
            running = true
            registerReceiver()
            refreshNotificationAccess()
            if (store.load() != null || linkAttempt != null) connectNow()
        }
    }

    override fun refreshNotificationAccess() {
        val enabled = NotificationAccess.isEnabled(app)
        _state.update { it.copy(notificationAccess = enabled) }
    }

    override fun linkFromQr(payload: String): String? {
        val offer = try {
            LinkPayload.parseQr(payload)
        } catch (e: ProtocolException) {
            return e.message
        }
        val nowSec = System.currentTimeMillis() / 1000
        if (nowSec > offer.expEpochSec + WatchLinkProtocol.LINK_SKEW_SEC) {
            return "That code has expired. Ask the watch for a new one."
        }
        handler.post { armFromOffer(offer) }
        return null
    }

    override fun linkFromManual(code: String): String? {
        val manual = try {
            LinkPayload.parseManual(code)
        } catch (e: ProtocolException) {
            return e.message
        }
        handler.post { armFromManual(manual) }
        return null
    }

    override fun submit(notification: WatchNotification) {
        handler.post {
            if (store.load() == null && linkAttempt == null) {
                publish(lastSend = "Link a watch first")
                return@post
            }
            val ready = notification.normalized()
            val size = Messages.notificationJson(ready).toByteArray(Charsets.UTF_8).size
            if (size > WatchLinkProtocol.MAX_JSON_BYTES) {
                publish(lastSend = "Notification is too large to send")
                return@post
            }
            if (queue.size >= WatchLinkProtocol.MAX_QUEUE) queue.removeFirst()
            queue.addLast(ready)
            publish(queued = queue.size, lastSend = "Queued ${ready.title.ifBlank { ready.appName }}")
            pumpNotifications()
        }
    }

    override fun sendFindWatch() {
        handler.post {
            if (phase != Phase.READY) {
                publish(lastSend = "Connect the watch before asking it to ring")
                return@post
            }
            val id = CryptoBox.hex(CryptoBox.randomBytes(6)).take(12)
            val json = Messages.findJson("watch", "start", id, 30)
            sendJson(WatchLinkProtocol.COMMAND_UUID, FrameType.COMMAND, json, id, "find")
        }
    }

    override fun retryConnection() {
        handler.post {
            helloFailures = 0
            backoffMs = 1_000
            triedLastAddress = false
            cancelReconnect()
            if (phase == Phase.AUTH_FAILED) {
                publish(phase = Phase.RECONNECTING, detail = "Retrying")
            }
            if (running) connectNow()
        }
    }

    override fun unlink() {
        handler.post {
            val device = currentDevice
            if (subscribed) {
                sendJson(
                    WatchLinkProtocol.COMMAND_UUID,
                    FrameType.LINK,
                    Messages.unlinkJson(),
                    "unlink",
                    "unlink",
                )
            }
            handler.postDelayed({ finishUnlink(device) }, 400)
        }
    }

    private fun finishUnlink(device: BluetoothDevice?) {
        cancelReconnect()
        cancelAckTimeout()
        stopScan()
        closeGatt()
        queue.clear()
        outgoing = null
        linkAttempt = null
        helloFailures = 0
        store.clear()
        device?.let { removeBond(it) }
        ringer.stop()
        publish(
            phase = Phase.UNLINKED,
            detail = "No watch linked",
            queued = 0,
            watchName = "",
            watchId = "",
            fingerprint = "",
            lastSend = "Unlinked",
        )
    }

    private fun armFromOffer(offer: LinkOffer) {
        val keys = CryptoBox.newKeyPair()
        linkAttempt = LinkAttempt(
            sessionId = offer.sessionId,
            sessionPrefixHex = null,
            confirm = offer.confirm,
            watchId = offer.watchId,
            watchName = offer.name,
            watchPublicKey = offer.publicKey,
            ourPrivate = keys.private,
            ourPublic = CryptoBox.encodePublic(keys.public),
            deadlineMillis = (offer.expEpochSec + WatchLinkProtocol.LINK_SKEW_SEC) * 1000,
        )
        triedLastAddress = true
        helloFailures = 0
        publish(
            phase = Phase.SCANNING,
            detail = "Looking for ${offer.name}",
            watchName = offer.name,
            watchId = offer.watchId,
        )
        if (running) connectNow()
    }

    private fun armFromManual(manual: ManualCode) {
        val keys = CryptoBox.newKeyPair()
        linkAttempt = LinkAttempt(
            sessionId = null,
            sessionPrefixHex = manual.sessionPrefixHex,
            confirm = manual.confirm,
            watchId = null,
            watchName = null,
            watchPublicKey = null,
            ourPrivate = keys.private,
            ourPublic = CryptoBox.encodePublic(keys.public),
            deadlineMillis = System.currentTimeMillis() + 10 * 60 * 1000,
        )
        triedLastAddress = true
        helloFailures = 0
        publish(phase = Phase.SCANNING, detail = "Looking for a watch in link mode")
        if (running) connectNow()
    }

    @SuppressLint("MissingPermission")
    private fun connectNow() {
        if (!running) return
        val attempt = linkAttempt
        if (attempt != null && System.currentTimeMillis() > attempt.deadlineMillis) {
            linkAttempt = null
            publish(phase = Phase.UNLINKED, detail = "The link code expired")
            return
        }
        if (store.load() == null && linkAttempt == null) {
            publish(phase = Phase.UNLINKED, detail = "No watch linked")
            return
        }
        if (!bluetoothOn()) {
            publish(phase = Phase.RECONNECTING, detail = "Bluetooth is off")
            return
        }
        if (!hasScanPermission()) {
            publish(phase = Phase.RECONNECTING, detail = "Allow Bluetooth to look for the watch")
            return
        }
        val last = store.load()?.bondedAddress
        if (linkAttempt == null && last != null && !triedLastAddress) {
            triedLastAddress = true
            val device = adapter()?.getRemoteDevice(last)
            if (device != null) {
                connectDevice(device)
                val fallback = Runnable {
                    if (phase == Phase.CONNECTING) {
                        closeGatt()
                        startScan()
                    }
                }
                addressFallback = fallback
                handler.postDelayed(fallback, 8_000)
                return
            }
        }
        startScan()
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        stopScan()
        val scanner = adapter()?.bluetoothLeScanner
        if (scanner == null) {
            scheduleReconnect("Bluetooth scanner is unavailable")
            return
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(WatchLinkProtocol.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        publish(phase = Phase.SCANNING, detail = scanDetail())
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
        } catch (t: SecurityException) {
            scanning = false
            publish(detail = "Bluetooth permission was denied")
            Log.w(TAG, "startScan", t)
            return
        }
        val timeout = Runnable {
            if (!scanning) return@Runnable
            stopScan()
            scheduleReconnect("Watch is not in range")
        }
        scanTimeout = timeout
        handler.postDelayed(timeout, 12_000)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanTimeout?.let { handler.removeCallbacks(it) }
        scanTimeout = null
        if (!scanning) return
        scanning = false
        try {
            adapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private fun onScan(result: ScanResult) {
        if (gatt != null || phase == Phase.READY) return
        if (!matches(result)) return
        connectDevice(result.device)
    }

    private fun matches(result: ScanResult): Boolean {
        val data = result.scanRecord?.getServiceData(ParcelUuid(WatchLinkProtocol.SERVICE_UUID))
        val adv = data?.let { AdvPayload.parse(it) }
        val attempt = linkAttempt
        if (attempt != null) {
            if (adv == null || !adv.linkWindow) return false
            val hex = CryptoBox.hex(adv.id)
            if (attempt.sessionId != null) return hex.equals(attempt.sessionId, ignoreCase = true)
            val prefix = attempt.sessionPrefixHex ?: return false
            return hex.startsWith(prefix, ignoreCase = true)
        }
        val link = store.load() ?: return false
        if (adv != null && !adv.linkWindow) {
            return CryptoBox.hex(adv.id).equals(link.watchId, ignoreCase = true)
        }
        return result.device.address.equals(link.bondedAddress, ignoreCase = true)
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(device: BluetoothDevice) {
        stopScan()
        cancelAddressFallback()
        closeGatt()
        currentDevice = device
        publish(phase = Phase.CONNECTING, detail = "Connecting")
        try {
            gatt = device.connectGatt(app, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (t: SecurityException) {
            publish(detail = "Bluetooth permission was denied")
            Log.w(TAG, "connectGatt", t)
        }
    }

    private fun onConnected(connected: BluetoothGatt) {
        cancelAddressFallback()
        closing = false
        gatt = connected
        currentDevice = connected.device
        store.updateAddress(connected.device.address)
        writeCap = 20
        notifyEnables = 0
        subscribed = false
        ops.clear()
        inFlightOp = null
        publish(phase = Phase.DISCOVERING, detail = "Discovering WatchLink services")
        ops.add(Op.RequestMtu(WatchLinkProtocol.PREFERRED_MTU))
        pumpOps()
        val timeout = Runnable {
            if (inFlightOp is Op.RequestMtu) {
                Log.w(TAG, "MTU request timed out; continuing at 20 bytes")
                writeCap = 20
                inFlightOp = null
                ops.addFirst(Op.Discover)
                pumpOps()
            }
        }
        mtuTimeout = timeout
        handler.postDelayed(timeout, 4_000)
    }

    private fun onDropped(reason: String) {
        val pending = outgoing?.notification
        outgoing = null
        pendingHelloNonce = null
        cancelAckTimeout()
        if (pending != null) {
            queue.addFirst(pending)
            publish(queued = queue.size)
        }
        if (phase == Phase.AUTH_FAILED || !running) {
            closeGatt()
            return
        }
        scheduleReconnect(reason)
    }

    private fun scheduleReconnect(reason: String) {
        if (!running) return
        if (store.load() == null && linkAttempt == null) {
            publish(phase = Phase.UNLINKED, detail = reason)
            return
        }
        stopScan()
        closeGatt()
        if (reconnectScheduled) return
        reconnectScheduled = true
        val delay = jitter(backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(15_000)
        publish(phase = Phase.RECONNECTING, detail = "$reason. Retrying shortly.")
        val runnable = Runnable {
            reconnectScheduled = false
            connectNow()
        }
        reconnectRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        reconnectScheduled = false
    }

    private fun onSubscribed() {
        val attempt = linkAttempt
        if (attempt != null) {
            publish(phase = Phase.HANDSHAKING, detail = "Exchanging link keys")
            val sid = attempt.sessionId ?: attempt.sessionPrefixHex.orEmpty()
            val json = Messages.linkStartJson(attempt.ourPublic, attempt.confirm, phoneName(), sid)
            sendJson(WatchLinkProtocol.COMMAND_UUID, FrameType.LINK, json, "link", "link")
            return
        }
        startBondOrHello()
    }

    @SuppressLint("MissingPermission")
    private fun startBondOrHello() {
        val device = currentDevice
        if (device == null) {
            scheduleReconnect("Lost the watch before bonding")
            return
        }
        if (!hasConnectPermission()) {
            publish(detail = "Allow Bluetooth to bond")
            return
        }
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            sendHello()
            return
        }
        publish(phase = Phase.BONDING, detail = "Waiting for Bluetooth bonding")
        val started = try {
            createLeBond(device)
        } catch (t: SecurityException) {
            Log.w(TAG, "createBond", t)
            false
        }
        if (!started && device.bondState != BluetoothDevice.BOND_BONDED) {
            scheduleReconnect("Bluetooth bonding did not start")
        }
    }

    private fun sendHello() {
        val link = store.load()
        if (link == null) {
            publish(detail = "No saved link")
            return
        }
        publish(phase = Phase.HANDSHAKING, detail = "Checking the saved link")
        val nonce = CryptoBox.randomBytes(16)
        pendingHelloNonce = nonce
        val proof = CryptoBox.phoneHelloProof(
            CryptoBox.b64Decode(link.linkKeyB64),
            nonce,
            CryptoBox.hexDecode(link.watchId),
        )
        val json = Messages.helloJson(nonce, proof)
        sendJson(WatchLinkProtocol.COMMAND_UUID, FrameType.LINK, json, "hello", "hello")
    }

    private fun sendJson(uuid: UUID, type: FrameType, json: String, id: String, kind: String) {
        sendFrames(uuid, type, json.toByteArray(Charsets.UTF_8), id, kind, null)
    }

    private fun sendFrames(
        uuid: UUID,
        type: FrameType,
        payload: ByteArray,
        id: String,
        kind: String,
        notification: WatchNotification?,
    ) {
        val frames = try {
            FrameCodec.encode(type, payload, writeCap)
        } catch (e: ProtocolException) {
            publish(lastSend = e.message ?: "Could not frame the message")
            return
        }
        outgoing = Outgoing(notification, id, kind, frames.size)
        frames.forEachIndexed { index, frame ->
            ops.add(Op.Write(uuid, frame, "$kind:$index"))
        }
        pumpOps()
    }

    private fun pumpNotifications() {
        if (phase != Phase.READY || outgoing != null || ops.isNotEmpty() || inFlightOp != null) return
        if (queue.isEmpty()) return
        val next = queue.removeFirst()
        publish(queued = queue.size)
        val json = Messages.notificationJson(next).toByteArray(Charsets.UTF_8)
        sendFrames(WatchLinkProtocol.NOTIFICATION_UUID, FrameType.NOTIFICATION, json, next.id, "ntfy", next)
    }

    private fun onWriteFinished(op: Op.Write) {
        val current = outgoing ?: return
        if (!op.tag.startsWith(current.kind)) return
        current.written += 1
        if (current.written < current.frames) return
        val wait = if (current.kind == "ntfy" || current.kind == "find") 5_000L else 15_000L
        if (current.kind == "unlink") return
        armAckTimeout(current.id, wait)
    }

    private fun armAckTimeout(id: String, delayMs: Long) {
        cancelAckTimeout()
        val runnable = Runnable {
            val current = outgoing ?: return@Runnable
            if (current.id != id || current.written < current.frames) return@Runnable
            when (current.kind) {
                "ntfy" -> {
                    val note = current.notification
                    outgoing = null
                    if (note != null && current.retried.not()) {
                        queue.addFirst(note.copy())
                        val again = queue.removeFirst()
                        publish(lastSend = "No ack. Sending once more.")
                        val json = Messages.notificationJson(again).toByteArray(Charsets.UTF_8)
                        sendFrames(
                            WatchLinkProtocol.NOTIFICATION_UUID,
                            FrameType.NOTIFICATION,
                            json,
                            again.id,
                            "ntfy",
                            again,
                        )
                        outgoing?.retried = true
                    } else {
                        publish(lastSend = "Watch did not ack ${note?.title ?: id}")
                        pumpNotifications()
                    }
                }
                "link" -> onHelloFail("no link.ok")
                "hello" -> onHelloFail("no hello.ok")
                "find" -> {
                    outgoing = null
                    publish(lastSend = "Watch did not ack the ring")
                }
            }
        }
        ackTimeout = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun cancelAckTimeout() {
        ackTimeout?.let { handler.removeCallbacks(it) }
        ackTimeout = null
    }

    private fun finishOutgoing(message: String) {
        cancelAckTimeout()
        outgoing = null
        backoffMs = 1_000
        helloFailures = 0
        publish(lastSend = message)
        pumpNotifications()
    }

    @SuppressLint("MissingPermission")
    private fun pumpOps() {
        if (inFlightOp != null) return
        if (ops.isEmpty()) return
        val op = ops.removeFirst()
        val g = gatt
        if (g == null) {
            scheduleReconnect("GATT client closed")
            return
        }
        inFlightOp = op
        val ok = try {
            when (op) {
                is Op.RequestMtu -> g.requestMtu(op.mtu)
                is Op.Discover -> g.discoverServices()
                is Op.EnableNotify -> writeCccd(g, op.uuid)
                is Op.Write -> writeChar(g, op.uuid, op.bytes)
            }
        } catch (t: SecurityException) {
            Log.w(TAG, "gatt op", t)
            false
        }
        if (!ok) {
            inFlightOp = null
            if (op is Op.Write && op.tries < 2) {
                ops.addFirst(op.copy(tries = op.tries + 1))
                pumpOps()
            } else {
                scheduleReconnect("A Bluetooth write failed")
            }
        }
    }

    private fun completeOp(success: Boolean) {
        val op = inFlightOp
        inFlightOp = null
        if (op == null) return
        if (!success) {
            if (op is Op.Write && op.tries < 2) {
                ops.addFirst(op.copy(tries = op.tries + 1))
                pumpOps()
                return
            }
            if (op is Op.RequestMtu) {
                writeCap = 20
                ops.addFirst(Op.Discover)
                pumpOps()
                return
            }
            scheduleReconnect("The watch rejected a Bluetooth operation")
            return
        }
        when (op) {
            is Op.RequestMtu -> {
                mtuTimeout?.let { handler.removeCallbacks(it) }
                ops.addFirst(Op.Discover)
            }
            is Op.Discover -> {
                if (!prepareCharacteristics()) return
                ops.add(Op.EnableNotify(WatchLinkProtocol.ACK_UUID))
                ops.add(Op.EnableNotify(WatchLinkProtocol.COMMAND_UUID))
                ops.add(Op.EnableNotify(WatchLinkProtocol.HEALTH_UUID))
            }
            is Op.EnableNotify -> {
                notifyEnables += 1
                if (notifyEnables >= 3 && !subscribed) {
                    subscribed = true
                    pumpOps()
                    onSubscribed()
                    return
                }
            }
            is Op.Write -> onWriteFinished(op)
        }
        pumpOps()
    }

    private fun prepareCharacteristics(): Boolean {
        val service = gatt?.getService(WatchLinkProtocol.SERVICE_UUID)
        if (service == null) {
            scheduleReconnect("Watch is missing the WatchLink service")
            return false
        }
        val needed = listOf(
            WatchLinkProtocol.NOTIFICATION_UUID,
            WatchLinkProtocol.ACK_UUID,
            WatchLinkProtocol.COMMAND_UUID,
            WatchLinkProtocol.HEALTH_UUID,
        )
        if (needed.any { service.getCharacteristic(it) == null }) {
            scheduleReconnect("Watch is missing a WatchLink characteristic")
            return false
        }
        publish(phase = Phase.DISCOVERING, detail = "Subscribing to the watch")
        return true
    }

    @SuppressLint("MissingPermission")
    private fun writeCccd(gatt: BluetoothGatt, uuid: UUID): Boolean {
        val characteristic = gatt.getService(WatchLinkProtocol.SERVICE_UUID)
            ?.getCharacteristic(uuid)
            ?: return false
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        val descriptor = characteristic.getDescriptor(WatchLinkProtocol.CCCD_UUID) ?: return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeChar(gatt: BluetoothGatt, uuid: UUID, bytes: ByteArray): Boolean {
        val characteristic = gatt.getService(WatchLinkProtocol.SERVICE_UUID)
            ?.getCharacteristic(uuid)
            ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(
                characteristic,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun onIncoming(uuid: UUID, value: ByteArray) {
        val assembler = when (uuid) {
            WatchLinkProtocol.ACK_UUID -> ackAssembly
            WatchLinkProtocol.COMMAND_UUID -> commandAssembly
            WatchLinkProtocol.HEALTH_UUID -> healthAssembly
            else -> return
        }
        val message = try {
            val frame = FrameCodec.decode(value)
            assembler.push(frame, System.currentTimeMillis())
        } catch (e: ProtocolException) {
            Log.w(TAG, "bad frame: ${e.message}")
            null
        } ?: return
        val json = message.toString(Charsets.UTF_8)
        when (uuid) {
            WatchLinkProtocol.ACK_UUID -> onAckJson(json)
            WatchLinkProtocol.COMMAND_UUID -> onCommandJson(json)
            WatchLinkProtocol.HEALTH_UUID -> {
                FutureStubs.onHealthPayload(message)
                ackHealth(json)
            }
        }
    }

    private fun onAckJson(json: String) {
        val ack = try {
            Messages.parseAck(json)
        } catch (e: ProtocolException) {
            Log.w(TAG, "bad ack", e)
            return
        }
        val current = outgoing ?: return
        if (ack.id != current.id && ack.id != current.notification?.id) return
        when (ack.status) {
            "ok", "duplicate" -> finishOutgoing(
                if (current.kind == "ntfy") "Delivered" else "Watch answered ${current.kind}",
            )
            "cont" -> armAckTimeout(current.id, 5_000)
            "busy" -> {
                val note = current.notification
                outgoing = null
                if (note != null) queue.addFirst(note)
                handler.postDelayed({ pumpNotifications() }, 1_000)
            }
            "unauthorized" -> {
                outgoing = null
                publish(phase = Phase.HANDSHAKING, detail = "Watch asked for hello again")
                sendHello()
            }
            else -> {
                val note = current.notification
                outgoing = null
                publish(lastSend = "Watch rejected the message (${ack.err ?: ack.status})")
                if (note == null) pumpNotifications()
            }
        }
    }

    private fun onCommandJson(json: String) {
        val fields = try {
            MiniJson.parseObject(json)
        } catch (e: ProtocolException) {
            Log.w(TAG, "bad command", e)
            return
        }
        when (fields.str("t")) {
            "link.ok" -> onLinkOk(fields)
            "link.fail" -> onHelloFail(fields.str("err") ?: "link.fail")
            "hello.ok" -> onHelloOk(fields)
            "hello.fail" -> onHelloFail(fields.str("err") ?: "hello.fail")
            "find" -> onFind(fields)
            "ack" -> onAckJson(json)
            else -> Log.d(TAG, "ignored command ${fields.str("t")}")
        }
    }

    private fun onLinkOk(fields: Map<String, com.philbert.watchlink.protocol.JsonValue>) {
        val attempt = linkAttempt
        if (attempt == null) {
            Log.w(TAG, "link.ok with no attempt")
            return
        }
        try {
            val sid = (fields.str("sid") ?: throw ProtocolException("missing sid")).uppercase()
            val wid = (fields.str("wid") ?: throw ProtocolException("missing wid")).uppercase()
            val name = fields.str("name") ?: attempt.watchName ?: "Watch"
            val pk = CryptoBox.b64Decode(fields.str("pk") ?: throw ProtocolException("missing pk"))
            val fp = fields.str("fp") ?: throw ProtocolException("missing fp")
            if (attempt.sessionId != null && !sid.equals(attempt.sessionId, ignoreCase = true)) {
                throw ProtocolException("session id changed")
            }
            if (attempt.sessionPrefixHex != null && !sid.startsWith(attempt.sessionPrefixHex, ignoreCase = true)) {
                throw ProtocolException("session id does not match the code")
            }
            if (attempt.watchId != null && !wid.equals(attempt.watchId, ignoreCase = true)) {
                throw ProtocolException("watch id changed")
            }
            if (attempt.watchPublicKey != null && !attempt.watchPublicKey.contentEquals(pk)) {
                throw ProtocolException("watch key does not match the QR")
            }
            val secret = CryptoBox.sharedSecret(attempt.ourPrivate, CryptoBox.decodePublic(pk))
            val linkKey = CryptoBox.linkKey(secret, CryptoBox.hexDecode(sid))
            val localFp = CryptoBox.fingerprint(linkKey)
            if (localFp != fp) throw ProtocolException("fingerprint does not match")
            store.save(
                StoredLink(
                    watchId = wid,
                    watchName = name,
                    watchPublicKeyB64 = CryptoBox.b64(pk),
                    linkKeyB64 = CryptoBox.b64(linkKey),
                    fingerprint = localFp,
                    bondedAddress = currentDevice?.address,
                ),
            )
            linkAttempt = null
            outgoing = null
            cancelAckTimeout()
            publish(
                phase = Phase.BONDING,
                detail = "Linked. Codes should both read $localFp.",
                watchName = name,
                watchId = wid,
                fingerprint = localFp,
            )
            startBondOrHello()
        } catch (e: Exception) {
            Log.w(TAG, "link.ok rejected", e)
            onHelloFail(e.message ?: "bad link.ok")
        }
    }

    private fun onHelloOk(fields: Map<String, com.philbert.watchlink.protocol.JsonValue>) {
        val link = store.load()
        val sent = pendingHelloNonce
        if (link == null || sent == null) return
        try {
            val echo = CryptoBox.b64Decode(fields.str("echo") ?: throw ProtocolException("missing echo"))
            val nonce = CryptoBox.b64Decode(fields.str("nonce") ?: throw ProtocolException("missing nonce"))
            val proof = CryptoBox.b64Decode(fields.str("proof") ?: throw ProtocolException("missing proof"))
            if (!MessageDigest.isEqual(echo, sent)) throw ProtocolException("echo mismatch")
            val expect = CryptoBox.watchHelloProof(
                CryptoBox.b64Decode(link.linkKeyB64),
                nonce,
                sent,
                CryptoBox.hexDecode(link.watchId),
            )
            if (!MessageDigest.isEqual(expect, proof)) throw ProtocolException("bad proof")
            pendingHelloNonce = null
            outgoing = null
            cancelAckTimeout()
            helloFailures = 0
            backoffMs = 1_000
            triedLastAddress = false
            publish(
                phase = Phase.READY,
                detail = "Connected to ${link.watchName}",
                watchName = link.watchName,
                watchId = link.watchId,
                fingerprint = link.fingerprint,
            )
            pumpNotifications()
        } catch (e: Exception) {
            Log.w(TAG, "hello.ok rejected", e)
            onHelloFail(e.message ?: "bad hello")
        }
    }

    private fun onHelloFail(err: String) {
        helloFailures += 1
        outgoing = null
        pendingHelloNonce = null
        cancelAckTimeout()
        if (helloFailures >= 3) {
            publish(
                phase = Phase.AUTH_FAILED,
                detail = "The watch rejected the link ($err). Unlink and scan again, or tap retry.",
            )
            closeGatt()
            return
        }
        scheduleReconnect("Handshake failed ($err)")
    }

    private fun onFind(fields: Map<String, com.philbert.watchlink.protocol.JsonValue>) {
        if (fields.str("dir") != "phone") return
        val id = fields.str("id") ?: return
        val action = fields.str("act") ?: "start"
        val duration = (fields.long("dur") ?: 30L).toInt().coerceIn(1, 60)
        if (action == "stop" || id == findId && action != "start") {
            ringer.stop()
            findId = null
        } else {
            findId = id
            ringer.start(duration)
            main.post {
                val manager = app.getSystemService(android.app.NotificationManager::class.java)
                manager?.notify(WatchNotifications.ID_FIND, WatchNotifications.findNotification(app))
            }
        }
        val ack = Messages.ackJson(id, "ok")
        ops.add(
            Op.Write(
                WatchLinkProtocol.COMMAND_UUID,
                FrameCodec.encode(FrameType.ACK, ack.toByteArray(Charsets.UTF_8), writeCap).first(),
                "ack-find",
            ),
        )
        pumpOps()
    }

    private fun ackHealth(json: String) {
        val fields = try {
            MiniJson.parseObject(json)
        } catch (_: ProtocolException) {
            return
        }
        val kind = fields.str("kind") ?: "health"
        val ts = fields.long("ts") ?: 0L
        val ack = Messages.ackJson("$kind:$ts", "ok")
        val frames = FrameCodec.encode(FrameType.ACK, ack.toByteArray(Charsets.UTF_8), writeCap)
        ops.add(Op.Write(WatchLinkProtocol.COMMAND_UUID, frames.first(), "ack-health"))
        pumpOps()
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        cancelAddressFallback()
        mtuTimeout?.let { handler.removeCallbacks(it) }
        val current = gatt ?: return
        gatt = null
        subscribed = false
        notifyEnables = 0
        ops.clear()
        inFlightOp = null
        closing = true
        try {
            current.disconnect()
            current.close()
        } catch (_: Exception) {
        }
    }

    private fun cancelAddressFallback() {
        addressFallback?.let { handler.removeCallbacks(it) }
        addressFallback = null
    }

    private fun onBondState(device: BluetoothDevice, state: Int, previous: Int) {
        val current = currentDevice ?: return
        if (!device.address.equals(current.address, ignoreCase = true)) return
        if (state == BluetoothDevice.BOND_BONDED) {
            if (phase != Phase.READY && subscribed && linkAttempt == null) sendHello()
        } else if (state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING) {
            scheduleReconnect("Bluetooth bond was cancelled")
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            app.registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    handler.post {
                        if (state == BluetoothAdapter.STATE_ON) {
                            backoffMs = 1_000
                            triedLastAddress = false
                            cancelReconnect()
                            connectNow()
                        } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                            stopScan()
                            closeGatt()
                            publish(phase = Phase.RECONNECTING, detail = "Bluetooth is off")
                        }
                    }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = parcelDevice(intent)
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    val previous = intent.getIntExtra(
                        BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                        BluetoothDevice.BOND_NONE,
                    )
                    if (device != null) handler.post { onBondState(device, state, previous) }
                }
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { onScan(result) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                scheduleReconnect("Scan failed ($errorCode)")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    onConnected(gatt)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (closing) {
                        closing = false
                        return@post
                    }
                    val reason = if (status == BluetoothGatt.GATT_SUCCESS) "Disconnected" else "Link lost ($status)"
                    onDropped(reason)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) writeCap = (mtu - 3).coerceAtLeast(20)
                if (inFlightOp is Op.RequestMtu) completeOp(true)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (inFlightOp is Op.Discover) completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.postDelayed({
                if (inFlightOp is Op.EnableNotify) completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }, 150)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            handler.post {
                if (inFlightOp is Op.Write) completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT >= 33) return
            val value = characteristic.value ?: return
            handler.post { onIncoming(characteristic.uuid, value) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handler.post { onIncoming(characteristic.uuid, value) }
        }
    }

    private fun publish(
        phase: Phase? = null,
        detail: String? = null,
        lastSend: String? = null,
        queued: Int? = null,
        watchName: String? = null,
        watchId: String? = null,
        fingerprint: String? = null,
    ) {
        if (phase != null) this.phase = phase
        _state.update { current ->
            current.copy(
                phase = phase ?: current.phase,
                detail = detail ?: current.detail,
                lastSend = lastSend ?: current.lastSend,
                queued = queued ?: current.queued,
                watchName = watchName?.takeIf { it.isNotEmpty() } ?: current.watchName.takeIf { watchName == null },
                watchId = watchId?.takeIf { it.isNotEmpty() } ?: current.watchId.takeIf { watchId == null },
                fingerprint = fingerprint?.takeIf { it.isNotEmpty() }
                    ?: current.fingerprint.takeIf { fingerprint == null },
            )
        }
    }

    private fun initialState(): BridgeUiState {
        val link = store.load()
        return if (link == null) {
            BridgeUiState()
        } else {
            BridgeUiState(
                phase = Phase.RECONNECTING,
                watchName = link.watchName,
                watchId = link.watchId,
                fingerprint = link.fingerprint,
                detail = "Saved link to ${link.watchName}. Waiting for Bluetooth.",
            )
        }
    }

    private fun scanDetail(): String {
        val name = linkAttempt?.watchName ?: store.load()?.watchName
        return if (name.isNullOrBlank()) "Looking for a WatchLink watch" else "Looking for $name"
    }

    private fun bluetoothOn(): Boolean = adapter()?.isEnabled == true

    private fun adapter() = app.getSystemService(BluetoothManager::class.java)?.adapter

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return granted(android.Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            granted(android.Manifest.permission.BLUETOOTH_SCAN) && hasConnectPermission()
        } else {
            granted(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun granted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun phoneName(): String {
        val global = try {
            Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: SecurityException) {
            null
        }
        return global?.take(32)?.ifBlank { null } ?: Build.MODEL?.take(32) ?: "Android"
    }

    private fun jitter(base: Long): Long {
        val delta = (base * 0.2).toLong()
        if (delta == 0L) return base
        val span = (delta * 2).toInt()
        val roll = CryptoBox.randomBytes(1)[0].toInt() and 0xFF
        return base - delta + (roll % (span + 1))
    }

    @Suppress("DEPRECATION")
    private fun parcelDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun createLeBond(device: BluetoothDevice): Boolean {
        return try {
            val method = device.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
            method.invoke(device, BluetoothDevice.TRANSPORT_LE) as Boolean
        } catch (_: Exception) {
            device.createBond()
        }
    }

    @SuppressLint("MissingPermission")
    private fun removeBond(device: BluetoothDevice) {
        try {
            device.javaClass.getMethod("removeBond").invoke(device)
        } catch (t: Exception) {
            Log.w(TAG, "removeBond", t)
        }
    }

    private sealed class Op {
        data class RequestMtu(val mtu: Int) : Op()
        data object Discover : Op()
        data class EnableNotify(val uuid: UUID) : Op()
        data class Write(val uuid: UUID, val bytes: ByteArray, val tag: String, val tries: Int = 0) : Op()
    }

    private class Outgoing(
        val notification: WatchNotification?,
        val id: String,
        val kind: String,
        val frames: Int,
        var written: Int = 0,
        var retried: Boolean = false,
    )

    private class LinkAttempt(
        val sessionId: String?,
        val sessionPrefixHex: String?,
        val confirm: String,
        val watchId: String?,
        val watchName: String?,
        val watchPublicKey: ByteArray?,
        val ourPrivate: PrivateKey,
        val ourPublic: ByteArray,
        val deadlineMillis: Long,
    )

    private companion object {
        const val TAG = "WatchLink"
    }
}
