package com.nvdath.rec2pc

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SnoreMonitorService : Service() {

    companion object {
        const val CHANNEL_ID = "rec2pc_channel"
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_TEST_NOW = "ACTION_TEST_NOW"
        val isRunning = AtomicBoolean(false)
        private val generation = AtomicInteger(0)
        private val micLock = Any()
        @Volatile private var recordNow = false
        @Volatile private var stoppedByUser = false
        var lastStatus: String = "หยุดทำงาน"
    }

    private var workerThread: Thread? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14 ขึ้นไปไม่ให้เปิดไมค์จากเบื้องหลัง ถ้าระบบปิดแอปแล้วปลุกกลับมา ให้แจ้งผู้ใช้แทน
        if (intent == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            showAlert("Rec2PC หยุดเฝ้าฟังแล้ว", "ระบบปิดแอป กรุณาเปิดแอปแล้วกดเริ่มใหม่")
            stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(2)
        stoppedByUser = intent?.action == ACTION_STOP
        recordNow = false
        when (intent?.action) {
            ACTION_STOP -> {
                isRunning.set(false)
                generation.incrementAndGet()
                lastStatus = "หยุดทำงาน"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_NOW -> {
                val cfg = ConfigLoader.load(this)
                startForegroundServiceNotification("กำลังทดสอบอัดเสียง ${cfg.recordSeconds} วินาที...")
                Thread {
                    val lock = newWakeLock()
                    lock.acquire(5 * 60_000L)
                    try {
                        recordAndUpload(cfg)
                    } finally {
                        if (lock.isHeld) lock.release()
                    }
                    if (!isRunning.get()) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }.start()
                return START_NOT_STICKY
            }
            else -> {
                if (!isRunning.getAndSet(true)) {
                    startForegroundServiceNotification("เปิดระบบเฝ้าฟังตามเวลาแล้ว")
                    startMonitoringLoop()
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundServiceNotification(text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Rec2PC ตรวจจับเสียงกรน")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun updateNotification(text: String) {
        lastStatus = if (stoppedByUser) "หยุดทำงาน" else text
        // หลังสั่งหยุดแล้ว ไม่โพสต์การแจ้งเตือนกลับขึ้นมาอีก
        if (stoppedByUser) return
        val manager = getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Rec2PC ตรวจจับเสียงกรน")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        manager.notify(1, notification)
    }

    private fun newWakeLock(): PowerManager.WakeLock {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Rec2PC::AudioWakeLock")
            .apply { setReferenceCounted(false) }
    }

    private fun startMonitoringLoop() {
        val myGeneration = generation.incrementAndGet()
        workerThread = Thread {
            val lock = newWakeLock()
            try {
                while (isRunning.get() && generation.get() == myGeneration) {
                    val cfg = ConfigLoader.load(this)
                    if (cfg.loadError) {
                        updateNotification("config.json อ่านไม่ได้ ตรวจรูปแบบไฟล์")
                        sleepInterruptible(60_000L, myGeneration)
                    } else if (isWithinActiveHours(cfg.startHour, cfg.endHour)) {
                        // ต่ออายุทุกรอบ ถือไว้รวมช่วงพักระหว่างรอบด้วย
                        lock.acquire(10 * 60_000L)
                        val sleepMins = recordAndUpload(cfg)
                        if (sleepMins > 0) {
                            updateNotification("ปิดทีวีแล้ว พักระบบ $sleepMins นาที")
                            if (lock.isHeld) lock.release()
                            sleepInterruptible(sleepMins * 60_000L, myGeneration)
                        } else {
                            sleepInterruptible(cfg.intervalSeconds * 1000L, myGeneration)
                        }
                    } else {
                        if (lock.isHeld) lock.release()
                        updateNotification("พักการทำงาน (รอถึง ${cfg.startHour}:00 น.)")
                        sleepInterruptible(60_000L, myGeneration) // เช็กเวลาใหม่ทุก 1 นาที
                    }
                }
            } finally {
                if (lock.isHeld) lock.release()
            }
        }.apply { start() }
    }

    private fun isWithinActiveHours(startHour: Int, endHour: Int): Boolean {
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) {
            currentHour in startHour until endHour
        } else {
            // ข้ามเที่ยงคืน เช่น 20:00 ถึง 06:00
            currentHour >= startHour || currentHour < endHour
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordAndUpload(cfg: AppConfig): Int =
        synchronized(micLock) { recordAndUploadLocked(cfg) }

    @SuppressLint("MissingPermission")
    private fun recordAndUploadLocked(cfg: AppConfig): Int {
        var activeRecorder: AudioRecord? = null
        try {
            updateNotification("กำลังอัดเสียง ${cfg.recordSeconds} วินาที...")
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = maxOf(minBufSize, sampleRate * 2)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            activeRecorder = recorder

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                updateNotification("เปิดไมโครโฟนไม่สำเร็จ")
                return 0
            }

            val pcmStream = ByteArrayOutputStream()
            val readBuffer = ByteArray(bufferSize)
            val totalBytesNeeded = sampleRate * 2 * cfg.recordSeconds

            recorder.startRecording()
            while (pcmStream.size() < totalBytesNeeded) {
                val read = recorder.read(readBuffer, 0, readBuffer.size)
                if (read > 0) {
                    pcmStream.write(readBuffer, 0, read)
                } else break
            }
            recorder.stop()

            val pcmData = pcmStream.toByteArray()
            val wavData = addWavHeader(pcmData, sampleRate, 1, 16)

            updateNotification("กำลังส่งเสียงไปที่ ${cfg.pcIp}...")
            val (msg, sleepMins) = uploadWavToPc(cfg, wavData)
            updateNotification(msg)
            return sleepMins
        } catch (e: Exception) {
            updateNotification("ผิดพลาด: ${e.javaClass.simpleName}: ${e.message}")
            return 0
        } finally {
            activeRecorder?.release()
        }
    }

    private var failCount = 0

    @Volatile
    private var lastHost: String? = null

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sign(cfg: AppConfig, text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(cfg.secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun addAuth(conn: HttpURLConnection, cfg: AppConfig, path: String, body: ByteArray) {
        val time = (System.currentTimeMillis() / 1000).toString()
        val digest = hex(MessageDigest.getInstance("SHA-256").digest(body))
        conn.setRequestProperty("X-Time", time)
        conn.setRequestProperty("X-Auth", sign(cfg, "$path|$time|$digest"))
    }

    // แจ้งแบบเงียบ ไม่ปลุกคนนอน แต่ค้างให้เห็นตอนเช้า
    private fun showAlert(title: String, text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .build()
        getSystemService(NotificationManager::class.java).notify(2, notification)
    }

    private fun pollPc(cfg: AppConfig) {
        val host = lastHost ?: return
        var conn: HttpURLConnection? = null
        try {
            conn = URL("http://$host:${cfg.pcPort}/poll").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            addAuth(conn, cfg, "/poll", ByteArray(0))
            if (conn.responseCode == 200) {
                applyCommands(cfg, conn.inputStream.bufferedReader().use { it.readText() }.lines())
            }
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun discoverPcIps(cfg: AppConfig): List<String> {
        val found = mutableListOf<String>()
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 1500
                socket.broadcast = true
                val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
                val msg = "DISCOVER_REC2PC2:$nonce:${sign(cfg, "D|$nonce")}".toByteArray(Charsets.UTF_8)
                for (target in listOf("ff02::1%wlan0", "255.255.255.255")) {
                    try {
                        socket.send(DatagramPacket(msg, msg.size, InetAddress.getByName(target), cfg.pcPort))
                    } catch (_: Exception) {}
                }
                val reply = DatagramPacket(ByteArray(256), 256)
                socket.receive(reply)
                val text = String(reply.data, 0, reply.length, Charsets.UTF_8).trim()
                val parts = text.split("|")
                if (parts.size == 3 && parts[0] == "REC2PC_HERE" && parts[2] == sign(cfg, "R|$nonce|${parts[1]}")) {
                    val ipv6 = parts[1]
                    if (ipv6.isNotEmpty()) found.add(ipv6)
                    reply.address.hostAddress?.let { found.add(it) }
                }
            }
        } catch (_: Exception) {}
        return found
    }

    private fun uploadWavToPc(cfg: AppConfig, wavBytes: ByteArray): Pair<String, Int> {
        // ลองทีละที่อยู่ เปลี่ยนไปตัวถัดไปเฉพาะเมื่อต่อไม่ติด จะได้ไม่ส่งเสียงซ้ำ
        var error = "ไม่พบที่อยู่คอม"
        for (ip in (discoverPcIps(cfg) + cfg.pcIp).distinct()) {
            var conn: HttpURLConnection? = null
            try {
                val host = if (ip.contains(":") && !ip.startsWith("[")) "[$ip]" else ip
                conn = URL("http://$host:${cfg.pcPort}/upload").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 5000
                conn.readTimeout = 20000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "audio/wav")
                addAuth(conn, cfg, "/upload", wavBytes)
                try {
                    conn.connect()
                } catch (e: Exception) {
                    error = e.javaClass.simpleName
                    continue
                }
                conn.outputStream.use { it.write(wavBytes) }
                val code = conn.responseCode
                if (code != 200) {
                    error = "HTTP $code"
                    break
                }
                val lines = conn.inputStream.bufferedReader().use { it.readText() }.trim().lines()
                failCount = 0
                getSystemService(NotificationManager::class.java).cancel(2)
                lastHost = host
                applyCommands(cfg, lines.drop(1))
                if (lines[0].startsWith("SLEEP:")) {
                    val mins = lines[0].removePrefix("SLEEP:").toIntOrNull() ?: 360
                    return Pair("ปิดทีวีแล้ว พักระบบ $mins นาที", mins)
                }
                return Pair(if (isRunning.get()) "ส่งสำเร็จ รอรอบถัดไป" else "หยุดทำงาน", 0)
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName} - ${e.message}"
                break
            } finally {
                conn?.disconnect()
            }
        }
        failCount++
        if (failCount == 5) showAlert("Rec2PC ส่งไม่ถึงคอม", "พลาดติดกัน 5 รอบ ตรวจคอมและ Wi-Fi")
        return Pair("ส่งไม่สำเร็จ $failCount รอบติด: $error", 0)
    }

    private fun applyCommands(cfg: AppConfig, commands: List<String>) {
        var updated = cfg
        for (command in commands) {
            if (command == "RECORD") {
                recordNow = true
                continue
            }
            if (command == "STOP") {
                stoppedByUser = true
                lastStatus = "หยุดทำงาน"
                isRunning.set(false)
                generation.incrementAndGet()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                continue
            }
            val value = command.substringAfter("=", "").toIntOrNull() ?: continue
            if (command.startsWith("SET:record_seconds=")) {
                updated = updated.copy(recordSeconds = value.coerceIn(5, 60))
            } else if (command.startsWith("SET:interval_seconds=")) {
                updated = updated.copy(intervalSeconds = value.coerceIn(30, 600))
            }
        }
        if (updated != cfg && !cfg.loadError) ConfigLoader.update(this, updated)
    }

    private fun addWavHeader(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val header = ByteArray(44)

        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, totalDataLen)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16)
        writeShortLE(header, 20, 1)
        writeShortLE(header, 22, channels.toShort())
        writeIntLE(header, 24, sampleRate)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, (channels * bitsPerSample / 8).toShort())
        writeShortLE(header, 34, bitsPerSample.toShort())
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, pcm.size)

        return header + pcm
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xff).toByte()
        buf[offset + 1] = ((value shr 8) and 0xff).toByte()
        buf[offset + 2] = ((value shr 16) and 0xff).toByte()
        buf[offset + 3] = ((value shr 24) and 0xff).toByte()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Short) {
        buf[offset] = (value.toInt() and 0xff).toByte()
        buf[offset + 1] = ((value.toInt() shr 8) and 0xff).toByte()
    }

    private fun sleepInterruptible(millis: Long, myGeneration: Int) {
        val end = System.currentTimeMillis() + millis
        var ticks = 0
        while (isRunning.get() && generation.get() == myGeneration && System.currentTimeMillis() < end) {
            Thread.sleep(minOf(1000L, maxOf(0L, end - System.currentTimeMillis())))
            if (++ticks % 30 == 0) pollPc(ConfigLoader.load(this))
            if (recordNow && isRunning.get()) {
                recordNow = false
                recordAndUpload(ConfigLoader.load(this))
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Rec2PC Background Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
