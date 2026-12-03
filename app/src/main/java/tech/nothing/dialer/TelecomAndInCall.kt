package tech.nothing.dialer

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.CombinedVibration
import android.provider.BlockedNumberContract
import android.telephony.TelephonyManager
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallScreeningService
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class CallRecordingItem(
    val id: String,
    val contactName: String,
    val phoneNumber: String,
    val timestamp: String,
    val durationSec: Int,
    val filePath: String,
    val amplitudes: FloatArray,
    val isSilentStealth: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
    val startedAtMs: Long = createdAtMs - durationSec * 1000L
)

object StealthCallRecorder {
    private const val PREFS_NAME = "nothing_stealth_recordings"
    private const val KEY_ITEMS = "real_recording_items_v2"
    private const val SAMPLE_RATE = 16000

    @Volatile
    var isRecording: Boolean = false
    var currentRecordingStartMs: Long = 0L

    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null
    private var aecEffect: android.media.audiofx.AcousticEchoCanceler? = null
    private var agcEffect: android.media.audiofx.AutomaticGainControl? = null
    private var nsEffect: android.media.audiofx.NoiseSuppressor? = null
    @Volatile
    private var latestNormalizedAmplitude: Float = 0.12f

    private var currentFile: File? = null
    private var currentContactName: String = "Unknown"
    private var currentPhoneNumber: String = ""
    private val liveAmplitudes = CopyOnWriteArrayList<Float>()

    private var mediaPlayer: MediaPlayer? = null
    private var playingItemId: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null

    private fun getRecordingsDir(context: Context): File {
        val dir = File(context.filesDir, "stealth_recordings")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @Suppress("MissingPermission")
    fun startSilentRecording(context: Context, contactName: String, phoneNumber: String): Boolean {
        if (isRecording) return true

        val dir = getRecordingsDir(context)
        val fileId = "rec_${System.currentTimeMillis()}"
        val outFile = File(dir, "$fileId.wav")

        currentContactName = contactName.ifBlank { phoneNumber.ifBlank { "Unknown" } }
        currentPhoneNumber = phoneNumber
        currentFile = outFile
        liveAmplitudes.clear()
        latestNormalizedAmplitude = 0.12f

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isBt = am != null && (
            am.isBluetoothScoOn ||
            am.isBluetoothA2dpOn ||
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        )

        // Enable Qualcomm / Nothing OS two-way call recording HAL flags and ensure AudioFlinger does not zero out capture
        try {
            if (am != null) {
                am.isMicrophoneMute = false
                if (isBt && !am.isBluetoothScoOn) {
                    try {
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                    } catch (_: Throwable) {}
                }
                am.setParameters("incall_music_enabled=true;voice_call_recording=true;call_rec_mode=2")
            }
        } catch (_: Throwable) {}

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val bufferSizeInBytes = (minBuf * 4).coerceAtLeast(8192)

        // When Bluetooth is connected, prioritize VOICE_COMMUNICATION / VOICE_CALL for duplex SCO two-way routing.
        // When Bluetooth is connected, prioritize VOICE_COMMUNICATION / VOICE_RECOGNITION for duplex SCO two-way routing.
        // When on Earpiece or Loudspeaker, prioritize VOICE_RECOGNITION and VOICE_COMMUNICATION to bypass SELinux restrictions and capture both sides.
        val sourcesToTry = if (isBt) {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.UNPROCESSED
            )
        } else {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.MIC
            )
        }

