package com.weenas.miconnect

import android.content.Context
import com.weenas.miconnect.auth.MiPlaySafety
import com.weenas.miconnect.control.MiPlayFrame
import com.weenas.miconnect.control.MiPlayFrameReader
import com.weenas.miconnect.control.MiPlayNotifications
import com.weenas.miconnect.discovery.MiPlayDiscovery
import com.weenas.miconnect.wfd.MiPlayWfdSession
import com.weenas.miconnect.MiPlayLog as Log
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** MiPlay protocol server. It owns only discovery/control; the host app owns admission and audio output. */
class MiPlayReceiver(context: Context, private val listener: Listener) {
    enum class RemoteCommand(val path: String) {
        PLAY("play"), PAUSE("pause"), PLAY_PAUSE("playpause"), PREVIOUS("previtem"), NEXT("nextitem")
    }

    interface Listener {
        /** Called only when a phone tries OPEN. It must apply the host app's device and current-source policy. */
        fun admit(peerIp: String, phoneName: String): Boolean
        fun onConnecting(peerIp: String, phoneName: String)
        fun onFirstMedia(peerIp: String, phoneName: String)
        fun onPcm(pcm: ByteArray, sampleRate: Int)
        fun onPause()
        fun onResume()
        /** Current sender state for MiPlay GET_STATE replies. */
        fun isPlaying(): Boolean
        fun onMetadata(title: String?, artist: String?, album: String?, coverArt: ByteArray? = null, durationMs: Long = 0L)
        fun onPosition(positionMs: Long) {}
        fun onRemoteControlsReady()
        fun onVolume(percent: Int)
        fun currentVolume(): Int
        fun onEnded(peerIp: String, reason: String?)
    }

    private val app = context.applicationContext
    private val discovery = MiPlayDiscovery(app)
    private val preferences = app.getSharedPreferences("miplay_playback", Context.MODE_PRIVATE)
    private val sessions = Collections.newSetFromMap(ConcurrentHashMap<ControlSession, Boolean>())
    private val leaseLock = Any()
    @Volatile private var leaseOwner: ControlSession? = null
    private var pendingOwner: ControlSession? = null
    @Volatile private var advertisedName: String = "MiConnect"
    @Volatile private var server: ServerSocket? = null
    @Volatile private var accepting: Thread? = null

