package com.naya.hod

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// docs/FEATURES.md: 폰 찾기·연결, 재생
@SuppressLint("MissingPermission")
class AudioService : Service() {

    companion object {
        const val ACTION_START = "com.naya.hod.START"
        const val ACTION_STOP = "com.naya.hod.STOP"
        const val EXTRA_ID = "id"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val AUTH_TIMEOUT_MS = 10_000L
        private const val COLLECT_MS = 1000L
        private const val MAX_REJECTIONS = 5
        private const val RETRY_MS = 3000L
        private const val RESCAN_MS = 1000L
        private const val STATS_EVERY_MS = 1000L
        private const val MAX_SEQ_GAP = 1000

        @Volatile var isRunning = false; private set
        @Volatile var status = "정지됨"; private set
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var stats: String? = null; private set
        @Volatile var onStats: ((String?) -> Unit)? = null
        val tap = AudioTap()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val playLock = Any()
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val audioGen = AtomicInteger(0)
    private var playerGen = 0
    @Volatile private var decoder: Codecs.Decoder? = null
    @Volatile private var player: JitterPlayer? = null
    @Volatile private var gatt: BluetoothGatt? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scanning = false
    @Volatile private var targetId: String? = null
    private val candidates = Candidates()
    private val seenDevices = mutableMapOf<String, BluetoothDevice>()
    private var connectingAddr: String? = null
    private var passed = false
    private var leavingRejected = false
    @Volatile private var auth: Auth? = null
    @Volatile private var unsealer: Unsealer? = null

    @Volatile private var mtu = 23
    private val lastSeq = AtomicInteger(-1)
    private val lost = AtomicInteger(0)
    private val unknownCodec = AtomicInteger(0)
    private val unsealFailed = AtomicInteger(0)
    private val bytesThisSecond = AtomicInteger(0)
    private var playing = false
        set(value) {
            if (value != field) if (value) Chime.connected() else Chime.disconnected()
            field = value
        }

    private val bluetooth by lazy { getSystemService(BluetoothManager::class.java).adapter }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> intent.getStringExtra(EXTRA_ID)?.let { start(it) }
            ACTION_STOP -> stopAll()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAll()
        audioExecutor.shutdown()
        super.onDestroy()
    }

    @MainThread
    private fun start(id: String) {
        if (isRunning) {
            if (id != targetId) {
                targetId = id
                candidates.reset()
                handler.removeCallbacks(connectTimeout)
                handler.removeCallbacks(authTimeout)
                stopScan()
                closeGatt()
                connectingAddr = null
                passed = false
                leavingRejected = false
                resetAuth()
                playing = false
                resetAudioAsync()
                setStats(null)
                scan()
            }
            return
        }
        targetId = id
        candidates.reset()
        isRunning = true
        startForegroundCompat(notification("연결 준비 중"))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HearOneDevice:playback")
            .apply { acquire() }
        handler.post(statsTick)
        scan()
    }