        fun openBestAudioRecord(): Pair<AudioRecord?, Pair<ShortArray?, Int>> {
            for (source in sourcesToTry) {
                var ar: AudioRecord? = null
                try {
                    ar = AudioRecord(
                        source,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSizeInBytes
                    )
                    if (ar.state == AudioRecord.STATE_INITIALIZED) {
                        configureRecordAudioEffects(ar.audioSessionId, isBt)
                        ar.startRecording()
                        if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            val probe = ShortArray(256)
                            val readRes = ar.read(probe, 0, probe.size)
                            if (readRes >= 0) {
                                return Pair(ar, Pair(if (readRes > 0) probe else null, readRes))
                            }
                        }
                    }
                    try { ar.stop() } catch (_: Throwable) {}
                    try { ar.release() } catch (_: Throwable) {}
                } catch (_: Throwable) {
                    try { ar?.release() } catch (_: Throwable) {}
                }
                try { aecEffect?.release() } catch (_: Throwable) {}
                aecEffect = null
                try { agcEffect?.release() } catch (_: Throwable) {}
                agcEffect = null
                try { nsEffect?.release() } catch (_: Throwable) {}
                nsEffect = null
            }
            return Pair(null, Pair(null, 0))
        }

        val initialOpen = openBestAudioRecord()
        var activeRecord = initialOpen.first ?: return false
        audioRecord = activeRecord

        isRecording = true
        currentRecordingStartMs = System.currentTimeMillis()

        val probeCopy = initialOpen.second.first
        val probeLen = initialOpen.second.second
        val appCtx = context.applicationContext

        recordThread = Thread({
            var totalDataBytes = 0L
            try {
                FileOutputStream(outFile).use { fos ->
                    writeWavHeader(fos, SAMPLE_RATE, 1, 16)
                    val pcmBuffer = ShortArray(1024)
                    val byteBuffer = ByteArray(pcmBuffer.size * 2)
                    var smoothGain = 2.0f
                    var consecutiveReadErrors = 0

                    if (probeCopy != null && probeLen > 0) {
                        val written = processAndConvertPcmChunk(probeCopy, probeLen, byteBuffer, smoothGain) { newGain ->
                            smoothGain = newGain
                        }
                        fos.write(byteBuffer, 0, written)
                        totalDataBytes += written
                    }

                    while (isRecording) {
                        val readShorts = try {
                            activeRecord.read(pcmBuffer, 0, pcmBuffer.size)
                        } catch (_: Throwable) {
                            -1
                        }
                        if (readShorts > 0) {
                            consecutiveReadErrors = 0
                            val bytesToWrite = processAndConvertPcmChunk(pcmBuffer, readShorts, byteBuffer, smoothGain) { newGain ->
                                smoothGain = newGain
                            }
                            fos.write(byteBuffer, 0, bytesToWrite)
                            totalDataBytes += bytesToWrite
                        } else if (readShorts < 0) {
                            consecutiveReadErrors++
                            if (consecutiveReadErrors > 250) {
                                break
                            }
                            if (consecutiveReadErrors % 40 == 0) {
                                try { activeRecord.startRecording() } catch (_: Throwable) {}
                            }
                            try { Thread.sleep(30L) } catch (_: Throwable) {}
                        }
                    }
                    fos.flush()
                }
            } catch (_: Throwable) {
            } finally {
                patchWavHeaderLengths(outFile, totalDataBytes)
            }
        }, "StealthTwoWayWavRecorder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        return true
    }

    private fun configureRecordAudioEffects(sessionId: Int, isBluetooth: Boolean = false) {
        // CRITICAL FOR RELIABLE TWO-WAY RECORDING (EARPIECE / LOUDSPEAKER / BLUETOOTH + MIC):
        // Disable AcousticEchoCanceler and NoiseSuppressor so Android's DSP does NOT subtract the
        // remote caller's voice coming from the earpiece/speaker/Bluetooth downlink, and enable AutomaticGainControl!
        try { aecEffect?.release() } catch (_: Throwable) {}
        try { agcEffect?.release() } catch (_: Throwable) {}
        try { nsEffect?.release() } catch (_: Throwable) {}
        try {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                aecEffect = android.media.audiofx.AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = false
                }
            }
        } catch (_: Throwable) {}
        try {
            if (android.media.audiofx.AutomaticGainControl.isAvailable()) {
                agcEffect = android.media.audiofx.AutomaticGainControl.create(sessionId)?.apply {
                    enabled = true
                }
            }
        } catch (_: Throwable) {}
        try {
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                nsEffect = android.media.audiofx.NoiseSuppressor.create(sessionId)?.apply {
                    enabled = false
                }
            }
        } catch (_: Throwable) {}
    }

    private inline fun processAndConvertPcmChunk(
        pcmBuffer: ShortArray,
        count: Int,
        outBytes: ByteArray,
        currentGain: Float,
        updateGain: (Float) -> Unit
    ): Int {
        var sumSquares = 0.0
        for (i in 0 until count) {
            val s = pcmBuffer[i].toDouble()
            sumSquares += s * s
        }
        val rms = sqrt(sumSquares / count.coerceAtLeast(1)).toFloat()

        // Two-Way Adaptive Gain Normalizer:
        // When RMS is in the quieter far-end range (15..3800, caller's voice from receiver/speaker/bluetooth),
        // apply a smooth 3.4x–5.6x gain boost with soft saturation so caller voice matches near-end voice.
        val targetGain = when {
            rms in 15f..3800f -> {
                val t = ((3800f - rms) / (3800f - 15f)).coerceIn(0f, 1f)
                3.4f + t * 2.2f // 3.4x to 5.6x
            }
            rms > 3800f -> 1.0f // Near-end loud voice
            else -> 2.5f
        }
        val nextGain = currentGain * 0.70f + targetGain * 0.30f
        updateGain(nextGain)

        var peakAbs = 0
        var byteIdx = 0
        for (i in 0 until count) {
            val rawSample = pcmBuffer[i].toFloat() * nextGain
            // Soft saturation limiter: smoothly compresses loud syllables to avoid digital clipping
            val boosted = when {
                rawSample > 28000f -> (28000f + (rawSample - 28000f) * 0.18f).toInt().coerceAtMost(32760)
                rawSample < -28000f -> (-28000f + (rawSample + 28000f) * 0.18f).toInt().coerceAtLeast(-32760)
                else -> rawSample.toInt()
            }
            val absVal = abs(boosted)
            if (absVal > peakAbs) {
                peakAbs = absVal
            }
            outBytes[byteIdx++] = (boosted and 0xFF).toByte()
            outBytes[byteIdx++] = ((boosted shr 8) and 0xFF).toByte()
        }

        val norm = if (peakAbs > 0) {
            (peakAbs / 18000f).coerceIn(0.08f, 1.0f)
        } else {
            0.12f
        }
        latestNormalizedAmplitude = norm
        return count * 2
    }

    private fun writeWavHeader(fos: FileOutputStream, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteArray(44)
        // "RIFF"
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        // Placeholder file size - 8
        writeIntLE(header, 4, 36)
        // "WAVE"
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        // "fmt "
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16) // PCM chunk size
        writeShortLE(header, 20, 1) // AudioFormat = 1 (PCM)
        writeShortLE(header, 22, channels)
        writeIntLE(header, 24, sampleRate)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, blockAlign)
        writeShortLE(header, 34, bitsPerSample)
        // "data"
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, 0)
        fos.write(header, 0, 44)
    }

    private fun patchWavHeaderLengths(file: File, totalAudioBytes: Long) {
        if (!file.exists() || file.length() < 44L) return
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val dataLen = if (totalAudioBytes > 0L) totalAudioBytes.toInt() else (file.length() - 44L).toInt().coerceAtLeast(0)
                val riffLen = dataLen + 36
                val buf4 = ByteArray(4)
                writeIntLE(buf4, 0, riffLen)
                raf.seek(4L)
                raf.write(buf4)
                writeIntLE(buf4, 0, dataLen)
                raf.seek(40L)
                raf.write(buf4)
            }
        } catch (_: Throwable) {}
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    fun stopSilentRecording(context: Context, saveToRecordingsList: Boolean = true): CallRecordingItem? {
        if (!isRecording) return null
        isRecording = false

        val now = System.currentTimeMillis()
        val startedMs = if (currentRecordingStartMs > 0L) currentRecordingStartMs else (now - 1000L)
        val elapsedSec = max(1, ((now - startedMs) / 1000L).toInt())
        currentRecordingStartMs = 0L

        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.setParameters("incall_music_enabled=false;voice_call_recording=false;call_rec_mode=0")
        } catch (_: Throwable) {}

        try {
            audioRecord?.stop()
        } catch (_: Throwable) {}

        try {
            recordThread?.join(450L)
        } catch (_: Throwable) {}
        recordThread = null

        try {
            aecEffect?.release()
        } catch (_: Throwable) {}
        aecEffect = null
        try {
            agcEffect?.release()
        } catch (_: Throwable) {}
        agcEffect = null
        try {
            nsEffect?.release()
        } catch (_: Throwable) {}
        nsEffect = null

        try {
            audioRecord?.release()
        } catch (_: Throwable) {}
        audioRecord = null

        val finalFile = currentFile
        if (finalFile == null || !finalFile.exists() || finalFile.length() < 64L) {
            return null
        }
        patchWavHeaderLengths(finalFile, (finalFile.length() - 44L).coerceAtLeast(0L))

        val id = UUID.randomUUID().toString()
        val amplitudesArray = if (liveAmplitudes.size >= 8) {
            downsampleAmplitudes(liveAmplitudes, 40)
        } else {
            generateDefaultAmplitudes(40, id.hashCode())
        }

        val sdf = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        val item = CallRecordingItem(
            id = id,
            contactName = currentContactName,
            phoneNumber = currentPhoneNumber,
            timestamp = sdf.format(Date(now)),
            durationSec = elapsedSec,
            filePath = finalFile.absolutePath,
            amplitudes = amplitudesArray,
            isSilentStealth = true,
            createdAtMs = now,
            startedAtMs = startedMs
        )

        if (saveToRecordingsList) {
            val currentList = loadRecordingsInternal(context).toMutableList()
            currentList.add(0, item)
            saveRecordingsInternal(context, currentList)
        }
        return item
    }

    fun pollAmplitude(): Float {
        if (!isRecording) return 0f
        val normalized = latestNormalizedAmplitude.coerceIn(0.08f, 1.0f)
        liveAmplitudes.add(normalized)
        return normalized
    }

    fun getRecordings(context: Context): List<CallRecordingItem> {
        return loadRecordingsInternal(context)
    }

    fun deleteRecording(context: Context, id: String) {
        if (playingItemId == id) {
            stopPlayback()
        }
        val list = loadRecordingsInternal(context).toMutableList()
        val target = list.find { it.id == id }
        if (target != null) {
            try {
                File(target.filePath).delete()
            } catch (_: Exception) {}
            list.removeAll { it.id == id }
            saveRecordingsInternal(context, list)
        }
    }

    fun playRecording(
        context: Context,
        item: CallRecordingItem,
        onProgress: (Float) -> Unit,
        onComplete: () -> Unit
    ) {
        stopPlayback()
        val file = File(item.filePath)
        if (!file.exists()) {
            onComplete()
            return
        }
        playAudioFile(file.absolutePath, item.id, onProgress, onComplete)
    }

    fun playAudioFile(
        filePath: String,
        itemId: String,
        onProgress: (Float) -> Unit,
        onComplete: () -> Unit
    ) {
        stopPlayback()
        val file = File(filePath)
        if (!file.exists()) {
            onComplete()
            return
        }

        try {
            val mp = MediaPlayer()
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.start()
            mediaPlayer = mp
            playingItemId = itemId

            val runnable = object : Runnable {
                override fun run() {
                    val player = mediaPlayer ?: return
                    if (playingItemId != itemId) return
                    try {
                        if (player.isPlaying) {
                            val dur = max(1, player.duration)
                            val pos = player.currentPosition.coerceIn(0, dur)
                            onProgress((pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f))
                            mainHandler.postDelayed(this, 45L)
                        }
                    } catch (_: Exception) {}
                }
            }
            progressRunnable = runnable
            mainHandler.post(runnable)

            mp.setOnCompletionListener {
                onProgress(1f)
                stopPlayback()
                onComplete()
            }
        } catch (_: Exception) {
            stopPlayback()
            onComplete()
        }
    }

    fun seekPlayback(progress: Float) {
        val player = mediaPlayer ?: return
        try {
            val dur = player.duration
            if (dur > 0) {
                val targetMs = (dur * progress.coerceIn(0f, 1f)).toInt()
                player.seekTo(targetMs)
            }
        } catch (_: Exception) {}
    }

    fun stopPlayback() {
        progressRunnable?.let { mainHandler.removeCallbacks(it) }
        progressRunnable = null
        playingItemId = null
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    fun isPlaying(id: String): Boolean {
        return playingItemId == id
    }

    private fun loadRecordingsInternal(context: Context): List<CallRecordingItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains("recording_items_json")) {
            prefs.edit().remove("recording_items_json").apply()
        }
        try {
            val dir = getRecordingsDir(context)
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith("seed_") && f.name.endsWith(".wav")) {
                    f.delete()
                }
            }
        } catch (_: Exception) {}

        val rawJson = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        val list = mutableListOf<CallRecordingItem>()
        try {
            val arr = JSONArray(rawJson)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id", "rec_$i")
                if (id.startsWith("seed_rec_")) continue
                val filePath = obj.optString("filePath", "")
                if (filePath.isBlank() || !File(filePath).exists()) continue
                val ampsJson = obj.optJSONArray("amplitudes")
                val amps = if (ampsJson != null && ampsJson.length() > 0) {
                    FloatArray(ampsJson.length()) { idx -> ampsJson.optDouble(idx, 0.3).toFloat() }
                } else {
                    generateDefaultAmplitudes(40, i)
                }
                val durSec = obj.optInt("durationSec", 1)
                val createdMs = obj.optLong("createdAtMs", System.currentTimeMillis())
                val startedMs = obj.optLong("startedAtMs", createdMs - durSec * 1000L)
                list.add(
                    CallRecordingItem(
                        id = id,
                        contactName = obj.optString("contactName", "Unknown"),
                        phoneNumber = obj.optString("phoneNumber", ""),
                        timestamp = obj.optString("timestamp", "Today"),
                        durationSec = durSec,
                        filePath = filePath,
                        amplitudes = amps,
                        isSilentStealth = obj.optBoolean("isSilentStealth", true),
                        createdAtMs = createdMs,
                        startedAtMs = startedMs
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    private fun saveRecordingsInternal(context: Context, items: List<CallRecordingItem>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("contactName", item.contactName)
            obj.put("phoneNumber", item.phoneNumber)
            obj.put("timestamp", item.timestamp)
            obj.put("durationSec", item.durationSec)
            obj.put("filePath", item.filePath)
            obj.put("isSilentStealth", item.isSilentStealth)
            obj.put("createdAtMs", item.createdAtMs)
            obj.put("startedAtMs", item.startedAtMs)
            val ampsArr = JSONArray()
            for (a in item.amplitudes) {
                ampsArr.put(a.toDouble())
            }
            obj.put("amplitudes", ampsArr)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    private fun downsampleAmplitudes(source: List<Float>, targetCount: Int): FloatArray {
        if (source.isEmpty()) return generateDefaultAmplitudes(targetCount, 1)
        return FloatArray(targetCount) { i ->
            val idx = ((i.toFloat() / targetCount) * source.size).toInt().coerceIn(0, source.size - 1)
            source[idx].coerceIn(0.1f, 1.0f)
        }
    }

    private fun generateDefaultAmplitudes(count: Int, seed: Int): FloatArray {
        return FloatArray(count) { i ->
            val v1 = abs(sin((i + seed) * 0.47)).toFloat()
            val v2 = abs(sin((i * 1.7 + seed) * 0.29)).toFloat()
            (0.16f + 0.78f * v1 * v2).coerceIn(0.15f, 0.96f)
        }
    }
}

object CallStateRepository {
    val allCalls = CopyOnWriteArrayList<Call>()
    var activeTelecomCall: Call? = null
    var secondaryTelecomCall: Call? = null
    var isCallActive: Boolean = false
    var simulatedCallState: Int? = null
    var isAiScreeningMode: Boolean = false
    var isVoicemailRecordingForScreening: Boolean = false
    var hasPlayedVoicemailGreetingForCurrentCall: Boolean = false
    var isVoicemailGreetingPlaying: Boolean = false
    var pendingAutoMergeOnActive: Boolean = false
    var resumeCallAfterVoicemailRef: Call? = null
    var callerName: String = ""
    var callerNumber: String = ""
    var callStartTimeMs: Long = 0L
    var isMuted: Boolean = false
    var isSpeakerOn: Boolean = false
    var currentAudioRoute: Int = CallAudioState.ROUTE_EARPIECE
    var supportedAudioRoutes: Int = CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER
    var bluetoothDeviceName: String = "Bluetooth"
    var isOnHold: Boolean = false
    var isRemotelyHeld: Boolean = false
    var isEssentialKeyHeld: Boolean = false
    var inCallServiceRef: NothingInCallService? = null
    val screeningCallerLines = mutableListOf<String>()
    val listeners = mutableListOf<() -> Unit>()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun isAnyHoldActive(): Boolean = isOnHold || isRemotelyHeld || (activeTelecomCall?.state == Call.STATE_HOLDING)

    fun notifyChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val snapshot = listeners.toList()
            snapshot.forEach { it.invoke() }
        } else {
            mainHandler.post {
                val snapshot = listeners.toList()
                snapshot.forEach { it.invoke() }
            }
        }
    }

    fun getCurrentCallState(): Int {
        if (simulatedCallState != null) return simulatedCallState!!
        return try {
            val call = activeTelecomCall ?: allCalls.firstOrNull {
                val st = it.state
                st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING
            }
            call?.state ?: if (isCallActive) Call.STATE_DIALING else Call.STATE_DISCONNECTED
        } catch (_: Exception) {
            Call.STATE_DISCONNECTED
        }
    }

    fun getActiveAndHeldCalls(): List<Call> {
        return allCalls.filter { call ->
            try {
                val st = call.state
                st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING && call.parent == null
            } catch (_: Throwable) {
                false
            }
        }
    }

    /**
     * Returns the new incoming Call-Waiting call (STATE_RINGING) when at least one other ongoing
     * call (STATE_ACTIVE, STATE_HOLDING, STATE_DIALING, or STATE_CONNECTING) is already present.
     */
    fun getIncomingWaitingCall(): Call? {
        val top = getActiveAndHeldCalls()
        if (top.size < 2) return null
        val hasOngoing = top.any {
            val st = try { it.state } catch (_: Throwable) { Call.STATE_DISCONNECTED }
            st == Call.STATE_ACTIVE || st == Call.STATE_HOLDING || st == Call.STATE_DIALING || st == Call.STATE_CONNECTING
        }
        if (!hasOngoing) return null
        return top.firstOrNull {
            try { it.state == Call.STATE_RINGING } catch (_: Throwable) { false }
        }
    }

    fun hasMultipleTopLevelCalls(): Boolean {
        return getActiveAndHeldCalls().size >= 2
    }

    fun getConferenceCall(): Call? {
        return allCalls.firstOrNull { call ->
            try {
                val st = call.state
                st != Call.STATE_DISCONNECTED && st != Call.STATE_DISCONNECTING &&
                    (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true || call.children.isNotEmpty())
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun isConferenceActive(): Boolean {
        return getConferenceCall() != null
    }

    fun getConferenceParticipants(): List<Call> {
        val conf = getConferenceCall() ?: return emptyList()
        val children = try {
            conf.children.filter { it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING }
        } catch (_: Throwable) {
            emptyList()
        }
        if (children.isNotEmpty()) return children
        return allCalls.filter { call ->
            try {
                call != conf && call.state != Call.STATE_DISCONNECTED && call.state != Call.STATE_DISCONNECTING
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun getCallNumber(call: Call?): String {
        if (call == null) return ""
        return try {
            if (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true || call.children.isNotEmpty()) {
                val count = getConferenceParticipants().size
                if (count > 0) "$count participants" else "Conference"
            } else {
                call.details?.handle?.schemeSpecificPart.orEmpty()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    fun getCallDisplayName(context: Context?, call: Call?): String {
        if (call == null) return "Unknown"
        return try {
            if (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true || call.children.isNotEmpty()) {
                val participants = getConferenceParticipants()
                if (participants.isNotEmpty()) {
                    "Conference (${participants.size})"
                } else {
                    "Conference Call"
                }
            } else {
                val handleNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
                val lookup = if (context != null && handleNumber.isNotBlank()) {
                    resolveContactName(context, handleNumber)
                } else ""
                lookup.takeIf { it.isNotBlank() }
                    ?: call.details?.callerDisplayName?.takeIf { it.isNotBlank() }
                    ?: call.details?.contactDisplayName?.takeIf { it.isNotBlank() }
                    ?: handleNumber.ifBlank { "Unknown" }
            }
        } catch (_: Throwable) {
            "Unknown"
        }
    }

    fun getVoiceTechnologyBadge(context: Context?, call: Call?): String {
        if (call == null) return ""
        try {
            if (call.details?.hasProperty(Call.Details.PROPERTY_VOIP_AUDIO_MODE) == true) {
                return "VoIP"
            }
            val tm = context?.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (tm != null && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                val netType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    try { tm.dataNetworkType } catch (_: Throwable) { tm.networkType }
                } else {
                    @Suppress("DEPRECATION") tm.networkType
                }
                if (netType == TelephonyManager.NETWORK_TYPE_NR) {
                    return "VoNR"
                }
            }
            val ex = call.details?.extras
            if (ex != null) {
                val codec = ex.getString("codec") ?: ex.getString("audio_codec") ?: ""
                if (codec.contains("EVS", ignoreCase = true) || ex.getBoolean("is_vonr", false)) {
                    return "VoNR"
                }
            }
            return "VoLTE"
        } catch (_: Throwable) {
            return "HD"
        }
    }

    fun syncTopLevelCallReferences(context: Context? = null) {
        val topCalls = getActiveAndHeldCalls()
        if (topCalls.isEmpty()) {
            val anyLive = allCalls.firstOrNull {
                try {
                    it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
                } catch (_: Throwable) {
                    false
                }
            }
            activeTelecomCall = anyLive
            secondaryTelecomCall = null
            if (anyLive != null) {
                val resolvedName = getCallDisplayName(context, anyLive)
                val resolvedNumber = getCallNumber(anyLive)
                if (resolvedNumber.isNotBlank()) callerNumber = resolvedNumber
                if (resolvedName.isNotBlank() && resolvedName != "Unknown") callerName = resolvedName
                isOnHold = (anyLive.state == Call.STATE_HOLDING)
            }
            return
        }

        // Priority: Conference Call -> Dialing/Connecting -> Active -> Holding -> Ringing
        // Notice that when an ongoing call is ACTIVE and a 2nd Call-Waiting call is RINGING,
        // activeTelecomCall stays on the ongoing call while secondaryTelecomCall holds the ringing call!
        val confCall = getConferenceCall()
        val preferredPrimary = when {
            confCall != null && topCalls.any { it != confCall && (it.state == Call.STATE_DIALING || it.state == Call.STATE_CONNECTING) } ->
                topCalls.first { it != confCall && (it.state == Call.STATE_DIALING || it.state == Call.STATE_CONNECTING) }
            confCall != null -> confCall
            else -> topCalls.firstOrNull {
                val s = it.state
                s == Call.STATE_DIALING || s == Call.STATE_CONNECTING || s == Call.STATE_ACTIVE
            } ?: topCalls.firstOrNull {
                it.state == Call.STATE_HOLDING
            } ?: topCalls.firstOrNull {
                it.state == Call.STATE_RINGING
            } ?: topCalls.first()
        }

        activeTelecomCall = preferredPrimary
        secondaryTelecomCall = topCalls.firstOrNull { it != preferredPrimary }
        isOnHold = (preferredPrimary.state == Call.STATE_HOLDING)
        val resolvedName = getCallDisplayName(context, preferredPrimary)
        val resolvedNumber = getCallNumber(preferredPrimary)
        if (resolvedNumber.isNotBlank()) callerNumber = resolvedNumber
        if (resolvedName.isNotBlank() && resolvedName != "Unknown") callerName = resolvedName
    }

    fun resolveContactName(context: Context, number: String): String {
        val clean = number.trim()
        if (clean.isEmpty()) return ""
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(clean))
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                    if (idx >= 0) {
                        val found = cursor.getString(idx)
                        if (!found.isNullOrBlank()) return found
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    fun placeRealCall(context: Context, name: String, number: String) {
        val cleanNumber = number.trim()
        if (cleanNumber.isEmpty()) return

        val alreadyInCall = getActiveAndHeldCalls().isNotEmpty()
        if (alreadyInCall) {
            try {
                activeTelecomCall?.let { current ->
                    if (current.state == Call.STATE_ACTIVE) {
                        current.hold()
                    }
                    secondaryTelecomCall = current
                }
            } catch (_: Throwable) {}
        } else {
            isAiScreeningMode = false
            isVoicemailRecordingForScreening = false
            hasPlayedVoicemailGreetingForCurrentCall = false
            isVoicemailGreetingPlaying = false
            pendingAutoMergeOnActive = false
            resumeCallAfterVoicemailRef = null
            screeningCallerLines.clear()
            isMuted = false
            isSpeakerOn = false
            isOnHold = false
            isRemotelyHeld = false
            isEssentialKeyHeld = false
        }

        isCallActive = true
        callStartTimeMs = 0L

        val resolvedName = name.takeIf { it.isNotBlank() && it != cleanNumber }
            ?: resolveContactName(context, cleanNumber)
        callerName = resolvedName.ifBlank { cleanNumber }
        callerNumber = cleanNumber

        // Immediately launch InCallActivity so the caller screen appears without waiting
        try {
            val inCallIntent = Intent(context, InCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra("caller_name", callerName)
                putExtra("caller_number", callerNumber)
            }
            context.startActivity(inCallIntent)
        } catch (_: Throwable) {}

        val uri = Uri.fromParts("tel", cleanNumber, null)
        var placedViaTelecom = false

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            try {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (tm != null) {
                    val extras = Bundle().apply {
                        putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
                        putBoolean(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, false)
                    }
                    try {
                        val prefSim = context.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
                            .getString("sim_selection", "SIM 1")
                        val defaultAccount = tm.getDefaultOutgoingPhoneAccount("tel")
                        val accounts = tm.callCapablePhoneAccounts
                        val targetAccount = when {
                            prefSim == "SIM 2" && !accounts.isNullOrEmpty() && accounts.size > 1 -> accounts[1]
                            prefSim == "SIM 1" && !accounts.isNullOrEmpty() -> accounts[0]
                            defaultAccount != null -> defaultAccount
                            !accounts.isNullOrEmpty() -> accounts[0]
                            else -> null
                        }
                        if (targetAccount != null) {
                            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, targetAccount)
                        }
                    } catch (_: Throwable) {}

                    tm.placeCall(uri, extras)
                    placedViaTelecom = true
                }
            } catch (_: Exception) {
            }
            if (!placedViaTelecom) {
                try {
                    val callIntent = Intent(Intent.ACTION_CALL, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(callIntent)
                    placedViaTelecom = true
                } catch (_: Exception) {
                }
            }
        } else {
            try {
                val dialIntent = Intent(Intent.ACTION_DIAL, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(dialIntent)
            } catch (_: Exception) {}
        }
        notifyChanged()
    }

    fun startOutgoingOrTestCall(
        context: Context,
        name: String,
        number: String,
        startInAiScreen: Boolean = false
    ) {
        placeRealCall(context, name, number)
    }

    fun answerRingingCall(context: Context? = null) {
        val waiting = getIncomingWaitingCall()
        if (waiting != null) {
            answerWaitingCallHoldOngoing(context)
            return
        }
        try {
            val ringing = allCalls.firstOrNull { it.state == Call.STATE_RINGING } ?: activeTelecomCall
            if (ringing != null && ringing.state == Call.STATE_RINGING) {
                ringing.answer(VideoProfile.STATE_AUDIO_ONLY)
            }
        } catch (_: Exception) {}

        if (simulatedCallState == Call.STATE_RINGING) {
            simulatedCallState = Call.STATE_ACTIVE
        }
        isAiScreeningMode = false
        isVoicemailRecordingForScreening = false
        isVoicemailGreetingPlaying = false
        isCallActive = true
        if (callStartTimeMs == 0L) {
            callStartTimeMs = System.currentTimeMillis()
        }
        syncTopLevelCallReferences(context)
        notifyChanged()
    }

    /**
     * Call-Waiting Option 1: Place ongoing call on hold and answer the new incoming call (3GPP CHLD=2).
     */
    fun answerWaitingCallHoldOngoing(context: Context? = null) {
        val waiting = getIncomingWaitingCall() ?: allCalls.firstOrNull { it.state == Call.STATE_RINGING } ?: return
        val ongoingList = getActiveAndHeldCalls().filter { it != waiting && it.state == Call.STATE_ACTIVE }
        for (ongoing in ongoingList) {
            try {
                ongoing.hold()
            } catch (_: Throwable) {}
        }
        try {
            waiting.answer(VideoProfile.STATE_AUDIO_ONLY)
        } catch (_: Throwable) {}
        isAiScreeningMode = false
        isVoicemailRecordingForScreening = false
        isVoicemailGreetingPlaying = false
        activeTelecomCall = waiting
        secondaryTelecomCall = ongoingList.firstOrNull() ?: secondaryTelecomCall
        callerName = getCallDisplayName(context, waiting)
        callerNumber = getCallNumber(waiting)
        isOnHold = false
        HeadsUpCallBannerManager.dismissBanner()
        notifyChanged()
    }

    /**
     * Call-Waiting Option 2: Decline/End ongoing call and answer the new incoming call (3GPP CHLD=1).
     */
    fun answerWaitingCallDeclineOngoing(context: Context? = null) {
        val waiting = getIncomingWaitingCall() ?: allCalls.firstOrNull { it.state == Call.STATE_RINGING } ?: return
        val ongoingList = getActiveAndHeldCalls().filter { it != waiting }
        for (ongoing in ongoingList) {
            try {
                ongoing.disconnect()
            } catch (_: Throwable) {}
        }
        mainHandler.postDelayed({
            try {
                waiting.answer(VideoProfile.STATE_AUDIO_ONLY)
            } catch (_: Throwable) {}
            isAiScreeningMode = false
            isVoicemailRecordingForScreening = false
            isVoicemailGreetingPlaying = false
            activeTelecomCall = waiting
            secondaryTelecomCall = null
            callerName = getCallDisplayName(context, waiting)
            callerNumber = getCallNumber(waiting)
            isOnHold = false
            HeadsUpCallBannerManager.dismissBanner()
            notifyChanged()
        }, 120L)
    }

    /**
     * Call-Waiting Option 3: Answer the new incoming call and automatically merge both into a 3-way
     * IMS/VoLTE Conference Call the instant the 2nd call bearer reaches STATE_ACTIVE (3GPP TS 24.147).
     */
    fun answerWaitingCallAndMergeBoth(context: Context? = null) {
        val waiting = getIncomingWaitingCall() ?: allCalls.firstOrNull { it.state == Call.STATE_RINGING } ?: return
        pendingAutoMergeOnActive = true
        answerWaitingCallHoldOngoing(context)
        if (context != null) {
            Toast.makeText(context, "Answering & merging into conference call...", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Call-Waiting Option 4: Decline ONLY the new incoming call (3GPP CHLD=0 / UDUB) while keeping
     * the ongoing call 100% active and uninterrupted.
     */
    fun declineWaitingCallOnly(context: Context? = null) {
        val waiting = getIncomingWaitingCall() ?: return
        try {
            waiting.reject(false, null)
        } catch (_: Throwable) {
            try {
                waiting.disconnect()
            } catch (_: Throwable) {}
        }
        allCalls.remove(waiting)
        HeadsUpCallBannerManager.dismissBanner()
        syncTopLevelCallReferences(context)
        notifyChanged()
    }

    /**
     * Call-Waiting Option 5: Send ONLY the new incoming call to Live Voicemail!
     * Places the ongoing call briefly on hold, answers the incoming waiting call in Voicemail mode,
     * plays the greeting ("The user is busy. Please record after the beep, or you can hang up."),
     * records the second caller's voicemail, and automatically resumes your first call when done!
     */
    fun sendWaitingCallOnlyToVoicemail(context: Context) {
        val prefs = context.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("voicemail_master_enabled", true).apply()
        val waiting = getIncomingWaitingCall()
        if (waiting == null) {
            startAiVoicemailScreening(context)
            return
        }
        val ongoing = getActiveAndHeldCalls().firstOrNull { it != waiting && it.state == Call.STATE_ACTIVE }
            ?: getActiveAndHeldCalls().firstOrNull { it != waiting }
        resumeCallAfterVoicemailRef = ongoing
        try {
            ongoing?.hold()
        } catch (_: Throwable) {}

        activeTelecomCall = waiting
        secondaryTelecomCall = ongoing
        callerName = getCallDisplayName(context, waiting)
        callerNumber = getCallNumber(waiting)
        hasPlayedVoicemailGreetingForCurrentCall = false

        try {
            waiting.answer(VideoProfile.STATE_AUDIO_ONLY)
        } catch (_: Throwable) {}

        isAiScreeningMode = true
        isVoicemailRecordingForScreening = true
        isVoicemailGreetingPlaying = true
        screeningCallerLines.clear()
        isCallActive = true
        setMutedExplicit(context, false)
        setAudioRouteExplicit(context, CallAudioState.ROUTE_SPEAKER)
        StealthCallRecorder.startSilentRecording(
            context,
            callerName.ifBlank { callerNumber },
            callerNumber
        )
        HeadsUpCallBannerManager.dismissBanner()
        inCallServiceRef?.triggerVoicemailGreetingAndMuteIfNeeded()
        notifyChanged()
    }

    fun startAiVoicemailScreening(context: Context) {
        val prefs = context.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("voicemail_master_enabled", true).apply()
        val waiting = getIncomingWaitingCall()
        if (waiting != null) {
            sendWaitingCallOnlyToVoicemail(context)
            return
        }
        try {
            val call = allCalls.firstOrNull { it.state == Call.STATE_RINGING } ?: activeTelecomCall
            if (call != null && call.state == Call.STATE_RINGING) {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
            }
        } catch (_: Exception) {}

        isAiScreeningMode = true
        isVoicemailRecordingForScreening = true
        isVoicemailGreetingPlaying = true
        hasPlayedVoicemailGreetingForCurrentCall = false
        screeningCallerLines.clear()
        isCallActive = true
        if (callStartTimeMs == 0L) {
            callStartTimeMs = System.currentTimeMillis()
        }
        // Keep microphone UNMUTED and route call to SPEAKER so both uplink greeting and downlink caller voice record cleanly
        setMutedExplicit(context, false)
        setAudioRouteExplicit(context, CallAudioState.ROUTE_SPEAKER)
        StealthCallRecorder.startSilentRecording(
            context,
            callerName.ifBlank { callerNumber },
            callerNumber
        )
        inCallServiceRef?.triggerVoicemailGreetingAndMuteIfNeeded()
        notifyChanged()
    }

    /**
     * Enters the Voicemail Recording phase after the greeting + beep finishes.
     * IMPORTANT: On Android 14/15 AudioFlinger, setting `am.isMicrophoneMute = true` zeros out all
     * `AudioRecord` buffers! Therefore, during Voicemail Recording we set `inCallServiceRef?.applyMute(false)`
     * and `am.isMicrophoneMute = false` while keeping `isMuted = true` for the UI badge and routing to
     * `ROUTE_SPEAKER` so `AudioRecord` captures the caller's voicemail loud and clear!
     */
    fun enterVoicemailRecordingMutedPhase(context: Context?) {
        isVoicemailGreetingPlaying = false
        isMuted = true
        try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMicrophoneMute = false
        } catch (_: Throwable) {}
        inCallServiceRef?.applyMute(false)
        setAudioRouteExplicit(context, CallAudioState.ROUTE_SPEAKER)
        notifyChanged()
    }

    fun setMutedExplicit(context: Context?, muted: Boolean) {
        isMuted = muted
        // If StealthCallRecorder is actively recording a voicemail, do NOT let AudioFlinger zero out AudioRecord
        val allowHardwareMute = muted && !isVoicemailRecordingForScreening && !StealthCallRecorder.isRecording
        inCallServiceRef?.applyMute(allowHardwareMute)
        try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMicrophoneMute = allowHardwareMute
        } catch (_: Exception) {}
        notifyChanged()
    }

    fun toggleMute(context: Context? = null) {
        setMutedExplicit(context, !isMuted)
    }

    fun isBluetoothAvailable(context: Context? = null): Boolean {
        if ((supportedAudioRoutes and CallAudioState.ROUTE_BLUETOOTH) != 0 ||
            currentAudioRoute == CallAudioState.ROUTE_BLUETOOTH
        ) {
            return true
        }
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: emptyArray()
                for (dev in devices) {
                    val t = dev.type
                    if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        t == 26 /* TYPE_BLE_HEADSET */ ||
                        t == 27 /* TYPE_BLE_SPEAKER */ ||
                        t == 30 /* TYPE_BLE_BROADCAST */ ||
                        t == android.media.AudioDeviceInfo.TYPE_HEARING_AID
                    ) {
                        val prod = dev.productName?.toString()?.trim()
                        if (!prod.isNullOrBlank()) {
                            bluetoothDeviceName = prod
                        }
                        return true
                    }
                }
            } catch (_: Throwable) {}
        }
        return false
    }

    fun setAudioRouteExplicit(context: Context? = null, route: Int) {
        currentAudioRoute = route
        isSpeakerOn = (route == CallAudioState.ROUTE_SPEAKER)
        inCallServiceRef?.applyAudioRouteExplicit(route)
        try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                when (route) {
                    CallAudioState.ROUTE_SPEAKER -> {
                        @Suppress("DEPRECATION")
                        am.stopBluetoothSco()
                        @Suppress("DEPRECATION")
                        am.isBluetoothScoOn = false
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = true
                    }
                    CallAudioState.ROUTE_BLUETOOTH -> {
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = false
                        @Suppress("DEPRECATION")
                        am.startBluetoothSco()
                        @Suppress("DEPRECATION")
                        am.isBluetoothScoOn = true
                    }
                    else -> {
                        @Suppress("DEPRECATION")
                        am.stopBluetoothSco()
                        @Suppress("DEPRECATION")
                        am.isBluetoothScoOn = false
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = false
                    }
                }
                if (StealthCallRecorder.isRecording) {
                    try {
                        am.setParameters("incall_music_enabled=true;voice_call_recording=true;call_rec_mode=2")
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Exception) {}
        notifyChanged()
    }

    fun toggleSpeaker(context: Context? = null) {
        val nextRoute = if (isSpeakerOn || currentAudioRoute == CallAudioState.ROUTE_SPEAKER) {
            CallAudioState.ROUTE_EARPIECE
        } else {
            CallAudioState.ROUTE_SPEAKER
        }
        setAudioRouteExplicit(context, nextRoute)
    }

    fun toggleHold(context: Context? = null) {
        isOnHold = !isOnHold
        try {
            val conf = getConferenceCall()
            if (conf != null) {
                if (isOnHold) {
                    conf.hold()
                } else {
                    conf.unhold()
                }
            } else {
                val call = activeTelecomCall
                if (call != null) {
                    if (isOnHold) {
                        call.hold()
                    } else {
                        call.unhold()
                    }
                }
            }
        } catch (_: Exception) {}
        notifyChanged()
    }

    /**
     * Atomic Call Swap (3GPP TS 24.083 CHLD=2):
     * On Android Telecom / RIL, calling `heldCall.unhold()` automatically places the active call on hold.
     * Calling both `unhold()` and `hold()` simultaneously sends two toggle commands that cancel out!
     */
    fun swapCalls(context: Context? = null) {
        val topCalls = getActiveAndHeldCalls()
        if (topCalls.size >= 2) {
            val heldCall = topCalls.firstOrNull { it.state == Call.STATE_HOLDING }
            val activeCall = topCalls.firstOrNull { it.state == Call.STATE_ACTIVE } ?: activeTelecomCall ?: topCalls[0]
            if (heldCall != null) {
                try {
                    heldCall.unhold()
                } catch (_: Throwable) {}
                activeTelecomCall = heldCall
                secondaryTelecomCall = activeCall
                isOnHold = false
                callerName = getCallDisplayName(context, heldCall)
                callerNumber = getCallNumber(heldCall)
                notifyChanged()
                return
            } else {
                val other = topCalls.firstOrNull { it != activeCall }
                if (other != null) {
                    try {
                        if (other.state == Call.STATE_RINGING) {
                            other.answer(VideoProfile.STATE_AUDIO_ONLY)
                        } else {
                            activeCall.hold()
                        }
                    } catch (_: Throwable) {}
                    activeTelecomCall = other
                    secondaryTelecomCall = activeCall
                    callerName = getCallDisplayName(context, other)
                    callerNumber = getCallNumber(other)
                    notifyChanged()
                    return
                }
            }
        }
        val primary = activeTelecomCall
        val secondary = secondaryTelecomCall
        if (primary != null && secondary != null) {
            try {
                if (secondary.state == Call.STATE_HOLDING) {
                    secondary.unhold()
                } else {
                    primary.hold()
                }
            } catch (_: Exception) {}
            activeTelecomCall = secondary
            secondaryTelecomCall = primary
            callerName = getCallDisplayName(context, secondary)
            callerNumber = getCallNumber(secondary)
            notifyChanged()
        }
    }

    /**
     * Single-Direction IMS/VoLTE Conference Merge (3GPP TS 24.147):
     * - If one of the calls is still dialing/connecting/ringing, sets `pendingAutoMergeOnActive = true`
     *   so `NothingInCallService` merges them the instant the 2nd call reaches `STATE_ACTIVE`.
     * - When both calls are connected, invokes `conference()` in ONLY ONE direction (`c1.conference(c2)`).
     */
    fun mergeCalls(context: Context? = null) {
        val topCalls = getActiveAndHeldCalls()
        if (topCalls.size >= 2) {
            val ringing = topCalls.firstOrNull { it.state == Call.STATE_RINGING }
            if (ringing != null) {
                answerWaitingCallAndMergeBoth(context)
                return
            }
            val dialing = topCalls.firstOrNull { it.state == Call.STATE_DIALING || it.state == Call.STATE_CONNECTING }
            if (dialing != null) {
                pendingAutoMergeOnActive = true
                if (context != null) {
                    Toast.makeText(context, "Will merge into conference as soon as call connects...", Toast.LENGTH_SHORT).show()
                }
                notifyChanged()
                return
            }

            pendingAutoMergeOnActive = false
            val confCall = getConferenceCall()
            val c1 = topCalls[0]
            val c2 = topCalls[1]
            try {
                when {
                    confCall != null -> {
                        val other = topCalls.firstOrNull { it != confCall }
                        if (other != null) {
                            confCall.conference(other)
                        }
                    }
                    c1.details?.can(Call.Details.CAPABILITY_MERGE_CONFERENCE) == true || c1.conferenceableCalls.contains(c2) -> c1.conference(c2)
                    c2.details?.can(Call.Details.CAPABILITY_MERGE_CONFERENCE) == true || c2.conferenceableCalls.contains(c1) -> c2.conference(c1)
                    else -> c1.conference(c2)
                }
            } catch (_: Throwable) {}
            notifyChanged()
        }
    }

    fun cutConferenceParticipant(participantCall: Call) {
        try {
            participantCall.disconnect()
        } catch (_: Throwable) {}
        notifyChanged()
    }

    fun finalizeActiveVoicemailRecordingOnly(context: Context, disconnectedCall: Call? = null) {
        if (!isVoicemailRecordingForScreening) return
        val rec = if (StealthCallRecorder.isRecording) {
            StealthCallRecorder.stopSilentRecording(context, saveToRecordingsList = false)
        } else {
            null
        }
        val vmName = if (disconnectedCall != null) {
            getCallDisplayName(context, disconnectedCall)
        } else {
            callerName.ifBlank { callerNumber.ifBlank { "Unknown" } }
        }
        val vmNumber = if (disconnectedCall != null) {
            getCallNumber(disconnectedCall).ifBlank { callerNumber }
        } else {
            callerNumber
        }

        val prefs = context.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
        val langCode = prefs.getString("active_target_language", null)
            ?: prefs.getString("target_language", SupportedLanguage.TELUGU.code)
            ?: SupportedLanguage.TELUGU.code
        val lang = SupportedLanguage.fromCode(langCode)
        val translator = LiveCallTranslator(context)
        val now = System.currentTimeMillis()
        val startedMs = when {
            rec != null -> rec.startedAtMs
            callStartTimeMs > 0L -> callStartTimeMs
            else -> now - 5000L
        }
        val elapsedSec = rec?.durationSec ?: max(1, ((now - startedMs) / 1000L).toInt())
        val nativeText = screeningCallerLines.joinToString(" ").trim()
            .ifBlank { "Voicemail audio recorded (${elapsedSec}s)" }
        val englishText = if (screeningCallerLines.isNotEmpty()) {
            translator.translateToEnglish(nativeText, lang)
        } else {
            "Voicemail audio message recorded from ${vmName.ifBlank { vmNumber }}."
        }
        translator.shutdown()

        val sdf = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        val vm = VoicemailItem(
            id = "vm_$now",
            callerName = vmName.ifBlank { vmNumber.ifBlank { "Unknown" } },
            callerNumber = vmNumber,
            timestamp = sdf.format(Date(now)),
            durationSec = elapsedSec,
            language = lang,
            nativeTranscript = nativeText,
            englishTranscript = englishText,
            audioFilePath = rec?.filePath,
            waveform = rec?.amplitudes ?: AiCallScreenAndVoicemailManager.generateWaveform((now % 1000L).toInt()),
            createdAtMs = now,
            startedAtMs = startedMs
        )
        AiCallScreenAndVoicemailManager.addVoicemail(context, vm)

        isVoicemailRecordingForScreening = false
        isVoicemailGreetingPlaying = false
        isAiScreeningMode = false
        hasPlayedVoicemailGreetingForCurrentCall = false
        screeningCallerLines.clear()
        setMutedExplicit(context, false)

        // If we had placed an ongoing call on hold to record a 2nd incoming call's voicemail, unhold it now!
        val resumeCall = resumeCallAfterVoicemailRef
        resumeCallAfterVoicemailRef = null
        if (resumeCall != null && resumeCall.state == Call.STATE_HOLDING) {
            try {
                resumeCall.unhold()
            } catch (_: Throwable) {}
        }
        syncTopLevelCallReferences(context)
        notifyChanged()
    }

    fun endCall(context: Context? = null) {
        if (context != null) {
            if (isVoicemailRecordingForScreening) {
                finalizeActiveVoicemailRecordingOnly(context, activeTelecomCall)
            } else if (StealthCallRecorder.isRecording) {
                StealthCallRecorder.stopSilentRecording(context, saveToRecordingsList = true)
            }
        }
        isVoicemailRecordingForScreening = false
        isVoicemailGreetingPlaying = false
        pendingAutoMergeOnActive = false
        resumeCallAfterVoicemailRef = null
        screeningCallerLines.clear()

        try {
            val call = activeTelecomCall
            if (call != null) {
                if (call.state == Call.STATE_RINGING) {
                    call.reject(false, null)
                } else {
                    call.disconnect()
                }
            }
        } catch (_: Exception) {}
        try {
            secondaryTelecomCall?.disconnect()
        } catch (_: Exception) {}
        for (c in allCalls) {
            try {
                if (c.state == Call.STATE_RINGING) {
                    c.reject(false, null)
                } else if (c.state != Call.STATE_DISCONNECTED && c.state != Call.STATE_DISCONNECTING) {
                    c.disconnect()
                }
            } catch (_: Throwable) {}
        }
        allCalls.clear()

        simulatedCallState = null
        activeTelecomCall = null
        secondaryTelecomCall = null
        isCallActive = false
        isAiScreeningMode = false
        hasPlayedVoicemailGreetingForCurrentCall = false
        isEssentialKeyHeld = false
        isMuted = false
        isSpeakerOn = false
        currentAudioRoute = CallAudioState.ROUTE_EARPIECE
        isOnHold = false
        isRemotelyHeld = false
        callStartTimeMs = 0L
        StatusBarCallChipManager.hideChip()
        if (context != null) {
            HeadsUpCallBannerManager.dismissBanner()
            InCallNotificationManager.cancelNotification(context)
        }
        val effectiveCtx = context ?: inCallServiceRef
        if (effectiveCtx != null) {
            InCallAudioRoutingManager.onCallEnded(effectiveCtx)
        }
        try {
            inCallServiceRef?.stopForegroundSafe()
        } catch (_: Throwable) {}
        notifyChanged()
    }
}

object InCallVibratorManager {
    @Volatile
    private var isVibrating = false
    private var vibratorRef: Vibrator? = null

    fun startRingingVibration(context: Context) {
        if (isVibrating) return
        isVibrating = true
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator ?: (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            vibratorRef = vibrator

            // Iconic Nothing OS Dot-Matrix Rhythmic Haptic Pulse:
            // Two crisp haptic taps, followed by a double heartbeat pulse, repeated with silence interval:
            // Timings (ms): [0 (delay), 75 (tap 1), 60 (gap), 75 (tap 2), 160 (pause), 120 (pulse 1), 70 (gap), 140 (pulse 2), 800 (rest)]
            // Amplitudes (0-255): [0, 200, 0, 240, 0, 255, 0, 220, 0]
            val timings = longArrayOf(0, 75, 60, 75, 160, 120, 70, 140, 800)
            val amplitudes = intArrayOf(0, 200, 0, 240, 0, 255, 0, 220, 0)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(timings, amplitudes, 0)
                try {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } catch (_: Throwable) {
                    try { vibrator.vibrate(effect) } catch (_: Throwable) {}
                }
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, 0)
            }
        } catch (_: Throwable) {}
    }

    fun stopRingingVibration(context: Context? = null) {
        isVibrating = false
        try {
            vibratorRef?.cancel()
            vibratorRef = null
        } catch (_: Throwable) {}
        if (context != null) {
            try {
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.cancel()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator?.cancel()
                }
            } catch (_: Throwable) {}
        }
    }
}

object InCallAudioRoutingManager {
    private var primaryMediaPlayer: MediaPlayer? = null
    private var speakerMediaPlayer: MediaPlayer? = null
    private var earpieceMediaPlayer: MediaPlayer? = null
    private var btMediaPlayer: MediaPlayer? = null
    private var currentRingtone: android.media.Ringtone? = null
    @Volatile
    private var isRinging = false
    @Volatile
    var isSilencedForCurrentCall: Boolean = false

    private fun createLoopingPlayer(
        context: Context,
        oggFile: java.io.File?,
        ringUri: android.net.Uri?,
        targetDevice: AudioDeviceInfo? = null,
        usage: Int = AudioAttributes.USAGE_NOTIFICATION_RINGTONE
    ): MediaPlayer? {
        val hasOgg = oggFile != null && oggFile.exists() && oggFile.canRead()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setLegacyStreamType(if (usage == AudioAttributes.USAGE_ALARM) AudioManager.STREAM_ALARM else AudioManager.STREAM_RING)
                        .build()
                )
                if (targetDevice != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        setPreferredDevice(targetDevice)
                    } catch (_: Throwable) {}
                }
                var srcLoaded = false
                if (hasOgg) {
                    try {
                        setDataSource(oggFile!!.absolutePath)
                        srcLoaded = true
                    } catch (_: Throwable) {}
                }
                if (!srcLoaded && ringUri != null) {
                    try {
                        setDataSource(context, ringUri)
                        srcLoaded = true
                    } catch (_: Throwable) {}
                }
                if (srcLoaded) {
                    isLooping = true
                    setVolume(1.0f, 1.0f)
                    prepare()
                    start()
                } else {
                    release()
                    return null
                }
            }
            return mp
        } catch (_: Throwable) {
            return null
        }
    }

    private fun stopPlayer(player: MediaPlayer?) {
        try {
            player?.stop()
            player?.release()
        } catch (_: Throwable) {}
    }

    fun onCallRinging(context: Context) {
        isSilencedForCurrentCall = false
        if (isRinging) return
        isRinging = true
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

            if (ringerMode == AudioManager.RINGER_MODE_SILENT) {
                // In silent mode: neither vibration nor audio sound should play
                return
            }

            if (ringerMode == AudioManager.RINGER_MODE_VIBRATE) {
                // In vibrate mode: start vibration only, no audio sound
                InCallVibratorManager.startRingingVibration(context)
                return
            }

            if (am != null) {
                // Clear any communication device so ringtone stream routes 100% unimpeded
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        am.clearCommunicationDevice()
                    } catch (_: Throwable) {}
                }
                am.mode = AudioManager.MODE_RINGTONE
                am.setParameters("incall_music_enabled=false;voice_call_recording=false;voice_translation_rx=false;call_rec_mode=0")

                // Ensure ring volume is audible in normal mode
                val maxRingVol = am.getStreamMaxVolume(AudioManager.STREAM_RING)
                val curRingVol = am.getStreamVolume(AudioManager.STREAM_RING)
                if (curRingVol == 0) {
                    am.setStreamVolume(AudioManager.STREAM_RING, (maxRingVol * 0.5f).toInt().coerceAtLeast(1), 0)
                }

                // Activate speakerphone for ringing
                try {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = true
                } catch (_: Throwable) {}
            }

            // Start cool rhythmic Nothing OS vibration
            InCallVibratorManager.startRingingVibration(context)

            val oggFile = java.io.File("/product/media/audio/ringtones/01_crossing.ogg")
            val defaultRingtoneUri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

            val outputDevices = if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            } else {
                emptyArray()
            }

            val builtinSpeaker = outputDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val builtinEarpiece = outputDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            val btOrHeadset = outputDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_HEARING_AID ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                ))
            }

            // 1. Physical Loudspeaker: RINGS with USAGE_NOTIFICATION_RINGTONE (never USAGE_ALARM which overrides silent/DND)
            stopPlayer(speakerMediaPlayer)
            speakerMediaPlayer = createLoopingPlayer(context, oggFile, defaultRingtoneUri, builtinSpeaker, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)

            // 2. Physical Earpiece - RINGS
            stopPlayer(earpieceMediaPlayer)
            earpieceMediaPlayer = createLoopingPlayer(context, oggFile, defaultRingtoneUri, builtinEarpiece, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)

            // 3. Bluetooth / Wired Headset - RINGS simultaneously when connected (mixes into earphones/music)
            if (btOrHeadset != null) {
                stopPlayer(btMediaPlayer)
                btMediaPlayer = createLoopingPlayer(context, oggFile, defaultRingtoneUri, btOrHeadset, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            }

            // 4. Primary system STREAM_RING player (universal fallback)
            stopPlayer(primaryMediaPlayer)
            primaryMediaPlayer = createLoopingPlayer(context, oggFile, defaultRingtoneUri, null, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)

            // 5. Ultimate fallback if MediaPlayer completely fails: Ringtone instance
            if (primaryMediaPlayer == null && speakerMediaPlayer == null && defaultRingtoneUri != null) {
                try {
                    currentRingtone?.stop()
                    val r = RingtoneManager.getRingtone(context, defaultRingtoneUri)
                    if (r != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            r.isLooping = true
                        }
                        r.audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .setLegacyStreamType(AudioManager.STREAM_RING)
                            .build()
                        r.play()
                        currentRingtone = r
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    fun silenceRingerForCurrentCall(context: Context) {
        isSilencedForCurrentCall = true
        InCallVibratorManager.stopRingingVibration(context)
        stopRinging()
        try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.silenceRinger()
        } catch (_: Throwable) {}
    }

    fun stopRinging() {
        isRinging = false
        InCallVibratorManager.stopRingingVibration()
        stopPlayer(speakerMediaPlayer)
        speakerMediaPlayer = null
        stopPlayer(earpieceMediaPlayer)
        earpieceMediaPlayer = null
        stopPlayer(btMediaPlayer)
        btMediaPlayer = null
        stopPlayer(primaryMediaPlayer)
        primaryMediaPlayer = null
        try {
            currentRingtone?.stop()
            currentRingtone = null
        } catch (_: Throwable) {}
    }

    fun onCallConnectedOrDialing(context: Context, isSpeaker: Boolean = false) {
        isSilencedForCurrentCall = false
        stopRinging()
        InCallVibratorManager.stopRingingVibration(context)
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                am.mode = AudioManager.MODE_IN_CALL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val targetType = if (isSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        val dev = am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                        if (dev != null) {
                            am.setCommunicationDevice(dev)
                        }
                    } catch (_: Throwable) {}
                }
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = isSpeaker
            }
        } catch (_: Throwable) {}
    }

    fun onCallEnded(context: Context) {
        isSilencedForCurrentCall = false
        stopRinging()
        InCallVibratorManager.stopRingingVibration(context)
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
                am.isMicrophoneMute = false
                // Return phone to NORMAL mode so loud speaker works for all media, youtube, sounds!
                am.mode = AudioManager.MODE_NORMAL
                am.setParameters("incall_music_enabled=false;voice_call_recording=false;voice_translation_rx=false;call_rec_mode=0")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        am.clearCommunicationDevice()
                    } catch (_: Throwable) {}
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        am.abandonAudioFocusRequest(
                            android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).build()
                        )
                    } catch (_: Throwable) {}
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(null)
                }
            }
        } catch (_: Throwable) {}
    }
}

