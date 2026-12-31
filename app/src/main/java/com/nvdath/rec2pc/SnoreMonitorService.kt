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
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean

class SnoreMonitorService : Service() {

    companion object {
        const val CHANNEL_ID = "rec2pc_channel"
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_TEST_NOW = "ACTION_TEST_NOW"
        val isRunning = AtomicBoolean(false)
        var lastStatus: String = "หยุดทำงาน"
    }

    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Rec2PC::AudioWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isRunning.set(false)
                lastStatus = "หยุดทำงาน"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_NOW -> {
                startForegroundServiceNotification("กำลังทดสอบอัดเสียง 15 วินาที...")
                Thread {
                    val cfg = ConfigLoader.load(this)
                    recordAndUpload(cfg)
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
        lastStatus = text
        val manager = getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Rec2PC ตรวจจับเสียงกรน")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        manager.notify(1, notification)
    }

    private fun startMonitoringLoop() {
        workerThread = Thread {
            while (isRunning.get()) {
                val cfg = ConfigLoader.load(this)
                if (isWithinActiveHours(cfg.startHour, cfg.endHour)) {
                    recordAndUpload(cfg)
                    sleepInterruptible(cfg.intervalSeconds * 1000L)
                } else {
                    updateNotification("พักการทำงาน (รอถึง ${cfg.startHour}:00 น.)")
                    sleepInterruptible(60_000L) // เช็กเวลาใหม่ทุก 1 นาที
                }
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
    private fun recordAndUpload(cfg: AppConfig) {
        wakeLock?.acquire((cfg.recordSeconds + 10) * 1000L)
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

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                updateNotification("เปิดไมโครโฟนไม่สำเร็จ")
                return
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
            recorder.release()

            val pcmData = pcmStream.toByteArray()
            val wavData = addWavHeader(pcmData, sampleRate, 1, 16)

            updateNotification("กำลังส่งเสียงไปที่ ${cfg.pcIp}...")
            val result = uploadWavToPc(cfg, wavData)
            updateNotification(result)
        } catch (e: Exception) {
            updateNotification("ผิดพลาด: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private fun uploadWavToPc(cfg: AppConfig, wavBytes: ByteArray): String {
        return try {
            val host = if (cfg.pcIp.contains(":") && !cfg.pcIp.startsWith("[")) {
                "[${cfg.pcIp}]"
            } else {
                cfg.pcIp
            }
            val url = URL("http://$host:${cfg.pcPort}/upload")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "audio/wav")
                setRequestProperty("X-Secret-Key", cfg.secretKey)
            }
            DataOutputStream(conn.outputStream).use { it.write(wavBytes) }
            val code = conn.responseCode
            conn.disconnect()
            if (code == 200) {
                "ส่งสำเร็จ รอรอบถัดไป"
            } else {
                "ไม่สำเร็จ: HTTP $code"
            }
        } catch (e: Exception) {
            "ส่งไม่สำเร็จ: ${e.javaClass.simpleName} - ${e.message}"
        }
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

    private fun sleepInterruptible(millis: Long) {
        val end = System.currentTimeMillis() + millis
        while (isRunning.get() && System.currentTimeMillis() < end) {
            Thread.sleep(minOf(1000L, end - System.currentTimeMillis()))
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