    @MainThread
    private fun stopAll() {
        if (!isRunning) return
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        stopScan()
        closeGatt()
        resetAudioAsync()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        resetAuth()
        playing = false
        setStats(null)
        setStatus("정지됨", updateNotification = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @MainThread
    private fun closeGatt() {
        val old = gatt
        gatt = null
        old?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
    }

    private fun resetAudioAsync() {
        val targetGen = audioGen.incrementAndGet()
        if (audioExecutor.isShutdown) return
        audioExecutor.execute {
            synchronized(playLock) {
                if (playerGen < targetGen) {
                    player?.stop()
                    player = null
                    decoder?.close()
                    decoder = null
                    playerGen = targetGen
                }
            }
        }
    }

    // docs/PROTOCOL.md: 찾기
    @MainThread
    private fun scan() {
        if (!isRunning || scanning) return
        val scanner = bluetooth?.bluetoothLeScanner
        if (scanner == null || !bluetooth.isEnabled) {
            setStatus("블루투스가 꺼져 있음. 켜면 자동으로 다시 시도")
            handler.postDelayed({ scan() }, RETRY_MS)
            return
        }
        lastSeq.set(-1)
        lost.set(0)
        unknownCodec.set(0)
        unsealFailed.set(0)
        bytesThisSecond.set(0)
        if (targetId == null) return
        setStatus("${pcLabel()} 찾는 중...")
        candidates.newRound()
        seenDevices.clear()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val started = runCatching {
            scanner.startScan(listOf(filter), settings, scanCallback)
        }.onFailure { err ->
            Log.e("HOD", "BLE 스캔 시작 실패", err)
            if (err is SecurityException) {
                stopWith("블루투스 스캔 권한이 없어요")
            } else {
                setStatus("스캔을 시작할 수 없어요. 다시 시도")
                handler.postDelayed({ scan() }, RETRY_MS)
            }
        }.isSuccess
        if (!started) return
        scanning = true
        handler.postDelayed(pickCandidate, COLLECT_MS)
    }

    @MainThread
    private fun stopScan() {
        handler.removeCallbacks(pickCandidate)
        if (!scanning) return
        scanning = false
        runCatching { bluetooth?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    private val pickCandidate: Runnable = Runnable {
        if (!scanning) return@Runnable
        val device = candidates.pick()?.let { seenDevices[it] }
        if (device == null) {
            handler.postDelayed(pickCandidate, COLLECT_MS)
            return@Runnable
        }
        connectTo(device)
    }

    @MainThread
    private fun connectTo(device: BluetoothDevice) {
        stopScan()
        connectingAddr = device.address
        passed = false
        leavingRejected = false
        setStatus("${pcLabel()} 후보 발견, 연결 중...")
        val created = runCatching {
            device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.onFailure { err ->
            Log.e("HOD", "BLE 연결 시작 실패", err)
            if (err is SecurityException) {
                stopWith("블루투스 연결 권한이 없어요")
            } else {
                candidates.unreachable(device.address)
                setStatus("연결을 시작할 수 없어요. 다시 찾는 중...")
                handler.postDelayed({ scan() }, RESCAN_MS)
            }
        }.getOrNull() ?: return
        gatt = created
        handler.removeCallbacks(connectTimeout)
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    @MainThread
    private fun failConnect(g: BluetoothGatt, reason: String) {
        if (!isRunning || g != gatt) return
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(authTimeout)
        val addr = connectingAddr
        closeGatt()
        resetAuth()
        playing = false
        if (addr != null && !passed) candidates.unreachable(addr)
        setStatus("$reason. 다시 찾는 중...")
        handler.postDelayed({ scan() }, RESCAN_MS)
    }

    @MainThread
    private fun rejectCurrent() {
        if (!isRunning) return
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(authTimeout)
        connectingAddr?.let { candidates.reject(it) }
        resetAuth()
        playing = false
        if (candidates.rejections >= MAX_REJECTIONS) {
            stopWith("${pcLabel()}을(를) 찾지 못했어요. 계속 안 되면 PC의 QR을 다시 찍어 주세요")
            return
        }
        leavingRejected = true
        setStatus("다른 PC였어요. 다시 찾는 중...")
        closeGatt()
        leavingRejected = false
        handler.postDelayed({ scan() }, RESCAN_MS)
    }

    private val scanCallback = object : ScanCallback() {
        @MainThread
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            val addr = result.device.address
            seenDevices[addr] = result.device
            candidates.offer(addr, result.rssi)
            if (addr == candidates.lastGood) connectTo(result.device)
        }

        @MainThread
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            handler.removeCallbacks(pickCandidate)
            setStatus("스캔 실패 (코드 $errorCode). 다시 시도")
            handler.postDelayed({ scan() }, RETRY_MS)
        }
    }

    // docs/PROTOCOL.md: 연결
    private val gattCallback = object : BluetoothGattCallback() {
        @WorkerThread
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g != gatt) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { g.close() }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handler.post { failConnect(g, "연결 실패 (코드 $status)") }
                    return
                }
                handler.post {
                    if (isRunning && g == gatt) setStatus("연결됨, 설정 중...")
                }
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                val ok = runCatching { g.requestMtu(Protocol.MTU_REQUEST) }.getOrDefault(false)
                if (!ok) handler.post { failConnect(g, "MTU 요청 실패") }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runCatching { g.close() }
                resetAuth()
                handler.post {
                    if (g != gatt) return@post
                    gatt = null
                    handler.removeCallbacks(connectTimeout)
                    handler.removeCallbacks(authTimeout)
                    playing = false
                    if (!isRunning) return@post
                    val addr = connectingAddr
                    if (addr != null && !passed && !leavingRejected) candidates.unreachable(addr)
                    if (!leavingRejected) setStatus("끊김, 다시 찾는 중...")
                    leavingRejected = false
                    handler.postDelayed({ scan() }, RESCAN_MS)
                }
            }
        }

        @WorkerThread
        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (g != gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post { failConnect(g, "MTU 설정 실패 (코드 $status)") }
                return
            }
            mtu = newMtu
            val ok = runCatching { g.discoverServices() }.getOrDefault(false)
            if (!ok) handler.post { failConnect(g, "서비스 탐색 시작 실패") }
        }