object QuickDeclineSmsManager {
    val TEMPLATES: List<String> = listOf(
        "Can't talk now. What's up?",
        "I'll call you right back.",
        "In a meeting. Please text me.",
        "Can I call you later?"
    )

    fun sendSmsAndDecline(
        context: Context,
        rawNumber: String?,
        text: String,
        onComplete: (() -> Unit)? = null
    ) {
        val number = rawNumber?.trim()?.ifBlank { null }
            ?: CallStateRepository.callerNumber.trim().ifBlank { null }
            ?: CallStateRepository.activeTelecomCall?.details?.handle?.schemeSpecificPart?.trim()?.ifBlank { null }
            ?: ""

        if (number.isNotBlank() && text.isNotBlank()) {
            try {
                val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(android.telephony.SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    android.telephony.SmsManager.getDefault()
                }
                smsManager.sendTextMessage(number, null, text, null, null)
                Toast.makeText(context, "Sent: \"$text\"", Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Toast.makeText(context, "Could not send SMS: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        val waiting = CallStateRepository.getIncomingWaitingCall()
        if (waiting != null) {
            CallStateRepository.declineWaitingCallOnly(context)
        } else {
            try {
                val call = CallStateRepository.allCalls.firstOrNull { it.state == Call.STATE_RINGING }
                    ?: CallStateRepository.activeTelecomCall
                if (call != null && call.state == Call.STATE_RINGING) {
                    call.reject(false, null)
                }
            } catch (_: Throwable) {}
            CallStateRepository.endCall(context)
        }
        onComplete?.invoke()
    }
}

object HeadsUpCallBannerManager {
    private var bannerView: View? = null
    private var declineOverlayView: View? = null
    private var windowManagerRef: WindowManager? = null

    fun isBannerShowing(): Boolean = bannerView != null

    fun dismissQuickDeclineOverlay() {
        val view = declineOverlayView ?: return
        val wm = windowManagerRef
        declineOverlayView = null
        if (wm != null) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {}
        }
    }

    fun showQuickDeclineOverlay(context: Context, callerNumber: String) {
        dismissQuickDeclineOverlay()
        try {
            val a11y = NothingCallCaptureAccessibilityService.instance
            val targetContext = a11y ?: context
            val appCtx = targetContext.applicationContext
            val wm = (if (a11y != null) {
                a11y.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            } else {
                context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }) ?: (appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return
            val density = appCtx.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            val outer = FrameLayout(appCtx).apply {
                setBackgroundColor(0x99000000.toInt())
                setOnClickListener {
                    dismissQuickDeclineOverlay()
                }
            }

            val card = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(0xFF141418.toInt())
                    setStroke(dp(1), 0xFF2E2E36.toInt())
                }
                elevation = dp(16).toFloat()
                setPadding(dp(20), dp(18), dp(20), dp(18))
                setOnClickListener { /* prevent dismiss on card click */ }
                layoutParams = FrameLayout.LayoutParams(
                    dp(330),
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            }

            val titleTv = TextView(appCtx).apply {
                text = "Send Message & Decline"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = NothingTypefaces.getNdot55(appCtx)
            }
            card.addView(titleTv)

            val subTv = TextView(appCtx).apply {
                text = "Decline call and reply via SMS"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, dp(14))
            }
            card.addView(subTv)

            for (tmpl in QuickDeclineSmsManager.TEMPLATES) {
                val btn = TextView(appCtx).apply {
                    text = tmpl
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(0xFF1C1C22.toInt())
                        setStroke(dp(1), 0xFF303038.toInt())
                    }
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        dismissQuickDeclineOverlay()
                        QuickDeclineSmsManager.sendSmsAndDecline(appCtx, callerNumber, tmpl)
                    }
                }
                card.addView(btn)
            }

            val customRow = LinearLayout(appCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }

            val input = EditText(appCtx).apply {
                hint = "Write custom message..."
                setHintTextColor(0xFF707078.toInt())
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(0xFF18181E.toInt())
                    setStroke(dp(1), 0xFF303038.toInt())
                }
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            customRow.addView(input)

            val sendBtn = TextView(appCtx).apply {
                text = "Send"
                setTextColor(0xFF000000.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(NothingColors.NOTHING_RED)
                }
                setPadding(dp(14), dp(9), dp(14), dp(9))
                setOnClickListener {
                    val msg = input.text.toString().trim()
                    if (msg.isNotBlank()) {
                        dismissQuickDeclineOverlay()
                        QuickDeclineSmsManager.sendSmsAndDecline(appCtx, callerNumber, msg)
                    }
                }
            }
            customRow.addView(sendBtn)
            card.addView(customRow)

            val cancelBtn = TextView(appCtx).apply {
                text = "Cancel"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(4))
                setOnClickListener {
                    dismissQuickDeclineOverlay()
                }
            }
            card.addView(cancelBtn)

            outer.addView(card)

            val windowType = if (a11y != null) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            }

            wm.addView(outer, lp)
            declineOverlayView = outer
            windowManagerRef = wm
        } catch (_: Throwable) {}
    }

    fun showIncomingBannerIfAllowed(context: Context): Boolean {
        val a11y = NothingCallCaptureAccessibilityService.instance
        if (a11y == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(context)) {
            return false
        }
        dismissBanner()
        try {
            val targetContext = a11y ?: context
            val appCtx = targetContext.applicationContext
            val wm = (if (a11y != null) {
                a11y.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            } else {
                context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }) ?: (appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return false
            val density = appCtx.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            val callerName = CallStateRepository.callerName.ifBlank {
                CallStateRepository.callerNumber.ifBlank { "Incoming Call" }
            }
            val callerNumber = CallStateRepository.callerNumber.ifBlank { "Mobile" }

            val outer = FrameLayout(appCtx).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }

            val card = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(0xFF141418.toInt())
                    setStroke(dp(1), 0xFF2E2E36.toInt())
                }
                elevation = dp(12).toFloat()
                setPadding(dp(16), dp(14), dp(16), dp(14))
                setOnClickListener {
                    dismissBanner()
                    InCallNotificationManager.openFullScreenInCallUi(appCtx)
                }
            }

            val topRow = LinearLayout(appCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val avatar = DotMatrixAvatarView(appCtx).apply {
                setAvatar(callerName, isMissed = false)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginEnd = dp(12)
                }
            }
            topRow.addView(avatar)

            val textCol = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(
                TextView(appCtx).apply {
                    text = callerName
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    typeface = NothingTypefaces.getSansMedium(appCtx)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            textCol.addView(
                TextView(appCtx).apply {
                    text = "Incoming call · $callerNumber"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            topRow.addView(textCol)
            card.addView(topRow)

            val upperRow = LinearLayout(appCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }

            val msgBtn = TextView(appCtx).apply {
                text = "💬 Message"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(0xFF222228.toInt())
                    setStroke(dp(1), 0xFF383842.toInt())
                }
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    dismissBanner()
                    showQuickDeclineOverlay(appCtx, callerNumber)
                }
            }
            upperRow.addView(msgBtn)

            val prefs = appCtx.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
            val isVoicemailEnabled = prefs.getBoolean("voicemail_master_enabled", true)
            if (isVoicemailEnabled) {
                val vmBtn = TextView(appCtx).apply {
                    text = "● Voicemail"
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(14).toFloat()
                        setColor(0xFF222228.toInt())
                        setStroke(dp(1), 0xFF383842.toInt())
                    }
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    setOnClickListener {
                        dismissBanner()
                        CallStateRepository.startAiVoicemailScreening(appCtx)
                        CallStateRepository.inCallServiceRef?.triggerVoicemailGreetingAndMuteIfNeeded()
                        InCallNotificationManager.openFullScreenInCallUi(appCtx)
                    }
                }
                upperRow.addView(vmBtn)
            }
            card.addView(upperRow)

            fun getStatusBarHeight(): Int {
                var res = 0
                val resId = appCtx.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (resId > 0) {
                    res = appCtx.resources.getDimensionPixelSize(resId)
                }
                if (res <= 0) {
                    res = (40 * density).toInt()
                }
                return res
            }

            // Nothing OS 3.0 Zero-Displacement Imprint Interaction in Heads-Up Banner
            val callSlider = NothingImprintCallView(appCtx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(160)
                ).apply {
                    topMargin = dp(6)
                }
                onAnswerListener = {
                    dismissBanner()
                    CallStateRepository.answerRingingCall(appCtx)
                    CallStateRepository.inCallServiceRef?.let { svc ->
                        InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                    }
                    InCallNotificationManager.openFullScreenInCallUi(appCtx)
                }
                onDeclineListener = {
                    dismissBanner()
                    CallStateRepository.endCall(appCtx)
                }
                onQuickMessageListener = {
                    dismissBanner()
                    showQuickDeclineOverlay(appCtx, callerNumber)
                }
            }
            card.addView(callSlider)
            outer.addView(card)

            val windowType = if (a11y != null) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = getStatusBarHeight() + dp(6)
            }

            wm.addView(outer, lp)
            bannerView = outer
            windowManagerRef = wm
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    fun dismissBanner() {
        dismissQuickDeclineOverlay()
        val view = bannerView ?: return
        val wm = windowManagerRef
        bannerView = null
        windowManagerRef = null
        try {
            wm?.removeViewImmediate(view)
        } catch (_: Throwable) {}
    }
}

object StatusBarCallChipManager {
    private var chipView: View? = null
    private var windowManagerRef: WindowManager? = null
    private var currentWindowType: Int = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isTickerRunning = false
    private var repoListenerRegistered = false
    @Volatile
    var isMainActivityVisible: Boolean = false
    @Volatile
    var isInCallActivityVisible: Boolean = false

    private var appContext: Context? = null

    val isAppInForeground: Boolean
        get() = isInCallActivityVisible