    fun start(name: String): Boolean {
        if (server != null) return true
        advertisedName = name.ifBlank { "MiConnect" }
        return try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(MiPlayDiscovery.CONTROL_PORT), 8)
            }
            server = socket
            if (!discovery.start(name, MiPlayDiscovery.CONTROL_PORT)) {
                socket.close()
                server = null
                return false
            }
            accepting = Thread({ acceptLoop(socket) }, "MiConnect-accept").apply { isDaemon = true; start() }
            Log.i(TAG, "MiPlay listening on TCP ${MiPlayDiscovery.CONTROL_PORT}")
            true
        } catch (error: Exception) {
            Log.e(TAG, "Could not start MiPlay receiver", error)
            stop()
            false
        }
    }

    fun stop() {
        discovery.stop()
        val socket = server
        server = null
        runCatching { socket?.close() }
        synchronized(leaseLock) {
            leaseOwner = null
            pendingOwner = null
        }
        sessions.toList().forEach { it.close("receiver stopped") }
        sessions.clear()
        accepting = null
    }

    /** Stops just the active phone session gracefully; the control channel and discovery stay available. */
    fun stopActiveSession(reason: String = "stopped by receiver"): Boolean {
        val active = synchronized(leaseLock) { leaseOwner } ?: return false
        release(active, reason, removeSession = false)
        active.requestStop(reason)
        return true
    }

    /** Queue sender controls on the active control thread so encryption stays serialized. */
    fun remoteControl(command: RemoteCommand): Boolean {
        val active = synchronized(leaseLock) { leaseOwner } ?: return false
        val route = sessions.asSequence()
            .filter { it.peerIp == active.peerIp && it.isReverseControlReady() }
            .maxByOrNull { it.reverseControlReadyAtMs() }
            ?: return false
        return route.requestRemoteControl(command)
    }

    private fun hasReadyRemoteControlRoute(peerIp: String): Boolean =
        sessions.any { it.peerIp == peerIp && it.isReverseControlReady() }

    private fun acceptLoop(server: ServerSocket) {
        while (this.server === server) {
            try {
                val socket = server.accept().apply {
                    tcpNoDelay = true
                    soTimeout = CONTROL_POLL_MS
                }
                if (socket.inetAddress !is Inet4Address) {
                    socket.close()
                    continue
                }
                val session = ControlSession(socket)
                sessions += session
                Thread(session, "MiConnect-${socket.inetAddress.hostAddress}").apply { isDaemon = true; start() }
            } catch (_: SocketException) {
                if (this.server !== server) return
            } catch (error: Exception) {
                if (this.server === server) Log.w(TAG, "MiPlay accept failed: ${error.message}")
            }
        }
    }

    private fun claim(session: ControlSession, peerIp: String, phoneName: String): Boolean {
        val reserved = synchronized(leaseLock) {
            if (leaseOwner != null || pendingOwner != null || session.isClosed()) false
            else {
                pendingOwner = session
                true
            }
        }
        if (!reserved) {
            Log.i(TAG, "MiPlay OPEN refused from ${Log.personal(peerIp)}: output slot is occupied")
            return false
        }
        if (!listener.admit(peerIp, phoneName)) {
            synchronized(leaseLock) { if (pendingOwner === session) pendingOwner = null }
            return false
        }
        val acquired = synchronized(leaseLock) {
            if (pendingOwner === session && !session.isClosed() && server != null) {
                pendingOwner = null
                leaseOwner = session
                true
            } else {
                if (pendingOwner === session) pendingOwner = null
                false
            }
        }
        if (!acquired) {
            listener.onEnded(peerIp, "MiPlay lease cancelled while opening")
            return false
        }
        if (session.isClosed()) return false
        preferences.getInt("volume", 80).coerceIn(0, 100).let(listener::onVolume)
        listener.onConnecting(peerIp, phoneName)
        Log.i(TAG, "MiPlay output slot acquired by ${Log.personal(phoneName)} at ${Log.personal(peerIp)}")
        return true
    }

    /** Xiaomi may send track changes on a second authenticated control socket from the same phone. */
    private fun hasActiveLeaseForPeer(peerIp: String): Boolean =
        synchronized(leaseLock) { leaseOwner?.let { it.peerIp == peerIp && !it.isClosed() } == true }

    private fun release(session: ControlSession, reason: String?, removeSession: Boolean = true) {
        val wasOwner = synchronized(leaseLock) {
            if (pendingOwner === session) pendingOwner = null
            if (leaseOwner !== session) false else {
                leaseOwner = null
                true
            }
        }
        if (wasOwner) listener.onEnded(session.peerIp, reason)
        if (removeSession) sessions -= session
    }

    private inner class ControlSession(private val socket: Socket) : Runnable {
        val peerIp: String = socket.inetAddress.hostAddress ?: ""
        private val closed = AtomicBoolean()
        private val events = LinkedBlockingQueue<Event>()
        private val metadataGate = MiPlayMetadataGate()
        private var phoneName = peerIp
        private var opened = false
        private var authenticated = false
        private var safetyPhase = SafetyPhase.OFF
        private var derived: MiPlaySafety.Derived? = null
        private var inboundSafety: MiPlaySafety.CipherChain? = null
        private var outboundSafety: MiPlaySafety.CipherChain? = null
        private var authMessage: String? = null
        private var phoneAuthMessage: String? = null
        private var selectedHmacKey: ByteArray? = null
        // HyperOS reserves 1..4 for the pre-auth channel; its secure route
        // notifications begin at 5, with mediaInfoEx/GetMediaInfo at 8.
        private var outgoingNotifySequence = 4
        @Volatile private var reverseControlReady = false
        @Volatile private var reverseControlReadyAtMs = 0L
        @Volatile private var lastActivityAt = android.os.SystemClock.elapsedRealtime()
        @Volatile private var wfd: MiPlayWfdSession? = null

        override fun run() {
            var reason: String? = null
            try {
                sendLegacyChallenge()
                val reader = MiPlayFrameReader(socket.getInputStream())
                while (!closed.get()) {
                    val event = events.poll(50, TimeUnit.MILLISECONDS)
                    if (event != null) processEvent(event)
                    val now = android.os.SystemClock.elapsedRealtime()
                    val timeout = if (!authenticated) PRE_AUTH_TIMEOUT_MS else SESSION_IDLE_TIMEOUT_MS
                    if (now - lastActivityAt > timeout) error("MiPlay ${if (authenticated) "idle" else "handshake"} timeout")
                    try {
                        val frame = reader.readNext() ?: error("MiPlay control connection closed")
                        lastActivityAt = now
                        handle(frame)
                    } catch (_: java.net.SocketTimeoutException) {
                        // Poll the WFD event queue and idle timer without a second control reader.
                    }
                }
            } catch (error: Exception) {
                if (!closed.get()) {
                    reason = error.message ?: error.javaClass.simpleName
                    Log.w(TAG, "MiPlay control session ${Log.personal(peerIp)} ended: $reason")
                }
            } finally {
                close(reason)
            }
        }

        fun close(reason: String?) {
            if (!closed.compareAndSet(false, true)) return
            wfd?.close(reason)
            wfd = null
            runCatching { socket.close() }
            release(this, reason)
        }

        fun isClosed() = closed.get()

        private fun sendLegacyChallenge() {
            val challenge = (10_000_000_000_0000L + SecureRandom().nextLong().ushr(1) % 90_000_000_000_0000L).toString()
            legacyChallenge = challenge
            send(MiPlayFrame(LEGACY_CHALLENGE, 0, challenge.toByteArray(Charsets.US_ASCII)), encrypt = false)
        }

        private var legacyChallenge: String = ""

        private fun handle(frame: MiPlayFrame) {
            if (frame.command == SOURCE_VERSION) {
                send(MiPlayFrame(SOURCE_VERSION_ACK, frame.sequence, SOURCE_VERSION_TEXT.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)), encrypt = false)
                return
            }
            when (frame.command) {
                SAFETY_INFO -> handleSafetyInfo(frame)
                SAFETY_AUTH -> handleSafetyAuth(frame)
                SAFETY_AUTH_ACK -> handleSafetyAuthAck(frame)
                LEGACY_CHALLENGE_ACK -> handleLegacyAck(frame)
                else -> {
                    if (!authenticated) error("MiPlay command arrived before legacy authentication")
                    if (safetyPhase == SafetyPhase.WAIT_PHONE_AUTH || safetyPhase == SafetyPhase.WAIT_PHONE_ACK) {
                        error("MiPlay business command arrived during Safety authentication")
                    }
                    val payload = if (safetyPhase == SafetyPhase.SECURE) {
                        inboundSafety?.decrypt(frame.payload) ?: error("Invalid encrypted MiPlay payload")
                    } else frame.payload
                    handleBusiness(frame.copy(payload = payload))
                }
            }
        }

        private fun handleLegacyAck(frame: MiPlayFrame) {
            if (authenticated || frame.sequence != 0 || legacyChallenge.isEmpty()) error("Unexpected MiPlay legacy authentication")
            val expected = MiPlaySafety.legacyResponse(legacyChallenge).toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expected, frame.payload)) error("MiPlay legacy challenge failed")
            authenticated = true
            lastActivityAt = android.os.SystemClock.elapsedRealtime()
            Log.i(TAG, "MiPlay legacy handshake synchronized for ${Log.personal(peerIp)}")
        }

        private fun handleSafetyInfo(frame: MiPlayFrame) {
            if (!authenticated || safetyPhase != SafetyPhase.OFF) error("Unexpected MiPlay SafetyInfo")
            val envelope = MiPlaySafety.parseEnvelope(frame.payload, "cmd") ?: error("Invalid SafetyInfo envelope")
            val offered = JSONObject(String(envelope.second, Charsets.UTF_8))
            requireMask(offered, "authKeyTypes", 1)
            requireMask(offered, "authAlgorithmTypes", 4)
            requireMask(offered, "integrityTypes", 1)
            requireMask(offered, "aesKeyTypes", 1)
            requireMask(offered, "aesIvTypes", 2)
            val local = socket.localAddress.hostAddress ?: error("No local address for Safety key derivation")
            val peer = socket.inetAddress.hostAddress ?: error("No peer address for Safety key derivation")
            derived = MiPlaySafety.derive(local, socket.localPort, peer, socket.port)
            val choice = "{\"result\":\"0\",\"authKeyType\":\"1\",\"authAlgorithmType\":\"4\",\"integrityType\":\"1\",\"aesKeyType\":\"1\",\"aesIvType\":\"2\"}".toByteArray(Charsets.UTF_8)
            send(MiPlayFrame(SAFETY_INFO_ACK, frame.sequence, MiPlaySafety.envelope("ack", choice)), encrypt = false)
            outboundSafety = derived!!.outbound()
            authMessage = md5((System.currentTimeMillis() * 1000).toString().toByteArray(Charsets.US_ASCII))
            safetyPhase = SafetyPhase.WAIT_PHONE_AUTH
            sendSafetyEnvelope(SAFETY_AUTH, 0, "cmd", JSONObject().put("authMsg", authMessage).toString())
            Log.i(TAG, "MiPlay Safety negotiated with type-1 key material")
        }

        private fun handleSafetyAuth(frame: MiPlayFrame) {
            if (safetyPhase != SafetyPhase.WAIT_PHONE_AUTH) error("Unexpected MiPlay SafetyAuth")
            val parsed = decryptFirstSafety(frame.payload) ?: error("MiPlay SafetyAuth IV/CRC/envelope check failed")
            if (parsed.first != "cmd") error("Unexpected encrypted SafetyAuth direction")
            val json = JSONObject(String(parsed.second, Charsets.UTF_8))
            phoneAuthMessage = json.optString("authMsg").takeIf { it.matches(Regex("[0-9a-fA-F]{32}")) }
                ?: error("Invalid phone Safety challenge")
            val response = MiPlaySafety.hmacSha256(derived!!.authKey.toByteArray(Charsets.US_ASCII), phoneAuthMessage!!.toByteArray(Charsets.US_ASCII))
                .toHex()
            sendSafetyEnvelope(SAFETY_AUTH_ACK, frame.sequence, "ack", JSONObject().put("result", "0").put("authMsgAck", response).toString())
            safetyPhase = SafetyPhase.WAIT_PHONE_ACK
        }

        private fun handleSafetyAuthAck(frame: MiPlayFrame) {
            if (safetyPhase != SafetyPhase.WAIT_PHONE_ACK) error("Unexpected MiPlay SafetyAuthAck")
            val encrypted = inboundSafety?.decrypt(frame.payload) ?: error("Invalid encrypted SafetyAuthAck")
            val envelope = MiPlaySafety.parseEnvelope(encrypted, "ack") ?: error("Invalid SafetyAuthAck envelope")
            val json = JSONObject(String(envelope.second, Charsets.UTF_8))
            val supplied = json.optString("authMsgAck").lowercase()
            val challenge = authMessage ?: error("Missing receiver Safety challenge")
            val validKey = MiPlaySafety.keyVariants(derived!!.authKey).firstOrNull { key ->
                val expected = MiPlaySafety.hmacSha256(key, challenge.toByteArray(Charsets.US_ASCII)).toHex()
                MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), supplied.toByteArray(Charsets.US_ASCII))
            } ?: error("MiPlay Safety challenge response did not match")
            selectedHmacKey = validKey
            // Some clients require the receiver to repeat its response with the key representation they used.
            if (!validKey.contentEquals(MiPlaySafety.keyVariants(derived!!.authKey).first())) {
                val clientChallenge = phoneAuthMessage ?: error("Missing phone Safety challenge")
                val response = MiPlaySafety.hmacSha256(validKey, clientChallenge.toByteArray(Charsets.US_ASCII)).toHex()
                sendSafetyEnvelope(SAFETY_AUTH_ACK, frame.sequence, "ack", JSONObject().put("result", "0").put("authMsgAck", response).toString())
            }
            safetyPhase = SafetyPhase.SECURE
            Log.i(TAG, "MiPlay Safety mutual challenge verified; encrypted control enabled")
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("mode", 2)))
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.emptyMediaInfoEx()))
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("state", 0)))
        }

        private fun decryptFirstSafety(payload: ByteArray): Pair<String, ByteArray>? {
            val keys = derived ?: return null
            for (iv in listOf(keys.nominalIv, keys.keyIv)) {
                val candidate = keys.inbound(iv)
                val decrypted = candidate.decrypt(payload) ?: continue
                val envelope = MiPlaySafety.parseEnvelope(decrypted, "cmd") ?: continue
                inboundSafety = candidate
                return envelope
            }
            return null
        }

        private fun sendSafetyEnvelope(command: Int, sequence: Int, label: String, json: String) {
            val plain = MiPlaySafety.envelope(label, json.toByteArray(Charsets.UTF_8))
            val encrypted = outboundSafety?.encrypt(plain) ?: error("MiPlay Safety output cipher is unavailable")
            send(MiPlayFrame(command, sequence, encrypted), encrypt = false)
        }

        private fun requireMask(json: JSONObject, field: String, value: Int) {
            val text = json.optString(field)
            val mask = when {
                text.startsWith("0x", true) -> text.drop(2).toLongOrNull(16)?.toInt()
                text.isNotEmpty() -> text.toLongOrNull()?.toInt()
                else -> null
            } ?: error("MiPlay SafetyInfo omitted $field")
            if (mask and value == 0) error("MiPlay SafetyInfo does not offer $field bit $value")
        }

        private fun handleBusiness(frame: MiPlayFrame) {
            Log.d(
                TAG,
                "MiPlay control frame command=0x${frame.command.toString(16)} " +
                    "sequence=${frame.sequence} payloadBytes=${frame.payload.size} opened=$opened"
            )
            when (frame.command) {
                OPEN -> openWfd(frame)
                CLOSE -> close("phone sent Close")
                PAUSE -> {
                    ack(PAUSE_ACK, frame.sequence)
                    listener.onPause()
                }
                RESUME -> {
                    ack(RESUME_ACK, frame.sequence)
                    listener.onResume()
                }
                SET_VOLUME -> {
                    val value = parseVolume(frame.payload)
                    ack(SET_VOLUME_ACK, frame.sequence)
                    if (value != null) {
                        preferences.edit().putInt("volume", value).apply()
                        listener.onVolume(value)
                        notifyVolume(value)
                    } else Log.w(TAG, "Ignored malformed or out-of-range MiPlay volume")
                }
                GET_VOLUME -> reply(GET_VOLUME_ACK, frame.sequence, scalar(listener.currentVolume().coerceIn(0, 100)))
                SET_MEDIA_INFO -> {
                    ack(SET_MEDIA_INFO_ACK, frame.sequence)
                    receiveMediaInfo(frame.payload, frame.command)
                }
                ALONE_MEDIA_PLAYER_SET_MEDIA_INFO -> {
                    send(MiPlayFrame(ALONE_MEDIA_PLAYER_SET_MEDIA_INFO_ACK, frame.sequence, byteArrayOf()))
                    receiveMediaInfo(frame.payload, frame.command)
                }
                GET_MEDIA_INFO -> {
                    val sequence = nextNotifySequence()
                    sendNotify(MiPlayFrame(NOTIFY, sequence, MiPlayNotifications.emptyMediaInfoEx()))
                    reverseControlReady = true
                    reverseControlReadyAtMs = android.os.SystemClock.elapsedRealtime()
                    Log.i(TAG, "MiPlay reverse-control callback advertised notifySequence=$sequence")
                    if (opened || hasActiveLeaseForPeer(peerIp)) listener.onRemoteControlsReady()
                }
                PAUSE_MEDIA_PLAYER_ACK, RESUME_MEDIA_PLAYER_ACK,
                PREVIOUS_MEDIA_PLAYER_ACK, NEXT_MEDIA_PLAYER_ACK -> Unit
                GET_POSITION -> ack(GET_POSITION_ACK, frame.sequence)
                SET_POSITION -> {
                    if (frame.payload.size == 8) {
                        val posMs = ((MiPlayFrame.readInt(frame.payload, 0).toLong() and 0xffffffffL) shl 32) or
                            (MiPlayFrame.readInt(frame.payload, 4).toLong() and 0xffffffffL)
                        if (opened) listener.onPosition(posMs)
                        val tag = "postion".toByteArray(Charsets.US_ASCII)
                        val payload = ByteArray(1 + tag.size + 1 + 8).also {
                            it[0] = tag.size.toByte()
                            tag.copyInto(it, 1)
                            it[1 + tag.size] = 0x09
                            frame.payload.copyInto(it, 2 + tag.size)
                        }
                        sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), payload))
                    }
                }
                HEARTBEAT -> ack(HEARTBEAT_ACK, frame.sequence)
                GET_STATE -> reply(GET_STATE_ACK, frame.sequence, playbackStatePayload())
                SET_MEDIA_STATE -> {
                    ack(SET_MEDIA_STATE_ACK, frame.sequence)
                    MiPlayPlaybackState.decode(frame.payload)?.let { playing ->
                        // HyperOS can replay a cached paused snapshot while audio is
                        // already flowing. PCM activity remains the authority for UI state.
                        Log.d(TAG, "MiPlay SET_MEDIA_STATE snapshot playing=$playing acknowledged")
                    } ?: Log.w(TAG, "MiPlay SET_MEDIA_STATE had an unknown payload")
                }
                ALONE_MEDIA_PLAYER_SET_STATE -> {
                    send(MiPlayFrame(ALONE_MEDIA_PLAYER_SET_STATE_ACK, frame.sequence, byteArrayOf()))
                    MiPlayPlaybackState.decode(frame.payload)?.let { playing ->
                        Log.d(TAG, "MiPlay companion SET_STATE snapshot playing=$playing acknowledged")
                    } ?: Log.w(TAG, "MiPlay companion SET_STATE had an unknown payload")
                }
                ALONE_MEDIA_PLAYER_GET_STATE -> send(
                    MiPlayFrame(ALONE_MEDIA_PLAYER_GET_STATE_ACK, frame.sequence, playbackStatePayload())
                )
                GET_DEVICE_INFO -> reply(GET_DEVICE_INFO_ACK, frame.sequence, deviceInfo())
                GET_MIRROR_MODE -> reply(GET_MIRROR_MODE_ACK, frame.sequence, scalar(2))
                SET_LOCAL_DEVICE_INFO -> {
                    parseMediaInfo(frame.payload)?.let { root ->
                        (root.optJSONObject("mediaInfo") ?: root.optJSONObject("media_info") ?: root)
                            .optStringOrNull("sourceName")?.let { phoneName = it.take(120) }
                    }
                    ack(SET_LOCAL_DEVICE_INFO_ACK, frame.sequence)
                }
                SET_PLAY_SOURCE -> {
                    ack(SET_PLAY_SOURCE_ACK, frame.sequence)
                    Log.i(TAG, "MiPlay play-source context registered")
                }
                ADD_MIRROR -> ack(ADD_MIRROR_ACK, frame.sequence)
                SOURCE_CAPABILITY_UPDATE -> send(
                    MiPlayFrame(SOURCE_CAPABILITY_UPDATE_ACK, frame.sequence, capabilityUpdateAckPayload())
                )
                else -> error("Unknown MiPlay command 0x${frame.command.toString(16)}")
            }
        }

        private fun receiveMediaInfo(payload: ByteArray, command: Int) {
            val root = parseMediaInfo(payload) ?: return
            val info = root.optJSONObject("mediaInfo") ?: root.optJSONObject("media_info") ?: root
            val metadata = MiPlayMetadataParser.parse(root)
            val companionUpdate = hasActiveLeaseForPeer(peerIp)
            Log.i(
                TAG,
                "MiPlay media info command=0x${command.toString(16)} beforeOpen=${!opened} " +
                    "companionUpdate=$companionUpdate rootKeys=${root.keyNames()} fields=${info.keyNames()} " +
                    "artwork=${info.artworkShape()} parsed=${metadata != null}"
            )
            metadata?.let {
                if (opened || companionUpdate) listener.onMetadata(it.title, it.artist, it.album, it.coverArt, it.durationMs)
                else metadataGate.receive(it)?.let { ready ->
                    listener.onMetadata(ready.title, ready.artist, ready.album, ready.coverArt, ready.durationMs)
                }
            }
        }

        private fun openWfd(frame: MiPlayFrame) {
            val uriText = frame.payload.toString(Charsets.UTF_8).removeSuffix("\u0000")
            val uri = java.net.URI(uriText)
            require(uri.scheme == "wfd" && uri.host != null && uri.port in 1..65535) { "Invalid MiPlay WFD URI" }
            val target = InetAddress.getByName(uri.host)
            require(target is Inet4Address && target == socket.inetAddress) { "MiPlay WFD target does not match control peer" }
            val query = uri.rawQuery.orEmpty().split('&').associate { part ->
                val pair = part.split('=', limit = 2)
                pair[0] to pair.getOrElse(1) { "" }
            }
            val mirrorMode = query["mirrorMode"]?.toIntOrNull()
            require(mirrorMode != null && mirrorMode in 0..255) { "MiPlay OPEN omitted a valid mirror mode" }
            // OPEN's mode is sender-selected metadata, not proof that a video
            // stream is requested. This receiver remains audio-only: the WFD
            // offer below advertises no video format and AAC audio only. Some
            // Xiaomi phones send mode=1 for audio even though GetMirrorMode
            // advertises the receiver's audio capability as mode=2.
            Log.i(TAG, "MiPlay OPEN requested mirror mode=$mirrorMode; negotiating audio-only WFD")
            if (!claim(this, peerIp, phoneName)) error("MiPlay OPEN refused by the host app access or occupied output slot")
            opened = true
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("mode", mirrorMode)))
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("state", 0)))
            if (hasReadyRemoteControlRoute(peerIp)) listener.onRemoteControlsReady()
            metadataGate.onOpen()?.let {
                listener.onMetadata(it.title, it.artist, it.album, it.coverArt, it.durationMs)
                Log.i(TAG, "MiPlay pre-OPEN media info applied to active playback")
            }
            wfd?.close("reopened by the same phone")
            val next = MiPlayWfdSession(
                target,
                uri.port,
                onReady = { events.offer(Event.RtspReady) },
                onFirstAudio = { events.offer(Event.FirstMedia) },
                onActivity = { lastActivityAt = android.os.SystemClock.elapsedRealtime() },
                onPcm = listener::onPcm,
                onEnded = { error -> events.offer(Event.MediaEnded(error)) }
            )
            wfd = next
            next.start()
            Log.i(TAG, "MiPlay reverse WFD requested by ${Log.personal(phoneName)} at ${Log.personal(peerIp)}")
        }

        private fun processEvent(event: Event) {
            when (event) {
                Event.RtspReady -> {
                    lastActivityAt = android.os.SystemClock.elapsedRealtime()
                    Log.i(TAG, "MiPlay RTSP handshake ready for ${Log.personal(peerIp)}")
                }
                Event.FirstMedia -> {
                    lastActivityAt = android.os.SystemClock.elapsedRealtime()
                    sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("first-audiopcm", 1)))
                    sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("state", 2)))
                    listener.onFirstMedia(peerIp, phoneName)
                }
                is Event.RemoteControl -> {
                    val key = when (event.command) {
                        RemoteCommand.PLAY -> "key-resume"
                        RemoteCommand.PAUSE -> "key-pause"
                        RemoteCommand.PLAY_PAUSE -> error("MiPlay toggle must be resolved before dispatch")
                        RemoteCommand.PREVIOUS -> "key-prev"
                        RemoteCommand.NEXT -> "key-next"
                    }
                    sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.boolean(key)))
                    Log.i(TAG, "MiPlay receiver control sent action=${event.command.path} notifySequence=${outgoingNotifySequence}")
                }
                is Event.MediaEnded -> {
                    if (event.reason == "phone sent WFD TEARDOWN") {
                        endMediaGracefully(event.reason)
                    } else {
                        close(event.reason ?: "MiPlay WFD media leg ended")
                    }
                }
                is Event.ReceiverStop -> endMediaGracefully(event.reason)
            }
        }

        private fun endMediaGracefully(reason: String) {
            // Keep TCP 8899 control socket alive so the phone retains the receiver in its MiPlay list.
            wfd?.teardown(reason)
            wfd = null
            opened = false
            metadataGate.onClosed()
            release(this, reason, removeSession = false)
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("state", 0)))
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), MiPlayNotifications.scalar("state", 3)))
        }

        fun requestStop(reason: String): Boolean =
            !closed.get() && events.offer(Event.ReceiverStop(reason))

        fun requestRemoteControl(command: RemoteCommand): Boolean =
            reverseControlReady && !closed.get() && events.offer(Event.RemoteControl(command))

        fun isReverseControlReady(): Boolean = reverseControlReady && !closed.get()

        fun reverseControlReadyAtMs(): Long = reverseControlReadyAtMs

        private fun ack(command: Int, sequence: Int) = send(MiPlayFrame(command, sequence, byteArrayOf()))
        private fun reply(command: Int, sequence: Int, payload: ByteArray) = send(MiPlayFrame(command, sequence, payload))

        private fun notifyVolume(value: Int) {
            val tag = "volume".toByteArray(Charsets.US_ASCII)
            val payload = ByteArray(1 + tag.size + 5).also {
                it[0] = tag.size.toByte()
                tag.copyInto(it, 1)
                it[1 + tag.size] = 0x07
                MiPlayFrame.putInt(it, 2 + tag.size, value)
            }
            sendNotify(MiPlayFrame(NOTIFY, nextNotifySequence(), payload))
        }

        private fun sendNotify(frame: MiPlayFrame) = send(frame)
        private fun nextNotifySequence() = (++outgoingNotifySequence and 0xffff)

        private fun playbackStatePayload(): ByteArray {
            return MiPlayPlaybackState.encode(active = opened, playing = listener.isPlaying())
        }

        private fun capabilityUpdateAckPayload(): ByteArray {
            val stateChar = if (opened) '2' else '3'
            val body = java.io.ByteArrayOutputStream().apply {
                fun writeStrField(key: String, value: String) {
                    val kb = key.toByteArray(Charsets.US_ASCII)
                    val vb = value.toByteArray(Charsets.UTF_8)
                    write(kb.size)
                    write(kb)
                    write(0x14)
                    write((vb.size ushr 24) and 0xff)
                    write((vb.size ushr 16) and 0xff)
                    write((vb.size ushr 8) and 0xff)
                    write(vb.size and 0xff)
                    write(vb)
                }
                writeStrField("result", "0")
                writeStrField("mDeviceState", stateChar.toString())
            }.toByteArray()
            val label = "ack".toByteArray(Charsets.US_ASCII)
            return ByteArray(1 + label.size + 5 + body.size).also { out ->
                out[0] = label.size.toByte()
                label.copyInto(out, 1)
                out[1 + label.size] = 0x16
                MiPlayFrame.putInt(out, 2 + label.size, body.size)
                body.copyInto(out, 6 + label.size)
            }
        }

        private fun send(frame: MiPlayFrame, encrypt: Boolean = true) {
            var payload = frame.payload
            if (encrypt && safetyPhase == SafetyPhase.SECURE && frame.command !in SAFETY_COMMANDS) {
                payload = outboundSafety?.encrypt(payload) ?: error("MiPlay Safety output cipher is unavailable")
            }
            synchronized(socket) {
                socket.getOutputStream().write(frame.copy(payload = payload).encode())
                socket.getOutputStream().flush()
            }
        }

        private fun parseVolume(bytes: ByteArray): Int? {
            val value = when {
                bytes.size == 4 -> MiPlayFrame.readInt(bytes, 0)
                bytes.size == 5 && bytes[0] == 0.toByte() -> MiPlayFrame.readInt(bytes, 1)
                else -> return null
            }
            return value.takeIf { it in 0..100 }
        }

        private fun scalar(value: Int) = byteArrayOf(0) + byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
        )

        private fun deviceInfo(): ByteArray {
            val fields = MiPlayDeviceInfo.fields(phoneFriendlyDeviceName(), discovery.deviceUuid())
            val body = java.io.ByteArrayOutputStream()
            fields.forEach { (key, value) ->
                val name = key.toByteArray(Charsets.US_ASCII)
                val text = value.toByteArray(Charsets.UTF_8)
                body.write(name.size)
                body.write(name)
                body.write(0x0c)
                body.write((text.size ushr 8) and 0xff)
                body.write(text.size and 0xff)
                body.write(text)
            }
            val data = body.toByteArray()
            return byteArrayOf((data.size ushr 16).toByte(), (data.size ushr 8).toByte(), data.size.toByte()) + data
        }

        private fun phoneFriendlyDeviceName(): String = advertisedName

        private fun parseMediaInfo(bytes: ByteArray): JSONObject? = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) { null }

        private fun JSONObject.keyNames(): String = keys().asSequence()
            .take(MAX_LOGGED_MEDIA_INFO_KEYS)
            .map { it.take(64) }
            .sorted()
            .joinToString(",")

        /** Describe artwork metadata without logging a URL, inline image data, or track content. */
        private fun JSONObject.artworkShape(): String = ARTWORK_KEYS.mapNotNull { key ->
            if (!has(key) || isNull(key)) return@mapNotNull null
            val value = opt(key)
            val shape = when (value) {
                is String -> {
                    val kind = when {
                        value.startsWith("data:image/", ignoreCase = true) -> "data-uri"
                        value.startsWith("https://", ignoreCase = true) -> "https"
                        value.startsWith("http://", ignoreCase = true) -> "http"
                        value.length >= 128 -> "long-string"
                        else -> "text"
                    }
                    "$kind:${value.length}"
                }
                is JSONObject -> "object"
                is org.json.JSONArray -> "array"
                null -> "null"
                else -> value.javaClass.simpleName
            }
            "$key=$shape"
        }.joinToString(",").ifEmpty { "none" }
    }

    private sealed interface Event {
        data object RtspReady : Event
        data object FirstMedia : Event
        data class RemoteControl(val command: RemoteCommand) : Event
        data class MediaEnded(val reason: String?) : Event
        data class ReceiverStop(val reason: String) : Event
    }

    private enum class SafetyPhase { OFF, WAIT_PHONE_AUTH, WAIT_PHONE_ACK, SECURE }

    private companion object {
        const val TAG = "MiConnect"
        const val CONTROL_POLL_MS = 500
        const val PRE_AUTH_TIMEOUT_MS = 15_000L
        const val SESSION_IDLE_TIMEOUT_MS = 180_000L
        const val MAX_LOGGED_MEDIA_INFO_KEYS = 32
        val ARTWORK_KEYS = arrayOf("mArt", "mCoverUrl", "artwork", "artworkUrl", "coverUrl", "albumArtUrl")
        const val OPEN = 0x0000
        const val CLOSE = 0x0002
        const val PAUSE = 0x0004
        const val PAUSE_ACK = 0x0005
        const val RESUME = 0x0006
        const val RESUME_ACK = 0x0007
        const val SET_VOLUME = 0x000c
        const val SET_VOLUME_ACK = 0x000d
        const val GET_VOLUME = 0x000e
        const val GET_VOLUME_ACK = 0x000f
        const val GET_POSITION = 0x0010
        const val GET_POSITION_ACK = 0x0011
        const val SET_MEDIA_INFO = 0x0012
        const val SET_MEDIA_INFO_ACK = 0x0013
        const val ALONE_MEDIA_PLAYER_SET_MEDIA_INFO = 0x0418
        const val ALONE_MEDIA_PLAYER_SET_MEDIA_INFO_ACK = 0x0419
        const val GET_MEDIA_INFO = 0x0014
        const val GET_MEDIA_INFO_ACK = 0x0015
        const val PAUSE_MEDIA_PLAYER_ACK = 0x0045
        const val RESUME_MEDIA_PLAYER_ACK = 0x0047
        const val PREVIOUS_MEDIA_PLAYER_ACK = 0x004b
        const val NEXT_MEDIA_PLAYER_ACK = 0x004d
        const val HEARTBEAT = 0x001a
        const val HEARTBEAT_ACK = 0x001b
        const val GET_STATE = 0x001c
        const val GET_STATE_ACK = 0x001d
        const val SET_MEDIA_STATE = 0x005e
        const val SET_MEDIA_STATE_ACK = 0x005f
        const val ALONE_MEDIA_PLAYER_GET_STATE = 0x0410
        const val ALONE_MEDIA_PLAYER_GET_STATE_ACK = 0x0411
        const val ALONE_MEDIA_PLAYER_SET_STATE = 0x0414
        const val ALONE_MEDIA_PLAYER_SET_STATE_ACK = 0x0415
        const val GET_DEVICE_INFO = 0x001e
        const val GET_DEVICE_INFO_ACK = 0x001f
        const val NOTIFY = 0x0022
        const val LEGACY_CHALLENGE = 0x0028
        const val LEGACY_CHALLENGE_ACK = 0x0029
        const val ADD_MIRROR = 0x002e
        const val ADD_MIRROR_ACK = 0x002f
        const val GET_MIRROR_MODE = 0x0034
        const val GET_MIRROR_MODE_ACK = 0x0035
        const val SOURCE_VERSION = 0x0036
        const val SOURCE_VERSION_ACK = 0x0037
        const val SET_PLAY_SOURCE = 0x0040
        const val SET_PLAY_SOURCE_ACK = 0x0041
        const val SET_POSITION = 0x0056
        const val SET_LOCAL_DEVICE_INFO = 0x0058
        const val SET_LOCAL_DEVICE_INFO_ACK = 0x0059
        const val SOURCE_CAPABILITY_UPDATE = 0x0416
        const val SOURCE_CAPABILITY_UPDATE_ACK = 0x0417
        const val SAFETY_INFO = 0x1400
        const val SAFETY_INFO_ACK = 0x1401
        const val SAFETY_AUTH = 0x1402
        const val SAFETY_AUTH_ACK = 0x1403
        const val SOURCE_VERSION_TEXT = "2.1.5091615"
        val SAFETY_COMMANDS = setOf(SAFETY_INFO, SAFETY_INFO_ACK, SAFETY_AUTH, SAFETY_AUTH_ACK)

        fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
        fun JSONObject.optStringOrNull(key: String): String? = optString(key).takeIf { it.isNotBlank() && it != "null" }
    }
}

internal object MiPlayDeviceInfo {
    fun fields(name: String, deviceId: String): LinkedHashMap<String, String> = linkedMapOf(
        "name" to name,
        "model" to "com.weenas.miconnect",
        // 16 = ScreenSound (2 = TV triggers an unsupported TV remote entry in Xiaomi Control Center).
        "deviceType" to "16",
        "deviceId" to deviceId,
        "support" to "audio",
        "mirrorMode" to "2",
        "canAlonePlayCtrl" to "1",
        "alonePlayCapacity" to "1",
        "canHeadsetCtrl" to "0",
        "canRevCtrl" to "1",
        "needAblum" to "1",
        "needLrc" to "1",
        "needPos" to "1",
        "videoFlowCapacity" to "0"
    )
}
