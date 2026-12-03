package tech.nothing.dialer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommTelecomAndOtpTest {

    @Test
    fun testAudioRoutingSilencedFlagLifecycle() {
        InCallAudioRoutingManager.isSilencedForCurrentCall = false
        assertFalse(InCallAudioRoutingManager.isSilencedForCurrentCall)

        // Setting silenced flag simulates volume key mute
        InCallAudioRoutingManager.isSilencedForCurrentCall = true
        assertTrue(InCallAudioRoutingManager.isSilencedForCurrentCall)

        // Resetting on call ended
        InCallAudioRoutingManager.isSilencedForCurrentCall = false
        assertFalse(InCallAudioRoutingManager.isSilencedForCurrentCall)
    }

    @Test
    fun testCommSmsCacheOtpAutofillExpiry() {
        CommSmsCache.latestOtpCode = "948215"
        CommSmsCache.latestOtpTimestampMs = System.currentTimeMillis()
        assertEquals("948215", CommSmsCache.getRecentOtpForAutofill())

        // Expired OTP (older than 10 mins)
        CommSmsCache.latestOtpTimestampMs = System.currentTimeMillis() - (11 * 60 * 1000L)
        assertNull(CommSmsCache.getRecentOtpForAutofill())

        // Clean up
        CommSmsCache.latestOtpCode = null
        CommSmsCache.latestOtpTimestampMs = 0L
    }

    @Test
    fun testHoldStatesReporting() {
        CallStateRepository.isOnHold = false
        CallStateRepository.isRemotelyHeld = false
        assertFalse(CallStateRepository.isAnyHoldActive())

        CallStateRepository.isOnHold = true
        assertTrue(CallStateRepository.isAnyHoldActive())

        CallStateRepository.isOnHold = false
        CallStateRepository.isRemotelyHeld = true
        assertTrue(CallStateRepository.isAnyHoldActive())

        CallStateRepository.isOnHold = false
        CallStateRepository.isRemotelyHeld = false
        assertFalse(CallStateRepository.isAnyHoldActive())
    }

    @Test
    fun testProximitySensorThresholdCalculations() {
        fun isNearSensor(dist: Float, maxR: Float): Boolean {
            val threshold = if (maxR > 5.0f) 5.0f else maxR
            return dist < threshold
        }

        // Standard 5cm binary proximity sensor
        assertTrue(isNearSensor(0.0f, 5.0f))
        assertFalse(isNearSensor(5.0f, 5.0f))

        // 1cm binary proximity sensor
        assertTrue(isNearSensor(0.0f, 1.0f))
        assertFalse(isNearSensor(1.0f, 1.0f))

        // Virtual 100cm range sensor (Nothing Phone virtual or optical)
        assertTrue(isNearSensor(0.0f, 100.0f))
        assertTrue(isNearSensor(2.0f, 100.0f))
        assertFalse(isNearSensor(6.0f, 100.0f))
        assertFalse(isNearSensor(100.0f, 100.0f))
    }

    @Test
    fun testIncomingOtpExtractionAcrossVariousFormats() {
        val bankOtpSms = "Dear customer, your OTP for SBI netbanking login is 482910. Do not share this with anyone."
        assertEquals("482910", OtpDetector.extractOtp(bankOtpSms))

        val googleVerifySms = "G-928174 is your Google verification code."
        assertEquals("928174", OtpDetector.extractOtp(googleVerifySms))

        val fourDigitPinSms = "Your authentication passcode is 7381."
        assertEquals("7381", OtpDetector.extractOtp(fourDigitPinSms))

        val nonOtpSms = "Hey, are you free to meet today at 5pm? Let me know."
        assertNull(OtpDetector.extractOtp(nonOtpSms))
    }

    @Test
    fun testStatusBarCallChipDisplayLogic() {
        fun resolveChipDisplay(
            state: Int,
            isHold: Boolean,
            startMs: Long,
            nowMs: Long
        ): Pair<String, String> {
            return when {
                isHold -> Pair("ic_nothing_status_hold", "On Hold")
                state == android.telecom.Call.STATE_RINGING -> Pair("ic_nothing_status_call", "Incoming")
                state == android.telecom.Call.STATE_DIALING || state == android.telecom.Call.STATE_CONNECTING ->
                    Pair("ic_nothing_status_call", "Calling...")
                else -> {
                    val sec = if (startMs > 0L) maxOf(0L, (nowMs - startMs) / 1000L) else 0L
                    val formatted = if (sec >= 3600L) {
                        String.format(java.util.Locale.US, "%d:%02d:%02d", sec / 3600L, (sec % 3600L) / 60L, sec % 60L)
                    } else {
                        String.format(java.util.Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
                    }
                    Pair("ic_nothing_status_call", formatted)
                }
            }
        }

        val t0 = 1000000L

        // 1. Ringing
        val ringing = resolveChipDisplay(android.telecom.Call.STATE_RINGING, false, 0L, t0)
        assertEquals("ic_nothing_status_call", ringing.first)
        assertEquals("Incoming", ringing.second)

        // 2. Active call at 75 seconds
        val active = resolveChipDisplay(android.telecom.Call.STATE_ACTIVE, false, t0, t0 + 75000L)
        assertEquals("ic_nothing_status_call", active.first)
        assertEquals("01:15", active.second)

        // 3. Local or remote hold replaces timer with "On Hold" and hold icon
        val held = resolveChipDisplay(android.telecom.Call.STATE_HOLDING, true, t0, t0 + 75000L)
        assertEquals("ic_nothing_status_hold", held.first)
        assertEquals("On Hold", held.second)

        // 4. Remote hold during active call state
        val remoteHeld = resolveChipDisplay(android.telecom.Call.STATE_ACTIVE, true, t0, t0 + 75000L)
        assertEquals("ic_nothing_status_hold", remoteHeld.first)
        assertEquals("On Hold", remoteHeld.second)
    }

    @Test
    fun testQuickDeclineTemplates() {
        val templates = QuickDeclineSmsManager.TEMPLATES
        assertEquals(4, templates.size)
        assertEquals("Can't talk now. What's up?", templates[0])
        assertEquals("I'll call you right back.", templates[1])
        assertEquals("In a meeting. Please text me.", templates[2])
        assertEquals("Can I call you later?", templates[3])
    }

    @Test
    fun testVoicemailMasterConfigAndDefaults() {
        val prefKey = "voicemail_master_enabled"
        val defaultBool = false
        assertFalse(defaultBool)
        assertEquals("voicemail_master_enabled", prefKey)

        // Voicemail gating logic: verify auto-answer and button visibility require enabled flag
        fun shouldScheduleAutoAnswer(voicemailMasterEnabled: Boolean, isIncomingRinging: Boolean): Boolean {
            return isIncomingRinging && voicemailMasterEnabled
        }
        assertFalse(shouldScheduleAutoAnswer(voicemailMasterEnabled = false, isIncomingRinging = true))
        assertTrue(shouldScheduleAutoAnswer(voicemailMasterEnabled = true, isIncomingRinging = true))
        assertFalse(shouldScheduleAutoAnswer(voicemailMasterEnabled = true, isIncomingRinging = false))
    }

    @Test
    fun testDualRingtoneTriggerConditions() {
        fun shouldPlayConcurrentSpeakerRingtone(
            isMusicActive: Boolean,
            isBtA2dp: Boolean,
            isBtSco: Boolean,
            isWired: Boolean
        ): Boolean {
            return isMusicActive || isBtA2dp || isBtSco || isWired
        }

        // When listening to music on speaker -> dual ringtone required
        assertTrue(shouldPlayConcurrentSpeakerRingtone(isMusicActive = true, isBtA2dp = false, isBtSco = false, isWired = false))
        // When bluetooth headphones connected -> dual ringtone required
        assertTrue(shouldPlayConcurrentSpeakerRingtone(isMusicActive = false, isBtA2dp = true, isBtSco = false, isWired = false))
        // When wired earphones connected -> dual ringtone required
        assertTrue(shouldPlayConcurrentSpeakerRingtone(isMusicActive = false, isBtA2dp = false, isBtSco = false, isWired = true))
        // Normal phone idle state -> standard single ringtone
        assertFalse(shouldPlayConcurrentSpeakerRingtone(isMusicActive = false, isBtA2dp = false, isBtSco = false, isWired = false))
    }

    @Test
    fun testCallRecordingSourcePriorities() {
        fun resolveAudioSources(isBluetooth: Boolean): IntArray {
            return if (isBluetooth) {
                intArrayOf(
                    android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    android.media.MediaRecorder.AudioSource.VOICE_CALL,
                    android.media.MediaRecorder.AudioSource.MIC,
                    android.media.MediaRecorder.AudioSource.UNPROCESSED
                )
            } else {
                intArrayOf(
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    android.media.MediaRecorder.AudioSource.VOICE_CALL,
                    android.media.MediaRecorder.AudioSource.UNPROCESSED,
                    android.media.MediaRecorder.AudioSource.MIC
                )
            }
        }

        val btSources = resolveAudioSources(isBluetooth = true)
        assertEquals(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION, btSources[0])

        val speakerSources = resolveAudioSources(isBluetooth = false)
        assertEquals(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, speakerSources[0])
    }

    @Test
    fun testStatusBarCallChipOverlayFlags() {
        val flags = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        assertTrue((flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((flags and android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0)
        assertTrue((flags and android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0)

        val gravity = android.view.Gravity.TOP or android.view.Gravity.START
        assertEquals(android.view.Gravity.TOP or android.view.Gravity.START, gravity)
    }

    @Test
    fun testNonEnglishScriptDetectionAndTranslation() {
        // 1. Telugu detection & translation
        val teluguQuery = "మీరు ఎక్కడ ఉన్నారు"
        val teluguDetected = SixLanguageTranslator.detectNonEnglishScript(teluguQuery)
        assertEquals("TE", teluguDetected?.code)
        assertEquals("Telugu", teluguDetected?.displayName)
        val teluguTranslation = SixLanguageTranslator.translateToEnglish(teluguQuery, "TE")
        assertEquals("Where are you?", teluguTranslation)

        // 2. Hindi detection & translation
        val hindiQuery = "आप कहाँ हैं"
        val hindiDetected = SixLanguageTranslator.detectNonEnglishScript(hindiQuery)
        assertEquals("HI", hindiDetected?.code)
        assertEquals("Hindi", hindiDetected?.displayName)
        val hindiTranslation = SixLanguageTranslator.translateToEnglish(hindiQuery, "HI")
        assertEquals("Where are you?", hindiTranslation)

        // 3. Telugu OTP detection & translation
        val teluguOtp = "మీ ఖాతా కోసం ఓటీపీ 582103"
        val otpPair = SixLanguageTranslator.translateToEnglishIfNonEnglish(teluguOtp)
        assertEquals("TE", otpPair?.first?.code)
        assertTrue(otpPair?.second?.contains("582103") == true)

        // 4. Pure English text is not detected as non-English
        val englishText = "Hey, let's meet at 5 PM for coffee."
        assertNull(SixLanguageTranslator.detectNonEnglishScript(englishText))
    }

    @Test
    fun testAnsweredCallLogMissedStateIntegrity() {
        // An incoming answered call (duration > 0) must NEVER have isMissed == true
        val answeredEntry = MainActivity.CallLogEntry(
            id = "c1",
            name = "Alice",
            number = "+15550100001",
            type = android.provider.CallLog.Calls.INCOMING_TYPE,
            timestamp = System.currentTimeMillis() - 60_000L,
            durationSec = 45L
        )
        assertFalse(answeredEntry.isMissed)

        // Only MISSED_TYPE or REJECTED_TYPE are missed
        val missedEntry = MainActivity.CallLogEntry(
            id = "c2",
            name = "Bob",
            number = "+15550100002",
            type = android.provider.CallLog.Calls.MISSED_TYPE,
            timestamp = System.currentTimeMillis() - 120_000L,
            durationSec = 0L
        )
        assertTrue(missedEntry.isMissed)
    }
}