    var isActivityVisible: Boolean
        get() = isInCallActivityVisible
        set(value) { isInCallActivityVisible = value }

    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (chipView != null) {
                updateChipContent()
                mainHandler.postDelayed(this, 1000L)
            } else {
                isTickerRunning = false
            }
        }
    }

    fun hasActiveCall(): Boolean {
        val state = CallStateRepository.getCurrentCallState()
        val hasRealCalls = CallStateRepository.getActiveAndHeldCalls().isNotEmpty() ||
            CallStateRepository.activeTelecomCall != null ||
            (CallStateRepository.simulatedCallState != null && CallStateRepository.isCallActive)
        val isCallOngoing = state == Call.STATE_ACTIVE ||
            state == Call.STATE_HOLDING ||
            state == Call.STATE_DIALING ||
            state == Call.STATE_CONNECTING ||
            state == Call.STATE_RINGING
        return hasRealCalls && isCallOngoing
    }

    fun onAccessibilityServiceConnected(service: NothingCallCaptureAccessibilityService) {
        mainHandler.post {
            appContext = service.applicationContext
            if (hasActiveCall() && !isAppInForeground) {
                hideChip()
                updateOrShowChip(service)
            } else {
                hideChip()
            }
        }
    }

    private fun ensureRepoListener(context: Context) {
        appContext = context.applicationContext
        try {
            val enabledServices = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            val myService = "${context.packageName}/${NothingCallCaptureAccessibilityService::class.java.name}"
            if (!enabledServices.contains(myService)) {
                val newServices = if (enabledServices.isBlank()) myService else "$enabledServices:$myService"
                android.provider.Settings.Secure.putString(context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newServices)
                android.provider.Settings.Secure.putInt(context.contentResolver, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
        } catch (_: Throwable) {}
        if (!repoListenerRegistered) {
            repoListenerRegistered = true
            CallStateRepository.listeners.add {
                if (!hasActiveCall() || isAppInForeground) {
                    hideChip()
                } else if (chipView != null) {
                    updateChipContent()
                } else {
                    appContext?.let { updateOrShowChip(it) }
                }
            }
        }
    }

    fun updateOrShowChip(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { updateOrShowChip(context) }
            return
        }
        appContext = context.applicationContext
        ensureRepoListener(context)

        if (!hasActiveCall() || isAppInForeground) {
            hideChip()
            return
        }

        val a11yService = NothingCallCaptureAccessibilityService.instance
        if (chipView != null && a11yService != null && currentWindowType != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            hideChip()
        }

        if (chipView == null) {
            if (NothingCallCaptureAccessibilityService.instance != null || android.provider.Settings.canDrawOverlays(context)) {
                try {
                    createAndAttachChip(context)
                } catch (_: Throwable) {}
            }
        } else {
            updateChipContent()
        }
    }

    private fun createAndAttachChip(context: Context) {
        val a11yService = NothingCallCaptureAccessibilityService.instance
        val targetContext = a11yService ?: context
        val wm = (if (a11yService != null) {
            a11yService.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        } else {
            context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        }) ?: return

        val density = targetContext.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val statusBarHeight = run {
            val res = targetContext.resources
            val resId = res.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) res.getDimensionPixelSize(resId) else dp(54)
        }
        val chipHeight = dp(27)
        val defaultY = maxOf(0, (statusBarHeight - chipHeight) / 2)
        val defaultX = dp(77) // Exactly 181px on Nothing Phone 3a, immediately to the right of the clock (ends at ~160px)

        val chipContainer = LinearLayout(targetContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(3), dp(11), dp(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(0xFF000000.toInt()) // Pitch black OLED opaque background so notification icons underneath are completely hidden
                setStroke(dp(1), 0xFF32323A.toInt())
            }
            elevation = dp(32).toFloat()
        }

        val iconView = ImageView(targetContext).apply {
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                marginEnd = dp(6)
            }
        }
        chipContainer.addView(iconView)

        val textView = TextView(targetContext).apply {
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }
        chipContainer.addView(textView)

        val windowType = if (a11yService != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        currentWindowType = windowType

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = defaultX
            y = defaultY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDrag = false

        chipContainer.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDrag = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (abs(dx) > dp(5) || abs(dy) > dp(5)) {
                        isDrag = true
                    }
                    if (isDrag) {
                        lp.x = (initialX + dx).toInt()
                        lp.y = (initialY + dy).toInt()
                        try {
                            wm.updateViewLayout(chipContainer, lp)
                        } catch (_: Throwable) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDrag) {
                        try {
                            chipContainer.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                        } catch (_: Throwable) {}
                        InCallNotificationManager.openFullScreenInCallUi(context)
                    } else {
                        // Snap back to top status bar if dropped in upper zone
                        if (lp.y < statusBarHeight * 1.6f) {
                            lp.x = defaultX
                            lp.y = defaultY
                            try {
                                wm.updateViewLayout(chipContainer, lp)
                            } catch (_: Throwable) {}
                        }
                    }
                    true
                }
                else -> false
            }
        }

        chipView = chipContainer
        windowManagerRef = wm
        wm.addView(chipContainer, lp)

        updateChipContent()

        if (!isTickerRunning) {
            isTickerRunning = true
            mainHandler.post(tickerRunnable)
        }
    }

    private fun updateChipContent() {
        val root = chipView as? LinearLayout ?: return
        val iconView = root.getChildAt(0) as? ImageView ?: return
        val textView = root.getChildAt(1) as? TextView ?: return

        val state = CallStateRepository.getCurrentCallState()
        val isHold = CallStateRepository.isAnyHoldActive() || state == Call.STATE_HOLDING

        if (isHold) {
            iconView.setImageResource(R.drawable.ic_nothing_status_hold)
            iconView.setColorFilter(NothingColors.ACCENT_YELLOW)
            textView.text = "On Hold"
            textView.setTextColor(NothingColors.ACCENT_YELLOW)
        } else if (state == Call.STATE_RINGING) {
            iconView.setImageResource(R.drawable.ic_nothing_status_call)
            iconView.setColorFilter(NothingColors.CALL_GREEN)
            textView.text = "Incoming"
            textView.setTextColor(NothingColors.CALL_GREEN)
        } else if (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING) {
            iconView.setImageResource(R.drawable.ic_nothing_status_call)
            iconView.setColorFilter(NothingColors.TEXT_PRIMARY)
            textView.text = "Calling..."
            textView.setTextColor(NothingColors.TEXT_PRIMARY)
        } else {
            iconView.setImageResource(R.drawable.ic_nothing_status_call)
            iconView.setColorFilter(NothingColors.CALL_GREEN)
            val startMs = CallStateRepository.callStartTimeMs
            val effectiveStartMs = if (startMs > 0L) {
                startMs
            } else {
                val conn = CallStateRepository.activeTelecomCall?.details?.connectTimeMillis ?: 0L
                if (conn > 0L) {
                    CallStateRepository.callStartTimeMs = conn
                    conn
                } else if (state == Call.STATE_ACTIVE) {
                    val now = System.currentTimeMillis()
                    CallStateRepository.callStartTimeMs = now
                    now
                } else 0L
            }
            val sec = if (effectiveStartMs > 0L) max(0L, (System.currentTimeMillis() - effectiveStartMs) / 1000L) else 0L
            textView.text = if (sec >= 3600L) {
                String.format(Locale.US, "%d:%02d:%02d", sec / 3600L, (sec % 3600L) / 60L, sec % 60L)
            } else {
                String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
            }
            textView.setTextColor(NothingColors.TEXT_PRIMARY)
        }
    }

    fun hideChip() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hideChip() }
            return
        }
        mainHandler.removeCallbacks(tickerRunnable)
        isTickerRunning = false
        val view = chipView ?: return
        val wm = windowManagerRef
        chipView = null
        windowManagerRef = null
        currentWindowType = 0
        try {
            wm?.removeViewImmediate(view)
        } catch (_: Throwable) {
            try {
                wm?.removeView(view)
            } catch (_: Throwable) {}
        }
    }
}

object InCallNotificationManager {
    const val CHANNEL_SILENT_INCALL_ID = "nothing_incall_silent_v15"
    const val NOTIFICATION_ID = 7001

    const val ACTION_ANSWER_CALL = "tech.nothing.dialer.ACTION_ANSWER_CALL"
    const val ACTION_DECLINE_CALL = "tech.nothing.dialer.ACTION_DECLINE_CALL"
    const val ACTION_END_CALL = "tech.nothing.dialer.ACTION_END_CALL"
    const val ACTION_AI_SCREEN_CALL = "tech.nothing.dialer.ACTION_AI_SCREEN_CALL"
    const val ACTION_TOGGLE_SPEAKER = "tech.nothing.dialer.ACTION_TOGGLE_SPEAKER"
    const val ACTION_TOGGLE_MUTE = "tech.nothing.dialer.ACTION_TOGGLE_MUTE"

    fun isUserActivelyUsingPhone(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            val isInteractive = pm?.isInteractive ?: true
            val isLocked = km?.isKeyguardLocked ?: false
            isInteractive && !isLocked
        } catch (_: Throwable) {
            false
        }
    }

    fun openFullScreenInCallUi(context: Context) {
        try {
            val intent = Intent(context, InCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra("caller_name", CallStateRepository.callerName)
                putExtra("caller_number", CallStateRepository.callerNumber)
            }
            var sentViaBal = false
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    val pi = android.app.PendingIntent.getActivity(
                        context,
                        200,
                        intent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    val options = android.app.ActivityOptions.makeBasic()
                    try {
                        val setBalMethod = options.javaClass.getMethod("setPendingIntentBackgroundActivityStartMode", Int::class.javaPrimitiveType)
                        setBalMethod.invoke(options, 1 /* MODE_BACKGROUND_ACTIVITY_START_ALLOWED */)
                    } catch (_: Throwable) {}
                    try {
                        val setCreatorBalMethod = options.javaClass.getMethod("setPendingIntentCreatorBackgroundActivityStartMode", Int::class.javaPrimitiveType)
                        setCreatorBalMethod.invoke(options, 1 /* MODE_BACKGROUND_ACTIVITY_START_ALLOWED */)
                    } catch (_: Throwable) {}
                    pi.send(context, 0, null, null, null, null, options.toBundle())
                    sentViaBal = true
                } catch (_: Throwable) {}
            }
            if (!sentViaBal) {
                context.startActivity(intent)
            }
        } catch (_: Throwable) {
            try {
                val fallbackIntent = Intent(context, InCallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                context.startActivity(fallbackIntent)
            } catch (_: Throwable) {}
        }
    }

    private fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            try { nm.deleteNotificationChannel("nothing_incall_channel") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incall_channel_v2") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_dialer_incoming_call_v2") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_dialer_ongoing_call_v2") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incall_silent_v4") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incall_fullscreen_v4") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incall_pinned_v3") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incall_pinned_v5") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_ongoing_call_v8") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_ongoing_call_v11") } catch (_: Throwable) {}
            try { nm.deleteNotificationChannel("nothing_incoming_call_v8") } catch (_: Throwable) {}

            val silentChannel = android.app.NotificationChannel(
                CHANNEL_SILENT_INCALL_ID,
                "Ongoing Calls",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent ongoing call status at top of notification shade"
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(silentChannel)
        }
    }

    private fun buildActionPendingIntent(context: Context, action: String, reqCode: Int): android.app.PendingIntent {
        val intent = Intent(context, InCallNotificationActionReceiver::class.java).apply {
            this.action = action
            setPackage(context.packageName)
        }
        return android.app.PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun showOrUpdateNotification(service: NothingInCallService, suppressSystemHeadsUp: Boolean = true) {
        try {
            ensureChannels(service)
            val call = CallStateRepository.activeTelecomCall
            val isRinging = call?.state == Call.STATE_RINGING && !CallStateRepository.isAiScreeningMode
            val callerName = CallStateRepository.callerName.ifBlank {
                CallStateRepository.callerNumber.ifBlank { "Unknown" }
            }
            val callerNumber = CallStateRepository.callerNumber

            val openUiIntent = Intent(service, InCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("caller_name", callerName)
                putExtra("caller_number", callerNumber)
            }
            val openPi = android.app.PendingIntent.getActivity(
                service,
                100,
                openUiIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val declinePi = buildActionPendingIntent(service, ACTION_DECLINE_CALL, 101)
            val answerPi = buildActionPendingIntent(service, ACTION_ANSWER_CALL, 102)
            val endPi = buildActionPendingIntent(service, ACTION_END_CALL, 103)
            val aiScreenPi = buildActionPendingIntent(service, ACTION_AI_SCREEN_CALL, 104)
            val speakerPi = buildActionPendingIntent(service, ACTION_TOGGLE_SPEAKER, 105)
            val mutePi = buildActionPendingIntent(service, ACTION_TOGGLE_MUTE, 106)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(service, CHANNEL_SILENT_INCALL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(service)
            }

            val contentText = when {
                isRinging -> "Incoming call · ${callerNumber.ifBlank { "Mobile" }}"
                CallStateRepository.isAiScreeningMode -> "Voicemail Recording (Mic Muted)"
                CallStateRepository.isRemotelyHeld -> "Caller placed call on hold"
                CallStateRepository.isOnHold -> "Call on hold"
                else -> {
                    val routeLabel = if (CallStateRepository.isSpeakerOn) "Speaker" else "Earpiece"
                    val muteLabel = if (CallStateRepository.isMuted) " · Muted" else ""
                    "Active call ($routeLabel$muteLabel)"
                }
            }

            val state = call?.state ?: CallStateRepository.getCurrentCallState()
            val isHold = CallStateRepository.isAnyHoldActive() || state == Call.STATE_HOLDING
            val statusIcon = if (isHold) {
                R.drawable.ic_nothing_status_hold
            } else {
                R.drawable.ic_nothing_status_call
            }

            builder.setSmallIcon(statusIcon)
                .setContentTitle(callerName)
                .setContentText(contentText)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(android.app.Notification.CATEGORY_CALL)
                .setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
                .setColor(NothingColors.NOTHING_RED)
                .setPriority(android.app.Notification.PRIORITY_LOW)
                .setSound(null)
                .setVibrate(null)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

            val effectiveStartMs = when {
                CallStateRepository.callStartTimeMs > 0L -> CallStateRepository.callStartTimeMs
                call?.details?.connectTimeMillis != null && call.details.connectTimeMillis > 0L -> {
                    CallStateRepository.callStartTimeMs = call.details.connectTimeMillis
                    call.details.connectTimeMillis
                }
                else -> 0L
            }
            if (!isRinging && !isHold && effectiveStartMs > 0L) {
                builder.setWhen(effectiveStartMs)
                builder.setUsesChronometer(true)
            } else {
                builder.setUsesChronometer(false)
            }

            if (isRinging) {
                // Add clean actions for the notification drawer shade without triggering system heads-up popup!
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", declinePi)
                builder.addAction(android.R.drawable.ic_menu_call, "Answer", answerPi)
                val prefs = service.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
                if (prefs.getBoolean("voicemail_master_enabled", true)) {
                    builder.addAction(
                        android.app.Notification.Action.Builder(
                            android.R.drawable.ic_btn_speak_now,
                            "Voicemail",
                            aiScreenPi
                        ).build()
                    )
                }
            } else {
                // Ongoing call actions in notification shade
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "End Call",
                    endPi
                )
                builder.addAction(
                    android.app.Notification.Action.Builder(
                        android.R.drawable.ic_lock_silent_mode_off,
                        if (CallStateRepository.isSpeakerOn) "Speaker ON" else "Speaker",
                        speakerPi
                    ).build()
                )
                builder.addAction(
                    android.app.Notification.Action.Builder(
                        android.R.drawable.ic_btn_speak_now,
                        if (CallStateRepository.isMuted) "Unmute" else "Mute",
                        mutePi
                    ).build()
                )
            }

            val notification = builder.build().apply {
                flags = flags or android.app.Notification.FLAG_ONGOING_EVENT or android.app.Notification.FLAG_NO_CLEAR
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    service.startForeground(
                        NOTIFICATION_ID,
                        notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                    )
                } else {
                    service.startForeground(NOTIFICATION_ID, notification)
                }
            } catch (_: Throwable) {
                val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.notify(NOTIFICATION_ID, notification)
            }

            // Sync with Floating Status Bar Chip
            StatusBarCallChipManager.updateOrShowChip(service)
        } catch (_: Throwable) {}
    }

    fun cancelNotification(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.cancel(NOTIFICATION_ID)
            StatusBarCallChipManager.hideChip()
        } catch (_: Throwable) {}
    }
}

class InCallNotificationActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            InCallNotificationManager.ACTION_DECLINE_CALL -> {
                HeadsUpCallBannerManager.dismissBanner()
                if (CallStateRepository.getIncomingWaitingCall() != null &&
                    CallStateRepository.getActiveAndHeldCalls().size >= 2
                ) {
                    CallStateRepository.declineWaitingCallOnly(context)
                } else {
                    CallStateRepository.endCall(context)
                }
            }
            InCallNotificationManager.ACTION_END_CALL -> {
                HeadsUpCallBannerManager.dismissBanner()
                CallStateRepository.endCall(context)
            }
            InCallNotificationManager.ACTION_ANSWER_CALL -> {
                HeadsUpCallBannerManager.dismissBanner()
                if (CallStateRepository.getIncomingWaitingCall() != null &&
                    CallStateRepository.getActiveAndHeldCalls().size >= 2
                ) {
                    CallStateRepository.answerWaitingCallHoldOngoing(context)
                } else {
                    CallStateRepository.answerRingingCall(context)
                }
                InCallNotificationManager.openFullScreenInCallUi(context)
                CallStateRepository.inCallServiceRef?.let { svc ->
                    InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                }
            }
            InCallNotificationManager.ACTION_AI_SCREEN_CALL -> {
                HeadsUpCallBannerManager.dismissBanner()
                if (CallStateRepository.getIncomingWaitingCall() != null &&
                    CallStateRepository.getActiveAndHeldCalls().size >= 2
                ) {
                    CallStateRepository.sendWaitingCallOnlyToVoicemail(context)
                } else {
                    CallStateRepository.startAiVoicemailScreening(context)
                }
                CallStateRepository.inCallServiceRef?.let { svc ->
                    svc.triggerVoicemailGreetingAndMuteIfNeeded()
                    InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                }
                InCallNotificationManager.openFullScreenInCallUi(context)
            }
            InCallNotificationManager.ACTION_TOGGLE_SPEAKER -> {
                CallStateRepository.toggleSpeaker(context)
                CallStateRepository.inCallServiceRef?.let { svc ->
                    InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                }
            }
            InCallNotificationManager.ACTION_TOGGLE_MUTE -> {
                CallStateRepository.toggleMute(context)
                CallStateRepository.inCallServiceRef?.let { svc ->
                    InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                }
            }
            "tech.nothing.dialer.ACTION_TEST_RINGTONE_PLAY" -> {
                InCallAudioRoutingManager.onCallRinging(context)
                Handler(Looper.getMainLooper()).postDelayed({
                    InCallAudioRoutingManager.stopRinging()
                    InCallAudioRoutingManager.onCallEnded(context)
                }, 8000L)
            }
            "tech.nothing.dialer.ACTION_TEST_VOICEMAIL_GREETING" -> {
                val t = LiveCallTranslator(context)
                val greetingText = "The user is busy. Please record after the beep, or you can hang up."
                t.speakPeakMaleBassyVoicemailGreeting(greetingText) {
                }
            }
        }
    }
}

class NothingInCallService : InCallService() {
    private val serviceHandler = Handler(Looper.getMainLooper())
    private var serviceVoicemailTranslator: LiveCallTranslator? = null
    private var volumeChangeReceiver: BroadcastReceiver? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var lastScreenStateToggleTime = 0L
    private val dialingTimeoutWatchdogs = java.util.concurrent.ConcurrentHashMap<Call, Runnable>()