        @WorkerThread
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g != gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post { failConnect(g, "서비스 탐색 실패 (코드 $status)") }
                return
            }
            val ch = g.getService(Protocol.SERVICE_UUID)?.getCharacteristic(Protocol.AUDIO_CHAR_UUID)
            val desc = ch?.getDescriptor(Protocol.CCCD_UUID)
            if (ch == null || desc == null) {
                handler.post { if (g == gatt) rejectCurrent() }
                return
            }
            val key = targetId?.let { SavedPcs.find(this@AudioService, it) }?.key?.ifEmpty { null }
            if (key == null) {
                handler.post { if (g == gatt) stopWith("이 PC는 QR을 다시 찍어야 해요") }
                return
            }
            auth = Auth(Protocol.hexBytes(key))
            val notifOk = runCatching { g.setCharacteristicNotification(ch, true) }.getOrDefault(false)
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val writeOk = if (!notifOk) {
                false
            } else if (Build.VERSION.SDK_INT >= 33) {
                runCatching { g.writeDescriptor(desc, enable) == BluetoothStatusCodes.SUCCESS }.getOrDefault(false)
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    desc.value = enable
                    g.writeDescriptor(desc)
                }.getOrDefault(false)
            }
            if (!writeOk) handler.post { failConnect(g, "구독 요청 실패") }
        }

        @WorkerThread
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g != gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post { failConnect(g, "구독 실패 (코드 $status)") }
                return
            }
            handler.post {
                if (!isRunning || passed || g != gatt) return@post
                handler.removeCallbacks(connectTimeout)
                setStatus("${pcLabel()} 확인 중...")
                handler.removeCallbacks(authTimeout)
                handler.postDelayed(authTimeout, AUTH_TIMEOUT_MS)
            }
        }

        @WorkerThread
        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray
        ) {
            if (g != gatt) return
            onAudio(g, value)
        }

        @Deprecated("Android 12 이하용")
        @Suppress("DEPRECATION")
        @WorkerThread
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (g != gatt) return
            ch.value?.let { onAudio(g, it) }
        }
    }

    // docs/PROTOCOL.md: 패킷, 잠그기
    @WorkerThread
    private fun onAudio(g: BluetoothGatt, data: ByteArray) {
        if (g != gatt) return
        val raw = Protocol.parse(data) ?: return
        val open = unsealer
        val packet = if (open == null) raw else open.open(raw) ?: run { unsealFailed.incrementAndGet(); return }
        if (packet.codec == Protocol.CONTROL) {
            onControl(g, packet, sealed = open != null)
            return
        }
        if (open == null) return
        val prevSeq = lastSeq.getAndSet(packet.seq)
        if (prevSeq >= 0) {
            val gap = (packet.seq - prevSeq - 1) and 0xFFFF
            if (gap in 1..MAX_SEQ_GAP) lost.addAndGet(gap)
        }
        bytesThisSecond.addAndGet(data.size)
        synchronized(playLock) {
            if (!isRunning || g != gatt) return
            val dec = decoder?.takeIf { it.id == packet.codec && playerGen == audioGen.get() }
                ?: switchCodecLocked(packet.codec)
                ?: return
            player?.push(dec.decode(packet.data, Protocol.HEADER_LEN))
        }
    }

    // docs/PROTOCOL.md: 제어 메시지, 연결 확인
    @WorkerThread
    private fun onControl(g: BluetoothGatt, packet: Protocol.Packet, sealed: Boolean) {
        val cmd = packet.data.getOrNull(Protocol.HEADER_LEN)?.toInt() ?: return
        val body = packet.data.copyOfRange(Protocol.HEADER_LEN + 1, packet.data.size)
        if (sealed) {
            if (cmd == Protocol.CONTROL_STOP) {
                handler.post { if (g == gatt) stopWith("PC에서 공유를 중지했어요") }
            }
            return
        }
        when (cmd) {
            Protocol.CONTROL_CHALLENGE -> answer(g, body)
            Protocol.CONTROL_AUTH_OK -> {
                val a = auth
                val key = a?.takeIf { it.checkPc(body) }?.audioKey()
                if (key == null) {
                    handler.post { if (g == gatt) rejectCurrent() }
                    return
                }
                unsealer = Unsealer(key, packet.seq.toLong())
                handler.post {
                    if (!isRunning || g != gatt) return@post
                    handler.removeCallbacks(connectTimeout)
                    handler.removeCallbacks(authTimeout)
                    passed = true
                    connectingAddr?.let { candidates.accept(it) }
                    playing = true
                    setStatus("${pcLabel()} 연결됨")
                }
            }
            Protocol.CONTROL_AUTH_FAIL -> handler.post { if (g == gatt) rejectCurrent() }
        }
    }

    @WorkerThread
    private fun answer(g: BluetoothGatt, challenge: ByteArray) {
        if (g != gatt) return
        val reply = auth?.reply(challenge) ?: return
        val ch = g.getService(Protocol.SERVICE_UUID)?.getCharacteristic(Protocol.AUDIO_CHAR_UUID) ?: return
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { g.writeCharacteristic(ch, reply, type) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                ch.value = reply
                ch.writeType = type
                g.writeCharacteristic(ch)
            }
        }
    }

    private val connectTimeout = Runnable {
        val g = gatt
        if (g != null) failConnect(g, "연결 시간 초과")
        else if (isRunning) scan()
    }

    private val authTimeout = Runnable { rejectCurrent() }

    private fun resetAuth() {
        handler.removeCallbacks(authTimeout)
        auth = null
        unsealer = null
    }

    @MainThread
    private fun stopWith(message: String) {
        stopAll()
        setStatus(message, updateNotification = false)
    }

    // docs/CODECS.md: 코덱 바꾸는 법
    @WorkerThread
    private fun switchCodecLocked(id: Int): Codecs.Decoder? {
        val gen = audioGen.get()
        if (playerGen != gen) {
            player?.stop()
            player = null
            decoder?.close()
            decoder = null
            playerGen = gen
        }
        val dec = runCatching { Codecs.decoder(id) }.onFailure { Log.e("HOD", "디코더 $id 열기 실패", it) }.getOrNull()
        if (dec == null) {
            unknownCodec.set(id)
            return null
        }
        unknownCodec.set(0)
        if (player == null || dec.sampleRate != decoder?.sampleRate || dec.channels != decoder?.channels) {
            player?.stop()
            player = null
            val started = runCatching { JitterPlayer(dec.sampleRate, dec.channels, tap).also { it.start() } }
                .onFailure { Log.e("HOD", "재생기 시작 실패", it) }
                .getOrNull()
            if (started == null) {
                dec.close()
                return null
            }
            player = started
        }
        decoder?.close()
        decoder = dec
        return dec
    }

    // docs/FEATURES.md: 폰 화면
    private val statsTick = object : Runnable {
        @MainThread
        override fun run() {
            val dec = decoder
            val p = player
            var detail: String? = null
            val unknown = unknownCodec.get()
            val bytes = bytesThisSecond.getAndSet(0)
            if (unknown != 0) {
                setStatus("PC가 보낸 코덱 ${unknown}번을 이 앱이 모름. 앱 업데이트 필요 (docs/CODECS.md)", updateNotification = false)
            } else if (playing && dec != null && p != null) {
                setStatus("${pcLabel()} 재생 중", updateNotification = false)
                val kb = bytes / 1024.0
                detail = "코덱 ${dec.id} ${dec.name} · MTU $mtu · %.1f KB/s\n버퍼 %dms (+재생장치 %dms) · 손실 %d · 끊김 %d회 · 버림 %dms · 풀기 실패 %d".format(
                    kb, p.bufferedMs, p.trackMs, lost.get(), p.underruns, p.droppedMs, unsealFailed.get()
                )
            }
            setStats(detail)
            handler.postDelayed(this, STATS_EVERY_MS)
        }
    }

    private fun pcLabel(): String {
        val id = targetId ?: return "PC"
        return SavedPcs.find(this, id)?.name?.ifBlank { null } ?: "PC $id"
    }

    @MainThread
    private fun setStats(text: String?) {
        if (text == stats) return
        stats = text
        onStats?.invoke(text)
    }

    @MainThread
    private fun setStatus(text: String, updateNotification: Boolean = true) {
        status = text
        onStatus?.invoke(text)
        if (updateNotification && isRunning) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(text.lineSequence().first()))
        }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "재생", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AudioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("HearOneDevice")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "정지", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }
}