    private fun registerVolumeSilenceReceiver() {
        if (volumeChangeReceiver != null) return
        volumeChangeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val state = CallStateRepository.getCurrentCallState()
                val isRinging = state == Call.STATE_RINGING || CallStateRepository.getIncomingWaitingCall() != null
                if (isRinging) {
                    InCallAudioRoutingManager.silenceRingerForCurrentCall(this@NothingInCallService)
                }
            }
        }
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                volumeChangeReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {}
    }

    private fun unregisterVolumeSilenceReceiver() {
        try {
            volumeChangeReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {}
        volumeChangeReceiver = null
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_SCREEN_ON) {
                    val state = CallStateRepository.getCurrentCallState()
                    val isRinging = state == Call.STATE_RINGING || CallStateRepository.getIncomingWaitingCall() != null
                    val isCallActiveOrRinging = isRinging || state == Call.STATE_ACTIVE || state == Call.STATE_DIALING || CallStateRepository.isCallActive
                    if (isCallActiveOrRinging) {
                        val now = SystemClock.uptimeMillis()
                        val diff = now - lastScreenStateToggleTime
                        lastScreenStateToggleTime = now
                        if (diff in 50L..750L) {
                            // Double-press power detected! Cut call!
                            val call = CallStateRepository.activeTelecomCall ?: CallStateRepository.getConferenceCall()
                            call?.disconnect()
                            CallStateRepository.endCall(this@NothingInCallService)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {}
    }

    private fun unregisterScreenStateReceiver() {
        try {
            screenStateReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {}
        screenStateReceiver = null
    }

    private val autoVoicemailRunnable = Runnable {
        val waitingCall = CallStateRepository.getIncomingWaitingCall()
        val call = waitingCall ?: CallStateRepository.activeTelecomCall
        if (call != null && call.state == Call.STATE_RINGING && !CallStateRepository.isAiScreeningMode) {
            val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
            val isMasterEnabled = prefs.getBoolean("voicemail_master_enabled", true)
            if (!isMasterEnabled) {
                return@Runnable
            }
            if (prefs.getBoolean("visual_voicemail_enabled", true)) {
                HeadsUpCallBannerManager.dismissBanner()
                if (waitingCall != null && CallStateRepository.getActiveAndHeldCalls().size >= 2) {
                    CallStateRepository.sendWaitingCallOnlyToVoicemail(this@NothingInCallService)
                } else {
                    CallStateRepository.startAiVoicemailScreening(this@NothingInCallService)
                }
                triggerVoicemailGreetingAndMuteIfNeeded()
                InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                InCallNotificationManager.openFullScreenInCallUi(this@NothingInCallService)
            }
        }
    }

    fun triggerVoicemailGreetingAndMuteIfNeeded() {
        serviceHandler.postDelayed({
            if (CallStateRepository.isAiScreeningMode &&
                CallStateRepository.isCallActive &&
                !CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall
            ) {
                CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall = true
                CallStateRepository.isVoicemailGreetingPlaying = true
                CallStateRepository.setMutedExplicit(this@NothingInCallService, false)
                try {
                    serviceVoicemailTranslator?.shutdown()
                } catch (_: Throwable) {}
                val t = LiveCallTranslator(this@NothingInCallService)
                serviceVoicemailTranslator = t
                val greetingText = "The user is busy. Please record after the beep, or you can hang up."
                t.speakPeakMaleBassyVoicemailGreeting(greetingText) {
                    serviceHandler.post {
                        CallStateRepository.isVoicemailGreetingPlaying = false
                        if (CallStateRepository.isAiScreeningMode && CallStateRepository.isCallActive) {
                            CallStateRepository.enterVoicemailRecordingMutedPhase(this@NothingInCallService)
                            InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                        }
                        CallStateRepository.notifyChanged()
                    }
                }
            }
        }, 350L)
    }

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            super.onStateChanged(call, state)
            if (state != Call.STATE_RINGING) {
                serviceHandler.removeCallbacks(autoVoicemailRunnable)
            }
            if (state != Call.STATE_DIALING && state != Call.STATE_CONNECTING) {
                dialingTimeoutWatchdogs.remove(call)?.let { serviceHandler.removeCallbacks(it) }
            }
            CallStateRepository.syncTopLevelCallReferences(this@NothingInCallService)
            when (state) {
                Call.STATE_RINGING -> {
                    InCallAudioRoutingManager.isSilencedForCurrentCall = false
                    InCallAudioRoutingManager.onCallRinging(this@NothingInCallService)
                    serviceHandler.removeCallbacks(autoVoicemailRunnable)
                    val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
                    if (prefs.getBoolean("voicemail_master_enabled", true)) {
                        serviceHandler.postDelayed(autoVoicemailRunnable, 12000L)
                    }
                }
                Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                    // STATE_TIMEOUT Proactive Disconnect Guard (>60s)
                    if (!dialingTimeoutWatchdogs.containsKey(call)) {
                        val watchdog = Runnable {
                            try {
                                if (call.state == Call.STATE_DIALING || call.state == Call.STATE_CONNECTING) {
                                    android.util.Log.w("NothingInCallService", "Proactively disconnecting timed out dialing/connecting call: $call")
                                    call.disconnect()
                                }
                            } catch (_: Throwable) {}
                            dialingTimeoutWatchdogs.remove(call)
                        }
                        dialingTimeoutWatchdogs[call] = watchdog
                        serviceHandler.postDelayed(watchdog, 60000L)
                    }
                    InCallAudioRoutingManager.onCallConnectedOrDialing(this@NothingInCallService, isSpeaker = CallStateRepository.isSpeakerOn)
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                }
                Call.STATE_ACTIVE -> {
                    HeadsUpCallBannerManager.dismissBanner()
                    InCallAudioRoutingManager.onCallConnectedOrDialing(this@NothingInCallService, isSpeaker = CallStateRepository.isSpeakerOn)
                    CallStateRepository.isCallActive = true
                    CallStateRepository.isOnHold = false
                    val connectMs = call.details?.connectTimeMillis ?: 0L
                    if (connectMs > 0L) {
                        CallStateRepository.callStartTimeMs = connectMs
                    } else if (CallStateRepository.callStartTimeMs == 0L) {
                        CallStateRepository.callStartTimeMs = System.currentTimeMillis()
                    }
                    val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
                    if ((prefs.getBoolean("stealth_auto_record", false) || CallStateRepository.isVoicemailRecordingForScreening) &&
                        !StealthCallRecorder.isRecording
                    ) {
                        StealthCallRecorder.startSilentRecording(
                            this@NothingInCallService,
                            CallStateRepository.callerName,
                            CallStateRepository.callerNumber
                        )
                    }
                    if ((CallStateRepository.isAiScreeningMode || CallStateRepository.isVoicemailRecordingForScreening) &&
                        !CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall
                    ) {
                        triggerVoicemailGreetingAndMuteIfNeeded()
                    }
                    if (CallStateRepository.pendingAutoMergeOnActive && CallStateRepository.hasMultipleTopLevelCalls()) {
                        CallStateRepository.mergeCalls(this@NothingInCallService)
                        serviceHandler.postDelayed({
                            if (CallStateRepository.pendingAutoMergeOnActive && !CallStateRepository.isConferenceActive()) {
                                CallStateRepository.mergeCalls(this@NothingInCallService)
                            }
                        }, 650L)
                    }
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                }
                Call.STATE_HOLDING -> {
                    CallStateRepository.isOnHold = true
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                }
                Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> {
                    try {
                        call.unregisterCallback(this)
                    } catch (_: Throwable) {}
                    dialingTimeoutWatchdogs.remove(call)?.let { serviceHandler.removeCallbacks(it) }
                    serviceHandler.removeCallbacks(autoVoicemailRunnable)
                    HeadsUpCallBannerManager.dismissBanner()
                    InCallAudioRoutingManager.stopRinging()
                    CallStateRepository.isOnHold = false
                    CallStateRepository.isRemotelyHeld = false
                    CallStateRepository.allCalls.remove(call)
                    if (CallStateRepository.activeTelecomCall == call) {
                        CallStateRepository.activeTelecomCall = null
                    }
                    if (CallStateRepository.secondaryTelecomCall == call) {
                        CallStateRepository.secondaryTelecomCall = null
                    }
                    CallStateRepository.syncTopLevelCallReferences(this@NothingInCallService)
                    val remainingCalls = CallStateRepository.getActiveAndHeldCalls()
                    if (CallStateRepository.isVoicemailRecordingForScreening && remainingCalls.isNotEmpty()) {
                        CallStateRepository.finalizeActiveVoicemailRecordingOnly(this@NothingInCallService, call)
                    }
                    if (remainingCalls.isEmpty() && CallStateRepository.allCalls.none {
                            it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
                        }
                    ) {
                        CallStateRepository.pendingAutoMergeOnActive = false
                        CallStateRepository.isCallActive = false
                        CallStateRepository.activeTelecomCall = null
                        CallStateRepository.secondaryTelecomCall = null
                        InCallAudioRoutingManager.onCallEnded(this@NothingInCallService)
                        CallStateRepository.endCall(this@NothingInCallService)
                    } else {
                        InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                    }
                }
                else -> {
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                }
            }
            CallStateRepository.notifyChanged()
        }

        override fun onConnectionEvent(call: Call, event: String, extras: Bundle?) {
            super.onConnectionEvent(call, event, extras)
            val ev = event.lowercase(Locale.ROOT)
            when {
                ev.contains("call_remotely_held") || ev.contains("remotely_held") || ev.contains("on_hold_tone_start") -> {
                    CallStateRepository.isRemotelyHeld = true
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                    CallStateRepository.notifyChanged()
                }
                ev.contains("call_remotely_unheld") || ev.contains("remotely_unheld") || ev.contains("on_hold_tone_end") -> {
                    CallStateRepository.isRemotelyHeld = false
                    InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
                    CallStateRepository.notifyChanged()
                }
            }
        }

        override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) {
            super.onConferenceableCallsChanged(call, conferenceableCalls)
            CallStateRepository.syncTopLevelCallReferences(this@NothingInCallService)
            if (CallStateRepository.pendingAutoMergeOnActive && conferenceableCalls.isNotEmpty()) {
                CallStateRepository.mergeCalls(this@NothingInCallService)
            }
            CallStateRepository.notifyChanged()
        }

        override fun onChildrenChanged(call: Call, children: MutableList<Call>) {
            super.onChildrenChanged(call, children)
            for (child in children) {
                if (!CallStateRepository.allCalls.contains(child)) {
                    CallStateRepository.allCalls.add(child)
                    try {
                        child.registerCallback(this)
                    } catch (_: Throwable) {}
                }
            }
            CallStateRepository.syncTopLevelCallReferences(this@NothingInCallService)
            CallStateRepository.notifyChanged()
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) {
            super.onDetailsChanged(call, details)
            val ex = details.extras
            if (ex != null) {
                val remoteHeld = ex.getBoolean("android.telecom.extra.IS_REMOTE_HELD", false) ||
                    ex.getBoolean("org.codeaurora.extra.CALL_REMOTELY_HELD", false) ||
                    ex.getBoolean("is_call_remotely_held", false)
                if (remoteHeld != CallStateRepository.isRemotelyHeld) {
                    CallStateRepository.isRemotelyHeld = remoteHeld
                }
            }
            if (call.state == Call.STATE_HOLDING) {
                CallStateRepository.isOnHold = true
            } else if (call.state == Call.STATE_ACTIVE && CallStateRepository.isOnHold) {
                CallStateRepository.isOnHold = false
            }
            val connectMs = details.connectTimeMillis
            if (connectMs > 0L && (CallStateRepository.callStartTimeMs == 0L || CallStateRepository.callStartTimeMs > connectMs)) {
                CallStateRepository.callStartTimeMs = connectMs
            }
            CallStateRepository.syncTopLevelCallReferences(this@NothingInCallService)
            InCallNotificationManager.showOrUpdateNotification(this@NothingInCallService, suppressSystemHeadsUp = true)
            CallStateRepository.notifyChanged()
        }
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            CallStateRepository.isMuted = audioState.isMuted
            CallStateRepository.currentAudioRoute = audioState.route
            CallStateRepository.supportedAudioRoutes = audioState.supportedRouteMask
            CallStateRepository.isSpeakerOn = (audioState.route == CallAudioState.ROUTE_SPEAKER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    @Suppress("MissingPermission")
                    val btDev = audioState.activeBluetoothDevice
                        ?: audioState.supportedBluetoothDevices?.firstOrNull()
                    @Suppress("MissingPermission")
                    val btName = btDev?.name?.trim()
                    if (!btName.isNullOrBlank()) {
                        CallStateRepository.bluetoothDeviceName = btName
                    }
                } catch (_: Throwable) {}
            }
            InCallNotificationManager.showOrUpdateNotification(this, suppressSystemHeadsUp = true)
            CallStateRepository.notifyChanged()
        }
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        CallStateRepository.inCallServiceRef = this
        if (!CallStateRepository.allCalls.contains(call)) {
            CallStateRepository.allCalls.add(call)
        }
        try {
            call.registerCallback(callCallback)
        } catch (_: Throwable) {}
        try {
            for (child in call.children) {
                if (!CallStateRepository.allCalls.contains(child)) {
                    CallStateRepository.allCalls.add(child)
                }
                child.registerCallback(callCallback)
            }
        } catch (_: Throwable) {}

        val activeTopCalls = CallStateRepository.getActiveAndHeldCalls()
        val isMultiCallScenario = activeTopCalls.size >= 2 || CallStateRepository.isConferenceActive()

        CallStateRepository.syncTopLevelCallReferences(this)
        CallStateRepository.isCallActive = true

        if (!isMultiCallScenario) {
            CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall = false
            CallStateRepository.isVoicemailGreetingPlaying = false
            CallStateRepository.isAiScreeningMode = false
            if (call.state == Call.STATE_ACTIVE && CallStateRepository.callStartTimeMs == 0L) {
                CallStateRepository.callStartTimeMs = System.currentTimeMillis()
            } else if (call.state != Call.STATE_ACTIVE) {
                CallStateRepository.callStartTimeMs = 0L
            }
        } else if (CallStateRepository.callStartTimeMs == 0L && call.state == Call.STATE_ACTIVE) {
            CallStateRepository.callStartTimeMs = System.currentTimeMillis()
        }

        // Sync initial CallAudioState if available
        try {
            val cas = callAudioState
            if (cas != null) {
                CallStateRepository.currentAudioRoute = cas.route
                CallStateRepository.supportedAudioRoutes = cas.supportedRouteMask
                CallStateRepository.isSpeakerOn = (cas.route == CallAudioState.ROUTE_SPEAKER)
            }
        } catch (_: Throwable) {}

        CallStateRepository.notifyChanged()

        if (isMultiCallScenario) {
            // 2nd call added while InCallActivity is already open -> do NOT show incoming heads-up banner;
            // keep InCallActivity in front and update multi-call / conference controls!
            HeadsUpCallBannerManager.dismissBanner()
            InCallNotificationManager.showOrUpdateNotification(this, suppressSystemHeadsUp = true)
            InCallNotificationManager.openFullScreenInCallUi(this)
            return
        }

        val isIncomingRinging = (call.state == Call.STATE_RINGING)
        registerScreenStateReceiver()
        if (isIncomingRinging) {
            InCallAudioRoutingManager.isSilencedForCurrentCall = false
            registerVolumeSilenceReceiver()
            InCallAudioRoutingManager.onCallRinging(this)
        } else {
            unregisterVolumeSilenceReceiver()
            InCallAudioRoutingManager.onCallConnectedOrDialing(this, isSpeaker = CallStateRepository.isSpeakerOn)
        }
        val userUsingPhone = InCallNotificationManager.isUserActivelyUsingPhone(this)

        serviceHandler.removeCallbacks(autoVoicemailRunnable)
        if (isIncomingRinging) {
            val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("voicemail_master_enabled", true)) {
                // Schedule Pure Voicemail automatic pickup if unanswered after 12 seconds
                serviceHandler.postDelayed(autoVoicemailRunnable, 12000L)
            }
        }

        if (isIncomingRinging && userUsingPhone) {
            // User IS actively using their unlocked phone -> show our custom non-full-screen incoming call card
            // and post a SILENT notification so Android NEVER shows a duplicate default system heads-up banner!
            val bannerShown = HeadsUpCallBannerManager.showIncomingBannerIfAllowed(this)
            InCallNotificationManager.showOrUpdateNotification(this, suppressSystemHeadsUp = true)
            if (!bannerShown) {
                InCallNotificationManager.openFullScreenInCallUi(this)
            }
        } else {
            // Either phone is NOT being used (screen off / lockscreen) OR user initiated an outgoing call ->
            // launch the full-screen InCallActivity immediately!
            HeadsUpCallBannerManager.dismissBanner()
            InCallNotificationManager.showOrUpdateNotification(this, suppressSystemHeadsUp = true)
            InCallNotificationManager.openFullScreenInCallUi(this)
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        try {
            call.unregisterCallback(callCallback)
        } catch (_: Throwable) {}
        dialingTimeoutWatchdogs.remove(call)?.let { serviceHandler.removeCallbacks(it) }
        CallStateRepository.allCalls.remove(call)
        if (CallStateRepository.activeTelecomCall == call) {
            CallStateRepository.activeTelecomCall = null
        }
        if (CallStateRepository.secondaryTelecomCall == call) {
            CallStateRepository.secondaryTelecomCall = null
        }
        serviceHandler.removeCallbacks(autoVoicemailRunnable)
        HeadsUpCallBannerManager.dismissBanner()

        CallStateRepository.syncTopLevelCallReferences(this)
        val remaining = CallStateRepository.getActiveAndHeldCalls()
        if (remaining.isEmpty() && CallStateRepository.allCalls.none {
                it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
            }
        ) {
            CallStateRepository.isOnHold = false
            CallStateRepository.isRemotelyHeld = false
            CallStateRepository.pendingAutoMergeOnActive = false
            CallStateRepository.isCallActive = false
            CallStateRepository.activeTelecomCall = null
            CallStateRepository.secondaryTelecomCall = null
            unregisterVolumeSilenceReceiver()
            unregisterScreenStateReceiver()
            InCallAudioRoutingManager.onCallEnded(this)
            CallStateRepository.endCall(this)
        } else {
            InCallNotificationManager.showOrUpdateNotification(this, suppressSystemHeadsUp = true)
            CallStateRepository.notifyChanged()
        }
    }

    fun stopForegroundSafe() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        for ((_, watchdog) in dialingTimeoutWatchdogs) {
            serviceHandler.removeCallbacks(watchdog)
        }
        dialingTimeoutWatchdogs.clear()
        serviceHandler.removeCallbacks(autoVoicemailRunnable)
        unregisterVolumeSilenceReceiver()
        unregisterScreenStateReceiver()
        try {
            serviceVoicemailTranslator?.shutdown()
        } catch (_: Throwable) {}
        serviceVoicemailTranslator = null
        HeadsUpCallBannerManager.dismissBanner()
        InCallNotificationManager.cancelNotification(this)
        if (CallStateRepository.inCallServiceRef === this) {
            CallStateRepository.inCallServiceRef = null
        }
        super.onDestroy()
    }

    fun applyAudioRouteExplicit(route: Int) {
        try {
            setAudioRoute(route)
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null) {
                    val targetType = when (route) {
                        CallAudioState.ROUTE_SPEAKER -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        CallAudioState.ROUTE_EARPIECE -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        CallAudioState.ROUTE_BLUETOOTH -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        CallAudioState.ROUTE_WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                        else -> null
                    }
                    if (targetType != null) {
                        val devices = am.availableCommunicationDevices
                        val dev = devices.firstOrNull { it.type == targetType }
                        if (dev != null) {
                            am.setCommunicationDevice(dev)
                        } else if (route == CallAudioState.ROUTE_EARPIECE) {
                            am.clearCommunicationDevice()
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun applyAudioRoute(speaker: Boolean) {
        val route = if (speaker) {
            CallAudioState.ROUTE_SPEAKER
        } else {
            CallAudioState.ROUTE_EARPIECE
        }
        applyAudioRouteExplicit(route)
    }

    fun applyMute(muted: Boolean) {
        try {
            setMuted(muted)
        } catch (_: Exception) {}
    }
}

object BlockedNumbersManager {
    private const val PREF_FILE = "nothing_dialer_prefs"
    private const val KEY_BLOCKED = "blocked_numbers_set"

    private fun normalize(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits.ifEmpty { phone.trim() }
    }

    fun getBlockedNumbers(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val result = linkedSetOf<String>()
        result.addAll(prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty())
        try {
            if (BlockedNumberContract.canCurrentUserBlockNumbers(context)) {
                context.contentResolver.query(
                    BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                    arrayOf(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val num = c.getString(0)?.trim().orEmpty()
                        if (num.isNotBlank()) result.add(num)
                    }
                }
            }
        } catch (_: Exception) {}
        return result.toList()
    }

    fun isBlocked(context: Context, number: String): Boolean {
        if (number.isBlank()) return false
        val normTarget = normalize(number)
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val localSet = prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty()
        if (localSet.any { normalize(it) == normTarget || it == number }) return true
        try {
            if (BlockedNumberContract.canCurrentUserBlockNumbers(context) &&
                BlockedNumberContract.isBlocked(context, number)
            ) {
                return true
            }
        } catch (_: Exception) {}
        return false
    }

    fun blockNumber(context: Context, number: String) {
        val clean = number.trim()
        if (clean.isBlank()) return
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val updated = prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toMutableSet()
        updated.add(clean)
        prefs.edit().putStringSet(KEY_BLOCKED, updated).apply()
        try {
            if (BlockedNumberContract.canCurrentUserBlockNumbers(context)) {
                val values = ContentValues().apply {
                    put(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER, clean)
                }
                context.contentResolver.insert(BlockedNumberContract.BlockedNumbers.CONTENT_URI, values)
            }
        } catch (_: Exception) {}
    }

    fun unblockNumber(context: Context, number: String) {
        val clean = number.trim()
        if (clean.isBlank()) return
        val normTarget = normalize(clean)
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val updated = prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty()
            .filterNot { normalize(it) == normTarget || it == clean }
            .toSet()
        prefs.edit().putStringSet(KEY_BLOCKED, updated).apply()
        try {
            if (BlockedNumberContract.canCurrentUserBlockNumbers(context)) {
                BlockedNumberContract.unblock(context, clean)
            }
        } catch (_: Exception) {}
    }
}

class NothingCallScreeningService : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        val handleNumber = callDetails.handle?.schemeSpecificPart.orEmpty()
        val blocked = BlockedNumbersManager.isBlocked(this, handleNumber)
        val response = CallResponse.Builder()
            .setDisallowCall(blocked)
            .setRejectCall(blocked)
            .setSilenceCall(blocked)
            .setSkipCallLog(false)
            .setSkipNotification(blocked)
            .build()
        respondToCall(callDetails, response)
    }
}

/**
 * Clean, authentic VoidCaller-styled In-Call Screen.
 */
class InCallActivity : AppCompatActivity() {

    private enum class CenterPanelMode {
        AVATAR, KEYPAD, TRANSLATE, AI_SCREEN
    }

    private lateinit var translator: LiveCallTranslator
    private var centerMode: CenterPanelMode = CenterPanelMode.AVATAR

    private val aiMessages = mutableListOf<AiScreenMessage>()
    private val translationEntries = mutableListOf<TranslationEntry>()
    private var typedDtmfDigits: String = ""

    // Top Identity Views
    private lateinit var rootContainer: FrameLayout
    private lateinit var callStateText: TextView
    private lateinit var callerNameText: TextView
    private lateinit var callerNumberText: TextView
    private lateinit var statusBadgesRow: LinearLayout
    private lateinit var recBadgeText: TextView
    private lateinit var pttBadgeText: TextView
    private lateinit var holdBadgeText: TextView
    private lateinit var voiceTechBadgeText: TextView
    private lateinit var secondaryCallBannerText: TextView

    // Center Views
    private lateinit var centerFrame: FrameLayout
    private lateinit var largeAvatarContainer: LinearLayout
    private lateinit var largeAvatarView: DotMatrixAvatarView

    // Keypad Overlay
    private lateinit var keypadCard: LinearLayout
    private lateinit var dtmfDigitsDisplay: TextView

    // Live Translate Overlay
    private lateinit var translateCard: LinearLayout
    private lateinit var langChipContainer: LinearLayout
    private lateinit var translationScroll: ScrollView
    private lateinit var translationFeedContainer: LinearLayout
    private lateinit var translateStatusText: TextView
    private lateinit var pttQuickInput: EditText
    private lateinit var pttHoldBtn: TextView

    // Pure Voicemail Recording Overlay
    private lateinit var aiScreenCard: LinearLayout
    private lateinit var voicemailPhaseBadgeText: TextView
    private lateinit var voicemailSubtitleText: TextView
    private lateinit var aiChatScroll: ScrollView
    private lateinit var aiChatContainer: LinearLayout

    // Bottom Controls
    private lateinit var incomingControlsContainer: LinearLayout
    private var screenVoicemailPillRef: View? = null
    private lateinit var activeControlsContainer: LinearLayout
    private lateinit var multiCallConferenceBar: LinearLayout

    private lateinit var btnMute: LinearLayout
    private lateinit var btnKeypad: LinearLayout
    private lateinit var btnSpeaker: LinearLayout
    private lateinit var btnAddCall: LinearLayout
    private lateinit var btnHold: LinearLayout
    private lateinit var btnRecord: LinearLayout
    private lateinit var btnTranslate: LinearLayout

    private var lastRenderedCenterMode: CenterPanelMode? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            updateCallStatusAndTimers()
            uiHandler.postDelayed(this, 250L)
        }
    }

    private val simulatedRingingTimeoutRunnable = Runnable {
        if (CallStateRepository.simulatedCallState == Call.STATE_RINGING) {
            CallStateRepository.endCall(this)
            finish()
        }
    }

    private val repoListener: () -> Unit = {
        if (!CallStateRepository.isCallActive &&
            CallStateRepository.activeTelecomCall == null &&
            CallStateRepository.getActiveAndHeldCalls().isEmpty()
        ) {
            finish()
        } else {
            refreshUiFromState()
        }
    }

    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityListener: SensorEventListener? = null
    private var proximityBlackoutOverlay: View? = null
    private var isScreenBlankedByEar: Boolean = false

    private fun setEarBlackoutState(near: Boolean) {
        if (isScreenBlankedByEar == near) return
        isScreenBlankedByEar = near
        runOnUiThread {
            try {
                val overlay = proximityBlackoutOverlay
                val lp = window.attributes
                if (near) {
                    overlay?.bringToFront()
                    overlay?.visibility = View.VISIBLE
                    lp.screenBrightness = 0.001f
                    window.attributes = lp
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    overlay?.visibility = View.GONE
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = lp
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun updateProximitySensor() {
        val state = CallStateRepository.getCurrentCallState()
        val hasCalls = CallStateRepository.getActiveAndHeldCalls().isNotEmpty() ||
            CallStateRepository.activeTelecomCall != null ||
            CallStateRepository.isCallActive ||
            state == Call.STATE_DIALING ||
            state == Call.STATE_CONNECTING ||
            state == Call.STATE_ACTIVE ||
            state == Call.STATE_HOLDING
        val isSpeaker = CallStateRepository.isSpeakerOn ||
            CallStateRepository.currentAudioRoute == CallAudioState.ROUTE_SPEAKER
        val isBluetooth = CallStateRepository.currentAudioRoute == CallAudioState.ROUTE_BLUETOOTH
        val needsProximity = hasCalls && !isSpeaker && !isBluetooth
        if (needsProximity) {
            if (proximityWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityWakeLock = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "tech.nothing.dialer:InCallProximity")
                }
            }
            try {
                if (proximityWakeLock != null && !proximityWakeLock!!.isHeld) {
                    proximityWakeLock!!.acquire()
                }
            } catch (_: Throwable) {}

            if (sensorManager == null) {
                sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            }
            if (proximityListener == null && proximitySensor != null) {
                proximityListener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        val maxR = proximitySensor?.maximumRange ?: 5.0f
                        val threshold = if (maxR > 5.0f) 5.0f else maxR
                        val dist = event.values.firstOrNull() ?: maxR
                        val isNear = dist < threshold
                        setEarBlackoutState(isNear)
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                }
                try {
                    sensorManager?.registerListener(proximityListener, proximitySensor, SensorManager.SENSOR_DELAY_UI)
                } catch (_: Throwable) {}
            }
        } else {
            releaseProximityWakeLock()
        }
    }

    private fun releaseProximityWakeLock() {
        setEarBlackoutState(false)
        try {
            if (proximityListener != null) {
                sensorManager?.unregisterListener(proximityListener)
                proximityListener = null
            }
        } catch (_: Throwable) {}
        try {
            if (proximityWakeLock != null && proximityWakeLock!!.isHeld) {
                proximityWakeLock!!.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            }
        } catch (_: Throwable) {
            try {
                if (proximityWakeLock?.isHeld == true) {
                    proximityWakeLock?.release()
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        StatusBarCallChipManager.isActivityVisible = true
        StatusBarCallChipManager.hideChip()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            try {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                km?.requestDismissKeyguard(this, null)
            } catch (_: Throwable) {}
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.statusBarColor = NothingColors.BG_BLACK
        window.navigationBarColor = NothingColors.BG_BLACK
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) {
                if (centerMode != CenterPanelMode.AVATAR) {
                    centerMode = CenterPanelMode.AVATAR
                    refreshUiFromState()
                } else {
                    moveTaskToBack(true)
                }
            }
        }

        translator = LiveCallTranslator(this)
        applyIntentExtras(intent)

        buildVoidCallerInCallUi()
        CallStateRepository.listeners.add(repoListener)
        refreshUiFromState()
        uiHandler.post(timerRunnable)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentExtras(intent)
        refreshUiFromState()
    }

    override fun onResume() {
        super.onResume()
        try {
            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            val telecomInCall = tm?.isInCall == true
            val hasLiveCalls = CallStateRepository.allCalls.any {
                it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
            }
            if (!telecomInCall && !hasLiveCalls && CallStateRepository.simulatedCallState == null) {
                // Zombie call state reconciliation: Telecom reports idle!
                CallStateRepository.endCall(this)
                finish()
                return
            }
        } catch (_: Throwable) {}
        StatusBarCallChipManager.isActivityVisible = true
        StatusBarCallChipManager.hideChip()
        refreshUiFromState()
        updateProximitySensor()
    }

    override fun onPause() {
        super.onPause()
        StatusBarCallChipManager.isActivityVisible = false
        if (StatusBarCallChipManager.hasActiveCall()) {
            StatusBarCallChipManager.updateOrShowChip(this)
        } else {
            StatusBarCallChipManager.hideChip()
        }
        releaseProximityWakeLock()
    }

    override fun onStop() {
        super.onStop()
        StatusBarCallChipManager.isActivityVisible = false
        if (StatusBarCallChipManager.hasActiveCall()) {
            StatusBarCallChipManager.updateOrShowChip(this)
        } else {
            StatusBarCallChipManager.hideChip()
        }
    }

    override fun onBackPressed() {
        if (centerMode != CenterPanelMode.AVATAR) {
            centerMode = CenterPanelMode.AVATAR
            refreshUiFromState()
            return
        }
        val state = CallStateRepository.getCurrentCallState()
        if (state == Call.STATE_RINGING || CallStateRepository.simulatedCallState == Call.STATE_RINGING) {
            uiHandler.removeCallbacks(simulatedRingingTimeoutRunnable)
            CallStateRepository.endCall(this)
            finish()
            return
        }
        if (StatusBarCallChipManager.hasActiveCall()) {
            moveTaskToBack(true)
            return
        }
        CallStateRepository.endCall(this)
        super.onBackPressed()
    }

    override fun onDestroy() {
        StatusBarCallChipManager.isActivityVisible = false
        val state = CallStateRepository.getCurrentCallState()
        val hasOngoingCall = (state == Call.STATE_ACTIVE || state == Call.STATE_HOLDING || state == Call.STATE_DIALING || state == Call.STATE_CONNECTING) &&
            (CallStateRepository.getActiveAndHeldCalls().isNotEmpty() ||
             CallStateRepository.activeTelecomCall != null ||
             (CallStateRepository.simulatedCallState == Call.STATE_ACTIVE && CallStateRepository.isCallActive))

        if (hasOngoingCall) {
            StatusBarCallChipManager.updateOrShowChip(this)
        } else {
            CallStateRepository.endCall(this)
            StatusBarCallChipManager.hideChip()
        }
        releaseProximityWakeLock()
        CallStateRepository.listeners.remove(repoListener)
        uiHandler.removeCallbacks(timerRunnable)
        uiHandler.removeCallbacks(simulatedRingingTimeoutRunnable)
        try {
            translator.shutdown()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun applyIntentExtras(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra("test_incoming", false)) {
            CallStateRepository.simulatedCallState = Call.STATE_RINGING
            CallStateRepository.isCallActive = true
            CallStateRepository.callerName = intent.getStringExtra("caller_name")?.takeIf { it.isNotBlank() } ?: "Carl Pei"
            CallStateRepository.callerNumber = intent.getStringExtra("caller_number")?.takeIf { it.isNotBlank() } ?: "+44 7700 900077"
            CallStateRepository.callStartTimeMs = 0L
            CallStateRepository.notifyChanged()
            uiHandler.removeCallbacks(simulatedRingingTimeoutRunnable)
            uiHandler.postDelayed(simulatedRingingTimeoutRunnable, 35000L)
        }
        intent.getStringExtra("caller_name")?.takeIf { it.isNotBlank() }?.let {
            CallStateRepository.callerName = it
        }
        intent.getStringExtra("caller_number")?.takeIf { it.isNotBlank() }?.let {
            CallStateRepository.callerNumber = it
        }
    }

    /**
     * Hardware Volume Key & Nothing Essential Key Interceptor.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
             event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
             event.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE)
        ) {
            val state = CallStateRepository.getCurrentCallState()
            val isRinging = state == Call.STATE_RINGING || CallStateRepository.getIncomingWaitingCall() != null
            if (isRinging) {
                InCallAudioRoutingManager.silenceRingerForCurrentCall(this)
                return true
            }
        }
        if (CallStateRepository.isCallActive && isEssentialKeyEvent(event)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0 && !CallStateRepository.isEssentialKeyHeld) {
                    startEssentialKeyPtt()
                }
                return true
            } else if (event.action == KeyEvent.ACTION_UP) {
                if (CallStateRepository.isEssentialKeyHeld) {
                    stopEssentialKeyPtt()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            val state = CallStateRepository.getCurrentCallState()
            val isRinging = state == Call.STATE_RINGING || CallStateRepository.getIncomingWaitingCall() != null
            if (isRinging) {
                InCallAudioRoutingManager.silenceRingerForCurrentCall(this)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun isEssentialKeyEvent(event: KeyEvent): Boolean {
        val sc = event.scanCode
        val kc = event.keyCode
        return sc == 766 || sc == 528 || kc == 766 || kc == 250
    }

    private fun startEssentialKeyPtt() {
        if (!CallStateRepository.isCallActive) return
        CallStateRepository.isEssentialKeyHeld = true
        vibrateSubtle(30L)
        pttBadgeText.visibility = View.VISIBLE
        pttBadgeText.text = "● ESSENTIAL KEY PTT: SPEAK ENGLISH -> ${translator.activeTargetLanguage.displayName.uppercase(Locale.US)}"

        if (::pttHoldBtn.isInitialized) {
            pttHoldBtn.background = roundedRect(NothingColors.NOTHING_RED, dp(20))
            pttHoldBtn.text = "LISTENING ENGLISH... RELEASE TO SPEAK"
        }

        translator.startEssentialKeyPushToTalk(
            onStatusChange = { status ->
                runOnUiThread {
                    if (::translateStatusText.isInitialized) {
                        translateStatusText.text = status
                    }
                }
            },
            onResult = { entry ->
                runOnUiThread {
                    appendTranslationEntry(entry)
                }
            }
        )
    }

    private fun stopEssentialKeyPtt() {
        CallStateRepository.isEssentialKeyHeld = false
        vibrateSubtle(20L)
        pttBadgeText.visibility = View.GONE

        val typedText = if (::pttQuickInput.isInitialized) {
            pttQuickInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } else null

        if (::pttHoldBtn.isInitialized) {
            pttHoldBtn.background = roundedRect(NothingColors.CARD_ELEVATED, dp(20), NothingColors.TEXT_SECONDARY, dp(1))
            pttHoldBtn.text = "HOLD TO SPEAK ENGLISH -> ${translator.activeTargetLanguage.displayName.uppercase(Locale.US)}"
        }

        translator.stopEssentialKeyPushToTalkAndSpeak(
            fallbackOrTypedEnglish = typedText,
            onResult = { entry ->
                runOnUiThread {
                    if (::pttQuickInput.isInitialized) {
                        pttQuickInput.setText("")
                    }
                    appendTranslationEntry(entry)
                }
            }
        )
    }

    private fun appendTranslationEntry(entry: TranslationEntry) {
        if (translationEntries.lastOrNull()?.timestamp == entry.timestamp &&
            translationEntries.lastOrNull()?.originalText == entry.originalText
        ) {
            return
        }
        translationEntries.add(entry)
        renderTranslationFeed()
    }

    // -------------------------------------------------------------------------
    // VoidCaller In-Call UI Construction
    // -------------------------------------------------------------------------

    private fun buildVoidCallerInCallUi() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(36), dp(20), dp(24))
            layoutTransition = android.animation.LayoutTransition().apply {
                setDuration(160L)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val statusBars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.statusBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            mainCol.setPadding(dp(20), statusBars.top + dp(12), dp(20), navBars.bottom + dp(16))
            insets
        }

        // 1. Top Identity Section (Centered VoidCaller Style)
        callStateText = TextView(this).apply {
            text = "Calling..."
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = NothingTypefaces.getNdot55(this@InCallActivity)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(2), dp(14), dp(2))
        }
        mainCol.addView(callStateText)

        callerNameText = TextView(this).apply {
            text = CallStateRepository.callerName.ifBlank {
                CallStateRepository.callerNumber.ifBlank { "Unknown" }
            }
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = NothingTypefaces.getSansMedium(this@InCallActivity)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(6), dp(8), dp(2))
        }
        mainCol.addView(callerNameText)

        callerNumberText = TextView(this).apply {
            text = CallStateRepository.callerNumber
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
        }
        mainCol.addView(callerNumberText)

        statusBadgesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        voiceTechBadgeText = TextView(this).apply {
            text = "VoNR"
            setTextColor(NothingColors.CALL_GREEN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = NothingTypefaces.getNdot55(this@InCallActivity)
            background = roundedRect(NothingColors.CARD_DARK, dp(14), NothingColors.CALL_GREEN, dp(1))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        statusBadgesRow.addView(voiceTechBadgeText)

        recBadgeText = TextView(this).apply {
            text = "● REC 00:00"
            setTextColor(NothingColors.NOTHING_RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.CARD_DARK, dp(14), NothingColors.NOTHING_RED, dp(1))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        statusBadgesRow.addView(recBadgeText)

        pttBadgeText = TextView(this).apply {
            text = "● ESSENTIAL KEY PTT"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.NOTHING_RED, dp(14))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
        }
        statusBadgesRow.addView(pttBadgeText)

        holdBadgeText = TextView(this).apply {
            text = "⏸ CALL ON HOLD"
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.CARD_DARK, dp(14), NothingColors.ACCENT_YELLOW, dp(1))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        statusBadgesRow.addView(holdBadgeText)
        mainCol.addView(statusBadgesRow)

        // Secondary Call Banner (shown when 2+ top-level calls exist)
        secondaryCallBannerText = TextView(this).apply {
            text = ""
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CARD_DARK, dp(16), 0xFF34343C.toInt(), dp(1))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setOnClickListener {
                vibrateSubtle(25L)
                val ringingOther = CallStateRepository.getActiveAndHeldCalls()
                    .firstOrNull { it != CallStateRepository.activeTelecomCall && it.state == Call.STATE_RINGING }
                if (ringingOther != null) {
                    CallStateRepository.answerRingingCall(this@InCallActivity)
                } else {
                    CallStateRepository.swapCalls(this@InCallActivity)
                }
                refreshUiFromState()
            }
        }
        mainCol.addView(secondaryCallBannerText)

        // 2. Center Area (Large VoidCaller Avatar by default, or Keypad / Translate / Voicemail overlay)
        centerFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        largeAvatarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        largeAvatarView = DotMatrixAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(142), dp(142))
            val seed = CallStateRepository.callerName.ifBlank { CallStateRepository.callerNumber }
            setAvatar(seed, false)
        }
        largeAvatarContainer.addView(largeAvatarView)
        centerFrame.addView(largeAvatarContainer)

        buildKeypadOverlayCard()
        centerFrame.addView(keypadCard)

        buildTranslateOverlayCard()
        centerFrame.addView(translateCard)

        buildAiScreenOverlayCard()
        centerFrame.addView(aiScreenCard)

        mainCol.addView(centerFrame)

        // 3. Bottom Controls Area (Ringing Incoming Controls vs Active In-Call Controls)
        buildIncomingCallControls()
        mainCol.addView(incomingControlsContainer)

        buildActiveCallControls()
        mainCol.addView(activeControlsContainer)

        rootContainer.addView(mainCol)

        // Proximity ear blackout overlay (touch blocker and screen blackout)
        proximityBlackoutOverlay = View(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, _ -> true }
            elevation = 999f
        }
        rootContainer.addView(proximityBlackoutOverlay)

        setContentView(rootContainer)
    }

    private fun buildKeypadOverlayCard() {
        keypadCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.DIALPAD_SHEET, dp(26))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        dtmfDigitsDisplay = TextView(this).apply {
            text = ""
            hint = "Keypad"
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = NothingTypefaces.getNdot57(this@InCallActivity)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(dtmfDigitsDisplay)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                centerMode = CenterPanelMode.AVATAR
                refreshUiFromState()
            }
        }
        headerRow.addView(closeBtn)
        keypadCard.addView(headerRow)

        val dtmfRows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("*", "0", "#")
        )
        for (rowKeys in dtmfRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            for (digit in rowKeys) {
                val keyBtn = TextView(this).apply {
                    text = digit
                    gravity = Gravity.CENTER
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    typeface = NothingTypefaces.getNdot57(this@InCallActivity)
                    background = roundedRect(NothingColors.DIALPAD_KEY, dp(22))
                    setPadding(0, dp(10), 0, dp(10))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                    }
                    setOnClickListener {
                        vibrateSubtle(15L)
                        typedDtmfDigits += digit
                        dtmfDigitsDisplay.text = typedDtmfDigits
                        try {
                            CallStateRepository.activeTelecomCall?.playDtmfTone(digit[0])
                            uiHandler.postDelayed({
                                try {
                                    CallStateRepository.activeTelecomCall?.stopDtmfTone()
                                } catch (_: Exception) {}
                            }, 140L)
                        } catch (_: Exception) {}
                    }
                }
                row.addView(keyBtn)
            }
            keypadCard.addView(row)
        }
    }

    private fun buildTranslateOverlayCard() {
        translateCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(NothingColors.CARD_DARK, dp(24), 0xFF2C2C30.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleTv = TextView(this).apply {
            text = "LIVE TRANSLATE (6 LANGUAGES)"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(titleTv)

        val listenCallerBtn = TextView(this).apply {
            text = "● LISTEN CALLER"
            setTextColor(NothingColors.CALL_GREEN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.CARD_ELEVATED, dp(12))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                vibrateSubtle(20L)
                translator.listenForCallerSpeechOnce(
                    fromLang = translator.activeTargetLanguage,
                    onStatus = { status ->
                        runOnUiThread { translateStatusText.text = status }
                    },
                    onResult = { entry ->
                        runOnUiThread { appendTranslationEntry(entry) }
                    }
                )
            }
        }
        topRow.addView(listenCallerBtn)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener {
                centerMode = CenterPanelMode.AVATAR
                refreshUiFromState()
            }
        }
        topRow.addView(closeBtn)
        translateCard.addView(topRow)

        val langScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        langChipContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        langScroll.addView(langChipContainer)
        translateCard.addView(langScroll)
        rebuildLanguageSelectorChips()

        translateStatusText = TextView(this).apply {
            text = "Hold physical Essential Key or button below to speak English -> ${translator.activeTargetLanguage.displayName}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(6), 0, dp(4))
        }
        translateCard.addView(translateStatusText)

        translationScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)).apply {
                topMargin = dp(4)
            }
            background = roundedRect(NothingColors.BG_BLACK, dp(16))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        translationFeedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        translationScroll.addView(translationFeedContainer)
        translateCard.addView(translationScroll)

        // Nothing OS Quick Live-Translation Chips for instant 1-tap responses
        val quickChipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val quickChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val quickPhrases = listOf(
            "I'm in a meeting",
            "Who is calling?",
            "Call me in 10 mins",
            "Leave package at door",
            "Can't talk right now",
            "Is it urgent?",
            "I will call you back"
        )
        for (phrase in quickPhrases) {
            val chip = TextView(this).apply {
                text = phrase
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                background = roundedRect(NothingColors.CARD_ELEVATED, dp(12), 0xFF3E3E48.toInt(), dp(1))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    vibrateSubtle(20L)
                    translator.stopEssentialKeyPushToTalkAndSpeak(phrase) { entry ->
                        runOnUiThread { appendTranslationEntry(entry) }
                    }
                }
            }
            quickChipsRow.addView(chip)
        }
        quickChipsScroll.addView(quickChipsRow)
        translateCard.addView(quickChipsScroll)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        pttQuickInput = EditText(this).apply {
            hint = "Type English to speak in ${translator.activeTargetLanguage.displayName}..."
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = roundedRect(NothingColors.BG_BLACK, dp(14))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputRow.addView(pttQuickInput)

        val sendTtsBtn = TextView(this).apply {
            text = "SPEAK"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.NOTHING_RED, dp(14))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            setOnClickListener {
                val txt = pttQuickInput.text?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty()) {
                    pttQuickInput.setText("")
                    translator.stopEssentialKeyPushToTalkAndSpeak(txt) { entry ->
                        runOnUiThread { appendTranslationEntry(entry) }
                    }
                }
            }
        }
        inputRow.addView(sendTtsBtn)
        translateCard.addView(inputRow)

        pttHoldBtn = TextView(this).apply {
            text = "HOLD TO SPEAK ENGLISH -> ${translator.activeTargetLanguage.displayName.uppercase(Locale.US)}"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CARD_ELEVATED, dp(20), NothingColors.TEXT_SECONDARY, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startEssentialKeyPtt()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (CallStateRepository.isEssentialKeyHeld) {
                            stopEssentialKeyPtt()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        translateCard.addView(pttHoldBtn)
        renderTranslationFeed()
    }

    /**
     * Pure Voicemail Card (No AI Takeover button, no AI Chat reply box — clean iPhone-grade Voicemail).
     */
    private fun buildAiScreenOverlayCard() {
        aiScreenCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(NothingColors.CARD_DARK, dp(24), 0xFF2C2C30.toInt(), dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleTv = TextView(this).apply {
            text = "● VOICEMAIL RECORDER"
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(titleTv)

        voicemailPhaseBadgeText = TextView(this).apply {
            text = "GREETING"
            setTextColor(NothingColors.CALL_GREEN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            background = roundedRect(NothingColors.CARD_ELEVATED, dp(12))
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        headerRow.addView(voicemailPhaseBadgeText)
        aiScreenCard.addView(headerRow)

        voicemailSubtitleText = TextView(this).apply {
            text = "Playing greeting to caller, then muting your mic and recording caller until call ends..."
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(6), 0, dp(4))
        }
        aiScreenCard.addView(voicemailSubtitleText)

        aiChatScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply {
                topMargin = dp(6)
            }
            background = roundedRect(NothingColors.BG_BLACK, dp(16))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        aiChatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        aiChatScroll.addView(aiChatContainer)
        aiScreenCard.addView(aiChatScroll)
    }

    private fun startAiScreeningFlow() {
        val alreadyStartedGreeting = CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall
        CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall = true
        CallStateRepository.isVoicemailGreetingPlaying = true
        if (!CallStateRepository.isAiScreeningMode) {
            CallStateRepository.startAiVoicemailScreening(this)
        }
        // Keep microphone UNMUTED initially while playing the greeting so the caller hears it clearly
        CallStateRepository.setMutedExplicit(this, false)

        centerMode = CenterPanelMode.AI_SCREEN
        aiMessages.clear()
        val exactGreeting = "The user is busy. Please record after the beep, or you can hang up."
        aiMessages.add(
            AiScreenMessage(
                id = System.currentTimeMillis(),
                sender = "VOICEMAIL GREETING",
                originalText = exactGreeting,
                translatedEnglishText = exactGreeting,
                language = SupportedLanguage.ENGLISH,
                timestamp = SimpleDateFormat("hh:mm a", Locale.US).format(Date()),
                isAiOrUser = true
            )
        )
        renderAiScreeningMessages()
        refreshUiFromState()

        if (!alreadyStartedGreeting) {
            translator.speakPeakMaleBassyVoicemailGreeting(exactGreeting) {
                runOnUiThread {
                    CallStateRepository.isVoicemailGreetingPlaying = false
                    if (CallStateRepository.isAiScreeningMode && CallStateRepository.isCallActive) {
                        // Immediately MUTE local uplink while keeping AudioRecord open for voicemail capture!
                        CallStateRepository.enterVoicemailRecordingMutedPhase(this@InCallActivity)
                        CallStateRepository.inCallServiceRef?.let { svc ->
                            InCallNotificationManager.showOrUpdateNotification(svc, suppressSystemHeadsUp = true)
                        }
                        refreshUiFromState()
                        listenForAiScreeningCallerSpeech()
                    }
                }
            }
        }
    }

    private fun listenForAiScreeningCallerSpeech() {
        if (!CallStateRepository.isAiScreeningMode || !CallStateRepository.isCallActive) return
        translator.listenForCallerSpeechOnce(
            fromLang = translator.activeTargetLanguage,
            onStatus = {},
            onResult = { entry ->
                runOnUiThread {
                    if (entry.originalText.isNotBlank()) {
                        CallStateRepository.screeningCallerLines.add(entry.originalText)
                        val msg = AiScreenMessage(
                            id = System.currentTimeMillis(),
                            sender = CallStateRepository.callerName.ifBlank { "CALLER" },
                            originalText = entry.originalText,
                            translatedEnglishText = entry.translatedText,
                            language = entry.sourceLang,
                            timestamp = SimpleDateFormat("hh:mm a", Locale.US).format(Date()),
                            isAiOrUser = false
                        )
                        aiMessages.add(msg)
                        renderAiScreeningMessages()
                    }
                    if (CallStateRepository.isAiScreeningMode && CallStateRepository.isCallActive) {
                        uiHandler.postDelayed({
                            if (CallStateRepository.isAiScreeningMode && CallStateRepository.isCallActive) {
                                listenForAiScreeningCallerSpeech()
                            }
                        }, 350L)
                    }
                }
            }
        )
    }

    private fun buildIncomingCallControls() {
        incomingControlsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        // Upper action pills: 💬 Message + Voicemail (if enabled)
        val upperPillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(26) }
        }

        val btnSendQuickMessage = TextView(this).apply {
            text = "💬 Send Message"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CARD_DARK, dp(24), 0xFF3E3E48.toInt(), dp(1))
            setPadding(dp(22), dp(12), dp(22), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(10)
            }
            setOnClickListener {
                vibrateSubtle(35L)
                showQuickDeclineMessageDialog()
            }
        }
        upperPillsRow.addView(btnSendQuickMessage)

        val screenVoicemailPill = TextView(this).apply {
            text = "● Voicemail"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CARD_DARK, dp(24), 0xFF3E3E48.toInt(), dp(1))
            setPadding(dp(22), dp(12), dp(22), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                vibrateSubtle(35L)
                startAiScreeningFlow()
            }
        }
        screenVoicemailPillRef = screenVoicemailPill
        val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
        screenVoicemailPill.visibility = if (prefs.getBoolean("voicemail_master_enabled", true)) View.VISIBLE else View.GONE
        upperPillsRow.addView(screenVoicemailPill)

        incomingControlsContainer.addView(upperPillsRow)

        // Nothing OS 3.0 Zero-Displacement Imprint Interaction Pad (from Novel Caller Screen Interactions.pdf)
        val callSlider = NothingImprintCallView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                bottomMargin = dp(14)
            }
            onAnswerListener = {
                vibrateSubtle(45L)
                uiHandler.removeCallbacks(simulatedRingingTimeoutRunnable)
                CallStateRepository.answerRingingCall(this@InCallActivity)
                refreshUiFromState()
            }
            onDeclineListener = {
                vibrateSubtle(45L)
                uiHandler.removeCallbacks(simulatedRingingTimeoutRunnable)
                CallStateRepository.endCall(this@InCallActivity)
                finish()
            }
            onQuickMessageListener = {
                vibrateSubtle(35L)
                showQuickDeclineMessageDialog()
            }
        }
        incomingControlsContainer.addView(callSlider)
    }

    private fun buildActiveCallControls() {
        activeControlsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Dynamic Multi-Call & Conference Bar (Call Waiting 5-Actions, Swap, Merge, Manage Conference) right above Row 1
        multiCallConferenceBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        activeControlsContainer.addView(multiCallConferenceBar)

        // Row 1 of VoidCaller Circular Buttons: Mute, Keypad, Speaker / Audio Route
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        btnMute = createVoidCallerCircleAction("Mute", InCallIconKind.MUTE) {
            CallStateRepository.toggleMute(this)
        }
        btnKeypad = createVoidCallerCircleAction("Keypad", InCallIconKind.KEYPAD) {
            centerMode = if (centerMode == CenterPanelMode.KEYPAD) CenterPanelMode.AVATAR else CenterPanelMode.KEYPAD
            refreshUiFromState()
        }
        btnSpeaker = createVoidCallerCircleAction("Speaker", InCallIconKind.SPEAKER) {
            if (CallStateRepository.isBluetoothAvailable(this)) {
                showAudioRouteSelectorDialog()
            } else {
                CallStateRepository.toggleSpeaker(this)
            }
        }
        row1.addView(btnMute)
        row1.addView(btnKeypad)
        row1.addView(btnSpeaker)
        activeControlsContainer.addView(row1)

        // Row 2 of VoidCaller Circular Buttons: Add Call (+), Hold, Record (Stealth), Translate
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }
        btnAddCall = createVoidCallerCircleAction("Add Call", InCallIconKind.ADD_CALL) {
            showAddCallDialog()
        }
        btnHold = createVoidCallerCircleAction("Hold", InCallIconKind.HOLD) {
            CallStateRepository.toggleHold(this)
        }
        btnRecord = createVoidCallerCircleAction("Record", InCallIconKind.RECORD) {
            toggleSilentStealthRecording()
        }
        btnTranslate = createVoidCallerCircleAction("Translate", InCallIconKind.TRANSLATE) {
            centerMode = if (centerMode == CenterPanelMode.TRANSLATE) CenterPanelMode.AVATAR else CenterPanelMode.TRANSLATE
            refreshUiFromState()
        }
        row2.addView(btnAddCall)
        row2.addView(btnHold)
        row2.addView(btnRecord)
        row2.addView(btnTranslate)
        activeControlsContainer.addView(row2)

        // Bottom VoidCaller Red Hangup Button
        val endCallCircle = FrameLayout(this).apply {
            background = roundedRect(NothingColors.NOTHING_RED, dp(36))
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(66))
            addView(
                InCallControlIconView(this@InCallActivity, InCallIconKind.END_CALL, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
                }
            )
            setOnClickListener {
                vibrateSubtle(45L)
                CallStateRepository.endCall(this@InCallActivity)
                finish()
            }
        }
        activeControlsContainer.addView(endCallCircle)
    }

    private fun refreshMultiCallAndConferenceBar() {
        if (!::multiCallConferenceBar.isInitialized) return
        multiCallConferenceBar.removeAllViews()

        val waitingCall = CallStateRepository.getIncomingWaitingCall()
        val hasMulti = CallStateRepository.hasMultipleTopLevelCalls()
        val isConf = CallStateRepository.isConferenceActive()

        if (waitingCall == null && !hasMulti && !isConf) {
            multiCallConferenceBar.visibility = View.GONE
            return
        }

        multiCallConferenceBar.visibility = View.VISIBLE

        if (waitingCall != null) {
            multiCallConferenceBar.orientation = LinearLayout.VERTICAL
            val waitingNum = waitingCall.details?.handle?.schemeSpecificPart.orEmpty().ifBlank { "Unknown" }
            val waitingDisplay = CallStateRepository.resolveContactName(this, waitingNum)

            val waitingCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect(NothingColors.CARD_DARK, dp(20), NothingColors.NOTHING_RED, dp(1))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val headerTv = TextView(this).apply {
                text = if (waitingDisplay != waitingNum) {
                    "● INCOMING CALL WAITING · $waitingDisplay ($waitingNum)"
                } else {
                    "● INCOMING CALL WAITING · $waitingDisplay"
                }
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), 0, dp(4), dp(8))
            }
            waitingCard.addView(headerTv)

            fun createWaitingChip(
                label: String,
                bgColor: Int,
                strokeColor: Int,
                textColor: Int,
                onClick: () -> Unit
            ): TextView {
                return TextView(this).apply {
                    text = label
                    setTextColor(textColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    background = roundedRect(bgColor, dp(18), strokeColor, dp(1))
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                    }
                    setOnClickListener {
                        vibrateSubtle(30L)
                        onClick()
                    }
                }
            }

            val rowA = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            // 1. Hold Ongoing & Answer Waiting
            rowA.addView(
                createWaitingChip(
                    "Hold & Answer",
                    NothingColors.CALL_GREEN,
                    NothingColors.CALL_GREEN,
                    NothingColors.BG_BLACK
                ) {
                    CallStateRepository.answerWaitingCallHoldOngoing(this)
                    refreshUiFromState()
                }
            )
            // 2. Merge Both & Answer
            rowA.addView(
                createWaitingChip(
                    "Merge & Answer",
                    NothingColors.CARD_ELEVATED,
                    NothingColors.CALL_GREEN,
                    NothingColors.CALL_GREEN
                ) {
                    CallStateRepository.answerWaitingCallAndMergeBoth(this)
                    refreshUiFromState()
                }
            )
            // 3. End Ongoing & Answer Waiting
            rowA.addView(
                createWaitingChip(
                    "End & Answer",
                    NothingColors.CARD_ELEVATED,
                    0xFF3E3E48.toInt(),
                    NothingColors.TEXT_PRIMARY
                ) {
                    CallStateRepository.answerWaitingCallDeclineOngoing(this)
                    refreshUiFromState()
                }
            )
            waitingCard.addView(rowA)

            val rowB = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
            val isVmMasterEnabled = prefs.getBoolean("voicemail_master_enabled", true)
            if (isVmMasterEnabled) {
                // 4. Send ONLY Incoming Waiting Call to Voicemail (Holds Call 1, plays greeting + records Call 2, then resumes Call 1)
                rowB.addView(
                    createWaitingChip(
                        "● Voicemail",
                        NothingColors.CARD_ELEVATED,
                        NothingColors.ACCENT_YELLOW,
                        NothingColors.ACCENT_YELLOW
                    ) {
                        CallStateRepository.sendWaitingCallOnlyToVoicemail(this)
                        startAiScreeningFlow()
                        refreshUiFromState()
                    }
                )
            }
            // Quick Message Decline for Incoming Waiting Call
            rowB.addView(
                createWaitingChip(
                    "💬 Message",
                    NothingColors.CARD_ELEVATED,
                    0xFF383842.toInt(),
                    NothingColors.TEXT_PRIMARY
                ) {
                    showQuickDeclineMessageDialog()
                }
            )
            // 5. Decline ONLY Incoming Waiting Call (Ongoing Call 1 continues uninterrupted)
            rowB.addView(
                createWaitingChip(
                    "Decline",
                    NothingColors.NOTHING_RED,
                    NothingColors.NOTHING_RED,
                    NothingColors.TEXT_PRIMARY
                ) {
                    CallStateRepository.declineWaitingCallOnly(this)
                    refreshUiFromState()
                }
            )
            waitingCard.addView(rowB)
            multiCallConferenceBar.addView(waitingCard)
            return
        }

        multiCallConferenceBar.orientation = LinearLayout.HORIZONTAL

        fun createPillActionButton(
            label: String,
            iconKind: InCallIconKind,
            bgColor: Int,
            strokeColor: Int,
            textColor: Int,
            onClick: () -> Unit
        ): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = roundedRect(bgColor, dp(22), strokeColor, dp(1))
                setPadding(dp(14), dp(9), dp(14), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                addView(
                    InCallControlIconView(this@InCallActivity, iconKind, textColor).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                            marginEnd = dp(6)
                        }
                    }
                )
                addView(
                    TextView(this@InCallActivity).apply {
                        text = label
                        setTextColor(textColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                setOnClickListener {
                    vibrateSubtle(25L)
                    onClick()
                }
            }
        }

        if (hasMulti) {
            multiCallConferenceBar.addView(
                createPillActionButton(
                    "Swap",
                    InCallIconKind.SWAP,
                    NothingColors.CARD_ELEVATED,
                    0xFF3A3A44.toInt(),
                    NothingColors.TEXT_PRIMARY
                ) {
                    CallStateRepository.swapCalls(this)
                    refreshUiFromState()
                }
            )
            multiCallConferenceBar.addView(
                createPillActionButton(
                    "Merge",
                    InCallIconKind.MERGE,
                    NothingColors.CALL_GREEN,
                    NothingColors.CALL_GREEN,
                    NothingColors.BG_BLACK
                ) {
                    CallStateRepository.mergeCalls(this)
                    refreshUiFromState()
                }
            )
        }

        if (isConf) {
            val participants = CallStateRepository.getConferenceParticipants()
            val count = participants.size.coerceAtLeast(2)
            multiCallConferenceBar.addView(
                createPillActionButton(
                    "Manage Conference ($count)",
                    InCallIconKind.CONFERENCE_MANAGE,
                    NothingColors.CARD_ELEVATED,
                    NothingColors.ACCENT_YELLOW,
                    NothingColors.ACCENT_YELLOW
                ) {
                    showManageConferenceDialog()
                }
            )
        }
    }

    private fun showQuickDeclineMessageDialog() {
        val dialog = android.app.Dialog(this)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = ViewGroup.LayoutParams(dp(330), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(NothingColors.CARD_DARK, dp(26), 0xFF2E2E36.toInt(), dp(1))
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val titleTv = TextView(this).apply {
            text = "Send Message & Decline"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = NothingTypefaces.getNdot55(this@InCallActivity)
            setPadding(dp(4), 0, dp(4), dp(2))
        }
        card.addView(titleTv)

        val subTv = TextView(this).apply {
            text = "Decline call and reply via SMS"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(4), 0, dp(4), dp(16))
        }
        card.addView(subTv)

        val templates = QuickDeclineSmsManager.TEMPLATES
        val targetNumber = CallStateRepository.getIncomingWaitingCall()?.let {
            CallStateRepository.getCallNumber(it)
        }?.ifBlank { null } ?: CallStateRepository.callerNumber

        for (tmpl in templates) {
            val tmplBtn = TextView(this).apply {
                text = tmpl
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                background = roundedRect(0xFF1E1E24.toInt(), dp(14), 0xFF32323A.toInt(), dp(1))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    vibrateSubtle(40L)
                    dialog.dismiss()
                    QuickDeclineSmsManager.sendSmsAndDecline(
                        this@InCallActivity,
                        targetNumber,
                        tmpl
                    ) {
                        if (CallStateRepository.getActiveAndHeldCalls().isNotEmpty()) {
                            refreshUiFromState()
                        } else {
                            finish()
                        }
                    }
                }
            }
            card.addView(tmplBtn)
        }

        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val customInput = EditText(this).apply {
            hint = "Write custom message..."
            setHintTextColor(0xFF707078.toInt())
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundedRect(0xFF18181E.toInt(), dp(14), 0xFF32323A.toInt(), dp(1))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxLines = 3
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        customRow.addView(customInput)

        val sendBtn = TextView(this).apply {
            text = "Send"
            setTextColor(0xFF000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.NOTHING_RED, dp(14), 0, 0)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                val txt = customInput.text.toString().trim()
                if (txt.isBlank()) {
                    Toast.makeText(this@InCallActivity, "Please enter a message", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                vibrateSubtle(40L)
                dialog.dismiss()
                QuickDeclineSmsManager.sendSmsAndDecline(
                    this@InCallActivity,
                    targetNumber,
                    txt
                ) {
                    if (CallStateRepository.getActiveAndHeldCalls().isNotEmpty()) {
                        refreshUiFromState()
                    } else {
                        finish()
                    }
                }
            }
        }
        customRow.addView(sendBtn)
        card.addView(customRow)

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(4))
            setOnClickListener {
                dialog.dismiss()
            }
        }
        card.addView(cancelBtn)

        scroll.addView(card)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun showManageConferenceDialog() {
        val dialog = android.app.Dialog(this)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(0xFF18181A.toInt(), dp(26), 0xFF2E2E34.toInt(), dp(1))
            setPadding(dp(20), dp(20), dp(20), dp(16))
            layoutParams = ViewGroup.LayoutParams(dp(336), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        headerRow.addView(
            TextView(this).apply {
                text = "Conference Participants"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = NothingTypefaces.getNdot55(this@InCallActivity)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        headerRow.addView(
            TextView(this).apply {
                text = "✕"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener { dialog.dismiss() }
            }
        )
        sheet.addView(headerRow)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun rebuildParticipantsList() {
            listContainer.removeAllViews()
            val participants = CallStateRepository.getConferenceParticipants()
            if (participants.isEmpty()) {
                dialog.dismiss()
                return
            }
            for (participantCall in participants) {
                val number = participantCall.details?.handle?.schemeSpecificPart.orEmpty()
                val resolvedName = CallStateRepository.resolveContactName(this, number).ifBlank {
                    participantCall.details?.callerDisplayName?.takeIf { it.isNotBlank() }
                        ?: participantCall.details?.contactDisplayName?.takeIf { it.isNotBlank() }
                        ?: number.ifBlank { "Participant" }
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect(NothingColors.BG_BLACK, dp(18), 0xFF28282E.toInt(), dp(1))
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val avatar = DotMatrixAvatarView(this).apply {
                    setAvatar(resolvedName, false)
                    layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                        marginEnd = dp(10)
                    }
                }
                row.addView(avatar)

                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(
                    TextView(this).apply {
                        text = resolvedName
                        setTextColor(NothingColors.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                if (number.isNotBlank()) {
                    infoCol.addView(
                        TextView(this).apply {
                            text = number
                            setTextColor(NothingColors.TEXT_SECONDARY)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }
                    )
                }
                row.addView(infoCol)

                val splitBtn = TextView(this).apply {
                    text = "⇄ Split"
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.MONOSPACE
                    background = roundedRect(NothingColors.CARD_ELEVATED, dp(14), 0xFF3E3E48.toInt(), dp(1))
                    setPadding(dp(9), dp(6), dp(9), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        vibrateSubtle(35L)
                        try {
                            try { participantCall.splitFromConference() } catch (_: Throwable) { participantCall.disconnect() }
                        } catch (_: Throwable) {}
                        uiHandler.postDelayed({
                            if (dialog.isShowing) {
                                rebuildParticipantsList()
                            }
                            refreshUiFromState()
                        }, 200L)
                    }
                }
                row.addView(splitBtn)

                val cutBtn = TextView(this).apply {
                    text = "✕ Cut"
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    background = roundedRect(NothingColors.NOTHING_RED, dp(14))
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setOnClickListener {
                        vibrateSubtle(35L)
                        CallStateRepository.cutConferenceParticipant(participantCall)
                        uiHandler.postDelayed({
                            if (dialog.isShowing) {
                                rebuildParticipantsList()
                            }
                            refreshUiFromState()
                        }, 200L)
                    }
                }
                row.addView(cutBtn)
                listContainer.addView(row)
            }
        }

        rebuildParticipantsList()
        sheet.addView(listContainer)

        val addMoreBtn = TextView(this).apply {
            text = "+ Add Call to Conference"
            setTextColor(NothingColors.BG_BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CALL_GREEN, dp(18))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                dialog.dismiss()
                showAddCallDialog()
            }
        }
        sheet.addView(addMoreBtn)
        dialog.setContentView(sheet)
        dialog.show()
    }

    private fun showAddCallDialog() {
        val dialog = android.app.Dialog(this)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(0xFF18181A.toInt(), dp(26), 0xFF2E2E34.toInt(), dp(1))
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = ViewGroup.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        headerRow.addView(
            TextView(this).apply {
                text = "Add Call to Conference"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = NothingTypefaces.getNdot55(this@InCallActivity)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        headerRow.addView(
            TextView(this).apply {
                text = "✕"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener { dialog.dismiss() }
            }
        )
        sheet.addView(headerRow)

        val searchInput = EditText(this).apply {
            hint = "Search contact or enter number to call..."
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = roundedRect(NothingColors.BG_BLACK, dp(16), 0xFF32323A.toInt(), dp(1))
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        sheet.addView(searchInput)

        data class QuickContact(val name: String, val number: String)
        val allContacts = mutableListOf<QuickContact>()
        if (CommSmsCache.cachedContacts.isNotEmpty()) {
            allContacts.addAll(CommSmsCache.cachedContacts.map { QuickContact(it.name, it.number) })
        }
        // Lazy-load contacts after UI is built (contactsContainer is captured by renderFilteredContacts below)
        val pendingContactLoad = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

        val contactsScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)).apply {
                bottomMargin = dp(12)
            }
        }
        val contactsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contactsScroll.addView(contactsContainer)
        sheet.addView(contactsScroll)

        fun renderFilteredContacts(query: String) {
            contactsContainer.removeAllViews()
            val q = query.trim().lowercase(Locale.US)
            val filtered = if (q.isEmpty()) {
                allContacts.take(40)
            } else {
                allContacts.filter {
                    it.name.lowercase(Locale.US).contains(q) || it.number.lowercase(Locale.US).contains(q)
                }.take(40)
            }

            if (filtered.isEmpty()) {
                contactsContainer.addView(
                    TextView(this).apply {
                        text = if (q.isNotEmpty()) "Tap 'Call & Add' below to dial $query" else "Enter a phone number above to add call"
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(dp(6), dp(12), dp(6), dp(12))
                    }
                )
                return
            }

            for (c in filtered) {
                val itemRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedRect(NothingColors.BG_BLACK, dp(16), 0xFF25252B.toInt(), dp(1))
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        vibrateSubtle(30L)
                        dialog.dismiss()
                        CallStateRepository.placeRealCall(this@InCallActivity, c.name, c.number)
                        refreshUiFromState()
                    }
                }

                val av = DotMatrixAvatarView(this).apply {
                    setAvatar(c.name, false)
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                        marginEnd = dp(10)
                    }
                }
                itemRow.addView(av)

                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(
                    TextView(this).apply {
                        text = c.name
                        setTextColor(NothingColors.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                col.addView(
                    TextView(this).apply {
                        text = c.number
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                itemRow.addView(col)

                itemRow.addView(
                    TextView(this).apply {
                        text = "+ Call"
                        setTextColor(NothingColors.CALL_GREEN)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.MONOSPACE
                    }
                )
                contactsContainer.addView(itemRow)
            }
        }

        renderFilteredContacts("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderFilteredContacts(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val callAndAddBtn = TextView(this).apply {
            text = "Call & Add"
            setTextColor(NothingColors.BG_BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedRect(NothingColors.CALL_GREEN, dp(22))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val raw = searchInput.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    vibrateSubtle(35L)
                    dialog.dismiss()
                    val matched = allContacts.firstOrNull {
                        it.name.equals(raw, ignoreCase = true) || it.number == raw
                    }
                    if (matched != null) {
                        CallStateRepository.placeRealCall(this@InCallActivity, matched.name, matched.number)
                    } else {
                        CallStateRepository.placeRealCall(this@InCallActivity, raw, raw)
                    }
                    refreshUiFromState()
                } else {
                    Toast.makeText(this@InCallActivity, "Select a contact or enter a number", Toast.LENGTH_SHORT).show()
                }
            }
        }
        sheet.addView(callAndAddBtn)

        dialog.setContentView(sheet)
        dialog.show()
    }

    private fun showAudioRouteSelectorDialog() {
        val dialog = android.app.Dialog(this)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(NothingColors.CARD_DARK, dp(26), 0xFF2E2E32.toInt(), dp(1))
            setPadding(dp(20), dp(20), dp(20), dp(16))
            layoutParams = ViewGroup.LayoutParams(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val titleTv = TextView(this).apply {
            text = "Audio Output"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = NothingTypefaces.getNdot55(this@InCallActivity)
            setPadding(dp(4), 0, dp(4), dp(14))
        }
        sheet.addView(titleTv)

        val currentRoute = CallStateRepository.currentAudioRoute
        val btTitle = CallStateRepository.bluetoothDeviceName.ifBlank { "Bluetooth" }

        data class RouteOption(
            val route: Int,
            val title: String,
            val subtitle: String,
            val iconKind: InCallIconKind
        )

        val options = listOf(
            RouteOption(
                CallAudioState.ROUTE_BLUETOOTH,
                btTitle,
                "Bluetooth Audio",
                InCallIconKind.BLUETOOTH
            ),
            RouteOption(
                CallAudioState.ROUTE_SPEAKER,
                "Speaker",
                "Phone Speakerphone",
                InCallIconKind.SPEAKER
            ),
            RouteOption(
                CallAudioState.ROUTE_EARPIECE,
                "Earpiece",
                "Phone Receiver",
                InCallIconKind.EARPIECE
            )
        )

        for (opt in options) {
            val isSelected = (currentRoute == opt.route) ||
                (opt.route == CallAudioState.ROUTE_SPEAKER && CallStateRepository.isSpeakerOn && currentRoute != CallAudioState.ROUTE_BLUETOOTH)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect(
                    if (isSelected) NothingColors.CARD_ELEVATED else NothingColors.BG_BLACK,
                    dp(18),
                    if (isSelected) NothingColors.CALL_GREEN else 0xFF26262A.toInt(),
                    dp(1)
                )
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    vibrateSubtle(20L)
                    CallStateRepository.setAudioRouteExplicit(this@InCallActivity, opt.route)
                    dialog.dismiss()
                    refreshUiFromState()
                }
            }

            val iconCircle = FrameLayout(this).apply {
                background = ovalRect(
                    if (isSelected) NothingColors.CALL_GREEN else NothingColors.CARD_DARK
                )
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                addView(
                    InCallControlIconView(
                        this@InCallActivity,
                        opt.iconKind,
                        if (isSelected) NothingColors.BG_BLACK else NothingColors.TEXT_PRIMARY
                    ).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                    }
                )
            }
            row.addView(iconCircle)

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                }
            }
            textCol.addView(
                TextView(this).apply {
                    text = opt.title
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            textCol.addView(
                TextView(this).apply {
                    text = opt.subtitle
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
            )
            row.addView(textCol)

            if (isSelected) {
                row.addView(
                    TextView(this).apply {
                        text = "●"
                        setTextColor(NothingColors.CALL_GREEN)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    }
                )
            }
            sheet.addView(row)
        }

        dialog.setContentView(sheet)
        dialog.show()
    }

    private fun createVoidCallerCircleAction(
        label: String,
        iconKind: InCallIconKind,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

            val circle = FrameLayout(this@InCallActivity).apply {
                tag = "action_circle"
                background = ovalRect(NothingColors.CARD_DARK, 0xFF28282C.toInt(), dp(1))
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
                val icon = InCallControlIconView(this@InCallActivity, iconKind, NothingColors.TEXT_PRIMARY).apply {
                    tag = "action_icon"
                    layoutParams = FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER)
                }
                addView(icon)
            }

            val labelTv = TextView(this@InCallActivity).apply {
                tag = "action_label"
                text = label
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                setPadding(0, dp(5), 0, 0)
            }

            addView(circle)
            addView(labelTv)
            setOnClickListener {
                vibrateSubtle(20L)
                onClick()
            }
        }
    }

    private fun updateVoidCallerCircleState(
        container: LinearLayout,
        active: Boolean,
        labelText: String,
        useRedForActive: Boolean = false,
        overrideIconKind: InCallIconKind? = null
    ) {
        val circle = container.findViewWithTag<FrameLayout>("action_circle")
        val icon = container.findViewWithTag<InCallControlIconView>("action_icon")
        val label = container.findViewWithTag<TextView>("action_label")

        val bgColor = when {
            active && useRedForActive -> NothingColors.NOTHING_RED
            active -> NothingColors.TEXT_PRIMARY
            else -> NothingColors.CARD_DARK
        }
        val fgColor = when {
            active && !useRedForActive -> NothingColors.BG_BLACK
            else -> NothingColors.TEXT_PRIMARY
        }

        circle?.background = ovalRect(bgColor, 0xFF2C2C30.toInt(), if (active) 0 else dp(1))
        if (overrideIconKind != null) {
            icon?.setIconKind(overrideIconKind)
        }
        icon?.setIconColor(fgColor)
        label?.text = labelText
        label?.setTextColor(if (active) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)
    }

    private fun toggleSilentStealthRecording() {
        if (StealthCallRecorder.isRecording) {
            val saved = StealthCallRecorder.stopSilentRecording(this, saveToRecordingsList = true)
            if (saved != null) {
                Toast.makeText(
                    this,
                    "Call recording saved (${saved.durationSec}s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            val started = StealthCallRecorder.startSilentRecording(
                this,
                CallStateRepository.callerName,
                CallStateRepository.callerNumber
            )
            if (started) {
                Toast.makeText(
                    this,
                    "Both-sides call recording started",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Unable to access audio for recording",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        refreshUiFromState()
    }

    private fun rebuildLanguageSelectorChips() {
        if (!::langChipContainer.isInitialized) return
        langChipContainer.removeAllViews()

        for (lang in SupportedLanguage.values()) {
            val isSelected = lang == translator.activeTargetLanguage
            val chip = TextView(this).apply {
                text = "${lang.displayName} · ${lang.nativeName}"
                setTextColor(if (isSelected) NothingColors.BG_BLACK else NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                background = roundedRect(
                    if (isSelected) NothingColors.TEXT_PRIMARY else NothingColors.CARD_ELEVATED,
                    dp(14)
                )
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    translator.activeTargetLanguage = lang
                    rebuildLanguageSelectorChips()
                    if (::pttHoldBtn.isInitialized) {
                        pttHoldBtn.text = "HOLD TO SPEAK ENGLISH -> ${lang.displayName.uppercase(Locale.US)}"
                    }
                    if (::pttQuickInput.isInitialized) {
                        pttQuickInput.hint = "Type English to speak in ${lang.displayName}..."
                    }
                    if (::translateStatusText.isInitialized) {
                        translateStatusText.text = "Hold physical Essential Key or button below to speak English -> ${lang.displayName}"
                    }
                }
            }
            langChipContainer.addView(chip)
        }
    }

    private fun renderTranslationFeed() {
        if (!::translationFeedContainer.isInitialized) return
        translationFeedContainer.removeAllViews()

        if (translationEntries.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No live captions yet. Tap 'LISTEN CALLER' or hold the Essential Key to translate your voice."
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            translationFeedContainer.addView(emptyTv)
            return
        }

        for (entry in translationEntries) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bg = if (entry.isEssentialKeyPtt) NothingColors.CARD_ELEVATED else NothingColors.CARD_DARK
                val stroke = if (entry.isEssentialKeyPtt) NothingColors.NOTHING_RED else NothingColors.CALL_GREEN
                background = roundedRect(bg, dp(12), stroke, dp(1))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }

            val badge = TextView(this).apply {
                text = if (entry.isEssentialKeyPtt) {
                    "YOU (${entry.sourceLang.displayName} -> ${entry.targetLang.displayName})"
                } else {
                    "CALLER (${entry.sourceLang.displayName} -> English)"
                }
                setTextColor(if (entry.isEssentialKeyPtt) NothingColors.NOTHING_RED else NothingColors.CALL_GREEN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.MONOSPACE
            }

            val linePrimary = TextView(this).apply {
                text = entry.translatedText
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, 0)
            }

            val lineSecondary = TextView(this).apply {
                text = entry.originalText
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(2), 0, 0)
            }

            card.addView(badge)
            card.addView(linePrimary)
            if (!entry.translatedText.equals(entry.originalText, ignoreCase = true)) {
                card.addView(lineSecondary)
            }
            translationFeedContainer.addView(card)
        }

        translationScroll.post {
            translationScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun renderAiScreeningMessages() {
        if (!::aiChatContainer.isInitialized) return
        aiChatContainer.removeAllViews()

        for (msg in aiMessages) {
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bgColor = if (msg.isAiOrUser) NothingColors.CARD_ELEVATED else NothingColors.CARD_DARK
                background = roundedRect(bgColor, dp(12))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }

            val senderLabel = TextView(this).apply {
                text = "${msg.sender.uppercase(Locale.US)} · ${msg.timestamp}"
                setTextColor(if (msg.isAiOrUser) NothingColors.ACCENT_YELLOW else NothingColors.CALL_GREEN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.MONOSPACE
            }

            val nativeLine = TextView(this).apply {
                text = msg.originalText
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, 0)
            }

            bubble.addView(senderLabel)
            bubble.addView(nativeLine)
            if (!msg.originalText.equals(msg.translatedEnglishText, ignoreCase = true)) {
                val englishLine = TextView(this).apply {
                    text = "EN: ${msg.translatedEnglishText}"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(0, dp(2), 0, 0)
                }
                bubble.addView(englishLine)
            }
            aiChatContainer.addView(bubble)
        }

        aiChatScroll.post {
            aiChatScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun refreshUiFromState() {
        if (!::callerNameText.isInitialized) return

        if (CallStateRepository.isAiScreeningMode && !CallStateRepository.hasPlayedVoicemailGreetingForCurrentCall) {
            startAiScreeningFlow()
            return
        }

        CallStateRepository.syncTopLevelCallReferences(this)

        val displayTitle = CallStateRepository.callerName.ifBlank {
            CallStateRepository.callerNumber.ifBlank { "Unknown" }
        }
        callerNameText.text = displayTitle
        callerNumberText.text = if (CallStateRepository.callerNumber.isNotBlank() &&
            CallStateRepository.callerNumber != displayTitle
        ) {
            CallStateRepository.callerNumber
        } else {
            "Mobile"
        }
        largeAvatarView.setAvatar(displayTitle, false)

        // Secondary Call Status Banner at Top when 2+ calls are active/held
        if (CallStateRepository.hasMultipleTopLevelCalls()) {
            val topCalls = CallStateRepository.getActiveAndHeldCalls()
            val otherCall = topCalls.firstOrNull { it != CallStateRepository.activeTelecomCall }
                ?: CallStateRepository.secondaryTelecomCall
            if (otherCall != null) {
                val otherName = CallStateRepository.getCallDisplayName(this, otherCall)
                secondaryCallBannerText.visibility = View.VISIBLE
                secondaryCallBannerText.text = if (otherCall.state == Call.STATE_RINGING) {
                    "Incoming: $otherName  ·  Tap to Answer"
                } else {
                    "On Hold: $otherName  ·  Tap to Swap"
                }
            } else {
                secondaryCallBannerText.visibility = View.GONE
            }
        } else {
            secondaryCallBannerText.visibility = View.GONE
        }

        val state = CallStateRepository.getCurrentCallState()
        val voiceBadge = CallStateRepository.getVoiceTechnologyBadge(this, CallStateRepository.activeTelecomCall)
        if (voiceBadge.isNotBlank() && ::voiceTechBadgeText.isInitialized) {
            voiceTechBadgeText.text = voiceBadge
            voiceTechBadgeText.visibility = View.VISIBLE
        } else if (::voiceTechBadgeText.isInitialized) {
            voiceTechBadgeText.visibility = View.GONE
        }
        val isRinging = state == Call.STATE_RINGING &&
            !CallStateRepository.isAiScreeningMode &&
            !CallStateRepository.hasMultipleTopLevelCalls()

        centerFrame.visibility = if (isRinging) View.GONE else View.VISIBLE
        incomingControlsContainer.visibility = if (isRinging) View.VISIBLE else View.GONE
        if (isRinging) {
            val prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
            val isVmMasterEnabled = prefs.getBoolean("voicemail_master_enabled", true)
            screenVoicemailPillRef?.visibility = if (isVmMasterEnabled) View.VISIBLE else View.GONE
        }
        activeControlsContainer.visibility = if (isRinging) View.GONE else View.VISIBLE

        if (CallStateRepository.isAiScreeningMode && centerMode == CenterPanelMode.AVATAR) {
            centerMode = CenterPanelMode.AI_SCREEN
            if (aiMessages.isEmpty()) {
                val exactGreeting = "The user is busy. Please record after the beep, or you can hang up."
                aiMessages.add(
                    AiScreenMessage(
                        id = System.currentTimeMillis(),
                        sender = "VOICEMAIL GREETING",
                        originalText = exactGreeting,
                        translatedEnglishText = exactGreeting,
                        language = SupportedLanguage.ENGLISH,
                        timestamp = SimpleDateFormat("hh:mm a", Locale.US).format(Date()),
                        isAiOrUser = true
                    )
                )
                renderAiScreeningMessages()
            }
        }

        if (CallStateRepository.isAiScreeningMode && ::voicemailPhaseBadgeText.isInitialized) {
            if (CallStateRepository.isVoicemailGreetingPlaying) {
                voicemailPhaseBadgeText.text = "PLAYING GREETING"
                voicemailPhaseBadgeText.setTextColor(NothingColors.ACCENT_YELLOW)
                voicemailSubtitleText.text = "Playing deep male greeting + beep to caller (mic unmuted)..."
            } else {
                voicemailPhaseBadgeText.text = "MIC MUTED · REC"
                voicemailPhaseBadgeText.setTextColor(NothingColors.NOTHING_RED)
                voicemailSubtitleText.text = "Your microphone is muted. Recording caller's voicemail until call ends..."
            }
        }

        if (lastRenderedCenterMode != centerMode) {
            lastRenderedCenterMode = centerMode
            val views = listOf(
                CenterPanelMode.AVATAR to largeAvatarContainer,
                CenterPanelMode.KEYPAD to keypadCard,
                CenterPanelMode.TRANSLATE to translateCard,
                CenterPanelMode.AI_SCREEN to aiScreenCard
            )
            for ((mode, v) in views) {
                if (mode == centerMode) {
                    v.visibility = View.VISIBLE
                    v.alpha = 0f
                    v.scaleX = 0.96f
                    v.scaleY = 0.96f
                    v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150L).start()
                } else {
                    v.visibility = View.GONE
                }
            }
        } else {
            largeAvatarContainer.visibility = if (centerMode == CenterPanelMode.AVATAR) View.VISIBLE else View.GONE
            keypadCard.visibility = if (centerMode == CenterPanelMode.KEYPAD) View.VISIBLE else View.GONE
            translateCard.visibility = if (centerMode == CenterPanelMode.TRANSLATE) View.VISIBLE else View.GONE
            aiScreenCard.visibility = if (centerMode == CenterPanelMode.AI_SCREEN) View.VISIBLE else View.GONE
        }

        refreshMultiCallAndConferenceBar()

        updateVoidCallerCircleState(
            btnMute,
            CallStateRepository.isMuted,
            if (CallStateRepository.isMuted) "Muted" else "Mute"
        )
        updateVoidCallerCircleState(
            btnKeypad,
            centerMode == CenterPanelMode.KEYPAD,
            "Keypad"
        )

        val btAvailable = CallStateRepository.isBluetoothAvailable(this)
        val currentRoute = CallStateRepository.currentAudioRoute
        if (btAvailable) {
            val routeLabel = when (currentRoute) {
                CallAudioState.ROUTE_BLUETOOTH -> "Bluetooth"
                CallAudioState.ROUTE_SPEAKER -> "Speaker"
                else -> "Earpiece"
            }
            val routeActive = (currentRoute == CallAudioState.ROUTE_BLUETOOTH || currentRoute == CallAudioState.ROUTE_SPEAKER)
            updateVoidCallerCircleState(
                btnSpeaker,
                routeActive,
                routeLabel,
                overrideIconKind = InCallIconKind.BLUETOOTH
            )
        } else {
            updateVoidCallerCircleState(
                btnSpeaker,
                CallStateRepository.isSpeakerOn,
                "Speaker",
                overrideIconKind = InCallIconKind.SPEAKER
            )
        }

        updateVoidCallerCircleState(
            btnAddCall,
            false,
            "Add Call"
        )
        updateVoidCallerCircleState(
            btnHold,
            CallStateRepository.isOnHold,
            if (CallStateRepository.isOnHold) "On Hold" else "Hold"
        )
        updateVoidCallerCircleState(
            btnRecord,
            StealthCallRecorder.isRecording,
            if (StealthCallRecorder.isRecording) "Recording" else "Record",
            useRedForActive = true
        )
        updateVoidCallerCircleState(
            btnTranslate,
            centerMode == CenterPanelMode.TRANSLATE,
            "Translate"
        )

        updateProximitySensor()
        updateCallStatusAndTimers()
    }

    private fun updateCallStatusAndTimers() {
        val state = CallStateRepository.getCurrentCallState()
        val startMs = CallStateRepository.callStartTimeMs

        val statusLabel = when {
            state == Call.STATE_RINGING && !CallStateRepository.isAiScreeningMode && !CallStateRepository.hasMultipleTopLevelCalls() -> "Incoming call"
            CallStateRepository.isAiScreeningMode -> {
                val sec = if (startMs > 0L) max(0L, (System.currentTimeMillis() - startMs) / 1000L) else 0L
                if (CallStateRepository.isVoicemailGreetingPlaying) {
                    String.format(Locale.US, "Voicemail Greeting · %02d:%02d", sec / 60L, sec % 60L)
                } else {
                    String.format(Locale.US, "Voicemail Recording (Mic Muted) · %02d:%02d", sec / 60L, sec % 60L)
                }
            }
            CallStateRepository.isRemotelyHeld -> "Caller put you on hold"
            CallStateRepository.isOnHold -> "Call on hold"
            state == Call.STATE_DIALING || state == Call.STATE_CONNECTING -> "Calling..."
            state == Call.STATE_ACTIVE || startMs > 0L -> {
                val effectiveStartMs = if (startMs > 0L) {
                    startMs
                } else {
                    val conn = CallStateRepository.activeTelecomCall?.details?.connectTimeMillis ?: 0L
                    if (conn > 0L) {
                        CallStateRepository.callStartTimeMs = conn
                        conn
                    } else {
                        val now = System.currentTimeMillis()
                        CallStateRepository.callStartTimeMs = now
                        now
                    }
                }
                val sec = max(0L, (System.currentTimeMillis() - effectiveStartMs) / 1000L)
                if (CallStateRepository.isConferenceActive()) {
                    String.format(Locale.US, "Conference · %02d:%02d  ·  HD", sec / 60L, sec % 60L)
                } else {
                    String.format(Locale.US, "%02d:%02d  ·  HD", sec / 60L, sec % 60L)
                }
            }
            else -> "Connecting..."
        }
        callStateText.text = statusLabel

        if (CallStateRepository.isRemotelyHeld) {
            holdBadgeText.visibility = View.VISIBLE
            holdBadgeText.text = "⏸ CALLER PUT YOU ON HOLD"
        } else if (CallStateRepository.isOnHold) {
            holdBadgeText.visibility = View.VISIBLE
            holdBadgeText.text = "⏸ CALL ON HOLD"
        } else {
            holdBadgeText.visibility = View.GONE
        }

        if (StealthCallRecorder.isRecording) {
            StealthCallRecorder.pollAmplitude()
            val recSec = max(0L, (System.currentTimeMillis() - StealthCallRecorder.currentRecordingStartMs) / 1000L)
            recBadgeText.visibility = View.VISIBLE
            recBadgeText.text = String.format(Locale.US, "● REC %02d:%02d", recSec / 60L, recSec % 60L)
        } else {
            recBadgeText.visibility = View.GONE
        }
    }

    private enum class InCallIconKind {
        MUTE, KEYPAD, SPEAKER, BLUETOOTH, EARPIECE, HOLD, RECORD, TRANSLATE,
        ADD_CALL, SWAP, MERGE, CONFERENCE_MANAGE, END_CALL, ANSWER_CALL
    }

    private class InCallControlIconView(
        context: Context,
        private var kind: InCallIconKind,
        initialColor: Int
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = initialColor
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 2.0f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = initialColor
            style = Paint.Style.FILL
        }

        fun setIconKind(newKind: InCallIconKind) {
            if (kind != newKind) {
                kind = newKind
                invalidate()
            }
        }

        fun setIconColor(c: Int) {
            strokePaint.color = c
            fillPaint.color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            when (kind) {
                InCallIconKind.MUTE -> {
                    val rect = RectF(w * 0.36f, h * 0.16f, w * 0.64f, h * 0.56f)
                    canvas.drawRoundRect(rect, w * 0.14f, w * 0.14f, strokePaint)
                    val arcRect = RectF(w * 0.24f, h * 0.30f, w * 0.76f, h * 0.72f)
                    canvas.drawArc(arcRect, 0f, 180f, false, strokePaint)
                    canvas.drawLine(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.86f, strokePaint)
                    canvas.drawLine(w * 0.34f, h * 0.86f, w * 0.66f, h * 0.86f, strokePaint)
                }
                InCallIconKind.KEYPAD -> {
                    val r = (w * 0.08f).coerceAtLeast(2f)
                    val cols = floatArrayOf(w * 0.24f, w * 0.50f, w * 0.76f)
                    val rows = floatArrayOf(h * 0.18f, h * 0.40f, h * 0.62f, h * 0.84f)
                    for (ri in 0..2) {
                        for (ci in 0..2) {
                            canvas.drawCircle(cols[ci], rows[ri], r, fillPaint)
                        }
                    }
                    canvas.drawCircle(cols[1], rows[3], r, fillPaint)
                }
                InCallIconKind.SPEAKER -> {
                    val path = Path().apply {
                        moveTo(w * 0.20f, h * 0.38f)
                        lineTo(w * 0.36f, h * 0.38f)
                        lineTo(w * 0.54f, h * 0.22f)
                        lineTo(w * 0.54f, h * 0.78f)
                        lineTo(w * 0.36f, h * 0.62f)
                        lineTo(w * 0.20f, h * 0.62f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                    val wave1 = RectF(w * 0.46f, h * 0.32f, w * 0.72f, h * 0.68f)
                    canvas.drawArc(wave1, -45f, 90f, false, strokePaint)
                    val wave2 = RectF(w * 0.38f, h * 0.20f, w * 0.86f, h * 0.80f)
                    canvas.drawArc(wave2, -45f, 90f, false, strokePaint)
                }
                InCallIconKind.BLUETOOTH -> {
                    val path = Path().apply {
                        moveTo(w * 0.28f, h * 0.28f)
                        lineTo(w * 0.72f, h * 0.72f)
                        lineTo(w * 0.50f, h * 0.88f)
                        lineTo(w * 0.50f, h * 0.12f)
                        lineTo(w * 0.72f, h * 0.28f)
                        lineTo(w * 0.28f, h * 0.72f)
                    }
                    canvas.drawPath(path, strokePaint)
                }
                InCallIconKind.EARPIECE -> {
                    val path = Path().apply {
                        moveTo(w * 0.30f, h * 0.24f)
                        quadTo(w * 0.22f, h * 0.50f, w * 0.50f, h * 0.76f)
                        quadTo(w * 0.68f, h * 0.84f, w * 0.76f, h * 0.72f)
                        lineTo(w * 0.64f, h * 0.58f)
                        lineTo(w * 0.54f, h * 0.66f)
                        quadTo(w * 0.40f, h * 0.54f, w * 0.36f, h * 0.42f)
                        lineTo(w * 0.46f, h * 0.32f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                }
                InCallIconKind.HOLD -> {
                    canvas.drawLine(w * 0.36f, h * 0.24f, w * 0.36f, h * 0.76f, strokePaint)
                    canvas.drawLine(w * 0.64f, h * 0.24f, w * 0.64f, h * 0.76f, strokePaint)
                }
                InCallIconKind.RECORD -> {
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.34f, strokePaint)
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.16f, fillPaint)
                }
                InCallIconKind.TRANSLATE -> {
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.36f, strokePaint)
                    canvas.drawLine(w * 0.14f, h * 0.5f, w * 0.86f, h * 0.5f, strokePaint)
                    val oval = RectF(w * 0.32f, h * 0.14f, w * 0.68f, h * 0.86f)
                    canvas.drawOval(oval, strokePaint)
                }
                InCallIconKind.ADD_CALL -> {
                    canvas.drawLine(w * 0.50f, h * 0.20f, w * 0.50f, h * 0.80f, strokePaint)
                    canvas.drawLine(w * 0.20f, h * 0.50f, w * 0.80f, h * 0.50f, strokePaint)
                }
                InCallIconKind.SWAP -> {
                    // Top arrow pointing right
                    canvas.drawLine(w * 0.18f, h * 0.34f, w * 0.82f, h * 0.34f, strokePaint)
                    canvas.drawLine(w * 0.64f, h * 0.18f, w * 0.82f, h * 0.34f, strokePaint)
                    canvas.drawLine(w * 0.64f, h * 0.50f, w * 0.82f, h * 0.34f, strokePaint)
                    // Bottom arrow pointing left
                    canvas.drawLine(w * 0.82f, h * 0.68f, w * 0.18f, h * 0.68f, strokePaint)
                    canvas.drawLine(w * 0.36f, h * 0.52f, w * 0.18f, h * 0.68f, strokePaint)
                    canvas.drawLine(w * 0.36f, h * 0.84f, w * 0.18f, h * 0.68f, strokePaint)
                }
                InCallIconKind.MERGE -> {
                    // Two branches merging into top arrow
                    canvas.drawLine(w * 0.50f, h * 0.16f, w * 0.50f, h * 0.54f, strokePaint)
                    canvas.drawLine(w * 0.32f, h * 0.34f, w * 0.50f, h * 0.16f, strokePaint)
                    canvas.drawLine(w * 0.68f, h * 0.34f, w * 0.50f, h * 0.16f, strokePaint)
                    canvas.drawLine(w * 0.22f, h * 0.84f, w * 0.50f, h * 0.54f, strokePaint)
                    canvas.drawLine(w * 0.78f, h * 0.84f, w * 0.50f, h * 0.54f, strokePaint)
                }
                InCallIconKind.CONFERENCE_MANAGE -> {
                    // Left & Right user heads + shoulders
                    canvas.drawCircle(w * 0.34f, h * 0.34f, w * 0.14f, strokePaint)
                    canvas.drawCircle(w * 0.68f, h * 0.34f, w * 0.12f, strokePaint)
                    val arc1 = RectF(w * 0.12f, h * 0.54f, w * 0.56f, h * 0.88f)
                    canvas.drawArc(arc1, 180f, 180f, false, strokePaint)
                    val arc2 = RectF(w * 0.48f, h * 0.56f, w * 0.88f, h * 0.88f)
                    canvas.drawArc(arc2, 180f, 180f, false, strokePaint)
                }
                InCallIconKind.ANSWER_CALL -> {
                    val path = Path().apply {
                        moveTo(w * 0.22f, h * 0.26f)
                        quadTo(w * 0.18f, h * 0.52f, w * 0.48f, h * 0.76f)
                        quadTo(w * 0.68f, h * 0.86f, w * 0.80f, h * 0.74f)
                        lineTo(w * 0.68f, h * 0.58f)
                        lineTo(w * 0.56f, h * 0.66f)
                        quadTo(w * 0.40f, h * 0.54f, w * 0.34f, h * 0.42f)
                        lineTo(w * 0.44f, h * 0.32f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                }
                InCallIconKind.END_CALL -> {
                    canvas.save()
                    canvas.rotate(135f, w * 0.5f, h * 0.5f)
                    val path = Path().apply {
                        moveTo(w * 0.22f, h * 0.26f)
                        quadTo(w * 0.18f, h * 0.52f, w * 0.48f, h * 0.76f)
                        quadTo(w * 0.68f, h * 0.86f, w * 0.80f, h * 0.74f)
                        lineTo(w * 0.68f, h * 0.58f)
                        lineTo(w * 0.56f, h * 0.66f)
                        quadTo(w * 0.40f, h * 0.54f, w * 0.34f, h * 0.42f)
                        lineTo(w * 0.44f, h * 0.32f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                    canvas.restore()
                }
            }
        }
    }

    private fun vibrateSubtle(durationMs: Long) {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(durationMs)
            }
        } catch (_: Exception) {}
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun roundedRect(
        fillColor: Int,
        cornerRadiusPx: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx.toFloat()
            setColor(fillColor)
            if (strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }

    private fun ovalRect(
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            if (strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }
}

class NothingCallCaptureAccessibilityService : android.accessibilityservice.AccessibilityService() {
    companion object {
        @Volatile
        var instance: NothingCallCaptureAccessibilityService? = null
            private set
    }

    private var lastPowerKeyTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        StatusBarCallChipManager.onAccessibilityServiceConnected(this)
    }

    override fun onDestroy() {
        if (instance == this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // Minimal AccessibilityService solely to register tech.nothing.dialer in AudioPolicyService's
        // Accessibility UIDs list so VOICE_RECOGNITION AudioRecord is permitted during AUDIO_MODE_IN_CALL.
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val kc = event.keyCode
        val action = event.action
        val state = CallStateRepository.getCurrentCallState()
        val isRinging = state == Call.STATE_RINGING || CallStateRepository.getIncomingWaitingCall() != null
        val isCallActiveOrRinging = isRinging || state == Call.STATE_ACTIVE || state == Call.STATE_DIALING || CallStateRepository.isCallActive

        // 1. Any volume button silences the ringing call (ignore call)
        if (action == KeyEvent.ACTION_DOWN && (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE)) {
            if (isRinging) {
                InCallAudioRoutingManager.silenceRingerForCurrentCall(this)
                return true
            }
        }

        // 2. Power button double-press cuts the call (active or ringing)
        if (action == KeyEvent.ACTION_DOWN && kc == KeyEvent.KEYCODE_POWER && isCallActiveOrRinging) {
            val now = SystemClock.uptimeMillis()
            val diff = now - lastPowerKeyTime
            lastPowerKeyTime = now
            if (diff in 50L..750L) {
                // Double press of power button confirmed! Cut the call!
                val call = CallStateRepository.activeTelecomCall ?: CallStateRepository.getConferenceCall()
                call?.disconnect()
                CallStateRepository.endCall(this)
                return true
            }
        }

        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {}
}

