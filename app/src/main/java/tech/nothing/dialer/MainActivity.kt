package tech.nothing.dialer

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sign

class MainActivity : AppCompatActivity() {

    enum class MainTab {
        RECENTS, MESSAGES, CONTACTS, CONTACT_PROFILE, SETTINGS
    }

    data class CallLogEntry(
        val id: String,
        val name: String,
        val number: String,
        val type: Int, // CallLog.Calls.INCOMING_TYPE, OUTGOING_TYPE, MISSED_TYPE, REJECTED_TYPE
        val timestamp: Long,
        val durationSec: Long,
        val simLabel: String = "Mobile",
        val repeatCount: Int = 1,
        val groupedIds: List<String> = emptyList()
    ) {
        val isMissed: Boolean
            get() = type == CallLog.Calls.MISSED_TYPE ||
                type == CallLog.Calls.REJECTED_TYPE
        val baseTitle: String get() = if (name.isNotBlank()) name else number
        val displayTitle: String get() = if (repeatCount > 1) "$baseTitle ($repeatCount)" else baseTitle
        val formattedTime: String
            get() {
                val now = System.currentTimeMillis()
                val diffMs = now - timestamp
                val sdf = if (diffMs < 24 * 3600_000L) {
                    SimpleDateFormat("h:mm a", Locale.US)
                } else {
                    SimpleDateFormat("MMM d, h:mm a", Locale.US)
                }
                return sdf.format(Date(timestamp))
            }
        val formattedFullDateTime: String
            get() = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.US).format(Date(timestamp))
    }

    data class ContactEntry(
        val id: String,
        val name: String,
        val number: String,
        val label: String = "Mobile",
        val t9NameDigits: String = "",
        val t9WordStarts: List<String> = emptyList(),
        val t9Initials: String = "",
        val normalizedDigits: String = "",
        val contactId: Long = 0L,
        val lookupKey: String = "",
        val googleAccounts: Set<String> = emptySet()
    )

    data class ContactProfileTarget(
        val number: String,
        val name: String,
        val contactId: Long = 0L,
        val lookupKey: String = ""
    )

    private lateinit var prefs: SharedPreferences
    private lateinit var translator: LiveCallTranslator
    private lateinit var messagesController: EmbeddedMessagesViewController
    private lateinit var googleContactsController: GoogleStyleContactsController
    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var currentTab: MainTab = MainTab.RECENTS
    private var previousTabBeforeProfile: MainTab = MainTab.RECENTS
    private var previousTabBeforeContacts: MainTab = MainTab.RECENTS
    private var previousTabBeforeSettings: MainTab = MainTab.RECENTS
    private var wasSearchOpenBeforeProfile: Boolean = false
    private var wasDialpadOpenBeforeProfile: Boolean = false
    private var activeContactProfile: ContactProfileTarget? = null
    private var lastRootBackPressMs: Long = 0L
    private var lastOverlayClosedMs: Long = 0L

    private var recentsFilterType: Int = 0 // 0 = All, 1 = Missed, 2 = Incoming, 3 = Outgoing
    private var isSearchOverlayOpen: Boolean = false
    private var isDialpadOpen: Boolean = false
    private var searchQuery: String = ""
    private var settingsSearchQuery: String = ""
    private var dialpadDigits: String = ""

    // Track which call log card is expanded inline in Recents vs Dialpad Suggested list
    private var expandedCallCardId: String? = null
    private var activeExpandedHolder: LinearLayout? = null
    private var activeExpandedOuterCard: LinearLayout? = null
    private var dialpadExpandedCallCardId: String? = null
    private var dialpadActiveExpandedHolder: LinearLayout? = null
    private var dialpadActiveExpandedOuterCard: LinearLayout? = null
    private var expandedVoicemailCallId: String? = null
    private var expandedRecordingCallId: String? = null

    // Guard flags so background ContentObserver / watchdog sync never interrupts an active swipe or card animation
    private var isCardTouchActive: Boolean = false
    private var isCardAnimActive: Boolean = false

    // Cached ViewStack & Signatures so tab switching and dialpad re-opening are 0ms & 120fps
    private var cachedRecentsTabView: View? = null
    private var cachedMessagesTabView: View? = null
    private var cachedContactsTabView: View? = null
    private var lastBuiltRecentsSignature: String = ""
    private var lastBuiltRecentsExpandedId: String? = null
    private var lastDialpadSuggestionsSignature: String = ""
    private lateinit var transientPageContainer: FrameLayout
    private var lastBottomPillActiveIndex: Int = 0

    // Signature of last rendered Recents list so background live refresh never glitches or jumps scroll
    private var lastRenderedRecentsSignature: String = ""
    private var recentsScrollViewRef: ScrollView? = null
    private var lastRenderedUnreadBadgeCount: Int = -1

    private val callLogs = mutableListOf<CallLogEntry>()
    private val contacts = mutableListOf<ContactEntry>()
    private val syncedGoogleAccounts = linkedSetOf<String>()

    // Root UI containers
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var headerContainer: LinearLayout
    private lateinit var headerTitleView: TextView
    private lateinit var headerBackBtn: View
    private lateinit var headerMarkReadBtn: TextView
    private lateinit var headerContactsBtn: View
    private lateinit var headerSettingsBtn: View
    private lateinit var contentContainer: FrameLayout
    private lateinit var bottomBarWrapper: LinearLayout
    private lateinit var searchBarOverlayCard: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var dialpadOverlayContainer: FrameLayout
    private lateinit var dialpadBottomSheet: LinearLayout
    private lateinit var dialpadDigitsRow: LinearLayout
    private lateinit var dialpadDigitsText: EditText
    private lateinit var dialpadSuggestedHeader: TextView
    private lateinit var dialpadSuggestedScroll: ScrollView
    private lateinit var dialpadSuggestedContainer: LinearLayout

    private var activeVoicemailWaveView: WaveformScrubberView? = null
    private var voicemailAnimProgress = 0f

    private val smsCacheListener: () -> Unit = {
        uiHandler.post {
            if (::messagesController.isInitialized) {
                messagesController.onCacheUpdated()
            }
            if (currentTab == MainTab.CONTACTS && ::googleContactsController.isInitialized) {
                googleContactsController.populateContactsList()
            }
            val unread = CommSmsCache.totalUnreadCount()
            if (unread != lastRenderedUnreadBadgeCount) {
                lastRenderedUnreadBadgeCount = unread
                if (::bottomBarWrapper.isInitialized) {
                    rebuildFloatingBottomBar()
                }
                if (::headerMarkReadBtn.isInitialized) {
                    headerMarkReadBtn.visibility = if (currentTab == MainTab.MESSAGES && unread > 0) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private val dataContentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)
            reloadDeviceDataAsync(forceUiCheck = true)
            CommSmsCache.refreshAsync(this@MainActivity)
        }
    }

    // Periodic background live refresh ticker (runs silently in background thread, updates UI only on diff)
    private val liveRefreshWatchdog = object : Runnable {
        override fun run() {
            reloadDeviceDataAsync(forceUiCheck = false)
            uiHandler.postDelayed(this, 4500L)
        }
    }

    // 2-second lightweight SMS database delta checker so incoming/outgoing SMS updates in real time
    private val smsLivePollWatchdog = object : Runnable {
        override fun run() {
            try {
                CommSmsCache.checkDatabaseDeltaAndRefresh(this@MainActivity)
                if (::messagesController.isInitialized) {
                    val activeAddr = messagesController.currentConversationAddress
                    if (!activeAddr.isNullOrBlank()) {
                        messagesController.loadConversationMessagesAsync(activeAddr, scrollToBottom = false)
                    }
                }
            } catch (_: Throwable) {}
            uiHandler.postDelayed(this, 2000L)
        }
    }

    private val voicemailPlaybackTicker = object : Runnable {
        override fun run() {
            val wave = activeVoicemailWaveView ?: return
            voicemailAnimProgress += 0.03f
            if (voicemailAnimProgress <= 1.0f) {
                wave.setProgress(voicemailAnimProgress)
                uiHandler.postDelayed(this, 100L)
            } else {
                wave.setProgress(0f)
                activeVoicemailWaveView = null
            }
        }
    }

    companion object {
        @Volatile
        var warmContactsCache: List<ContactEntry> = emptyList()

        @Volatile
        var warmCallLogsCache: List<CallLogEntry> = emptyList()

        private const val PREF_FAST_CALL_LOG_CACHE = "fast_call_log_cache_v2"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Immediately strip Android 12+ system splash exit animation so Frame 1 appears in 0ms
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                splashScreen.setOnExitAnimationListener { splashScreenView ->
                    splashScreenView.remove()
                }
            } catch (_: Throwable) {}
        }

        super.onCreate(savedInstanceState)

        // Lock strictly to Portrait mode — auto-rotate completely disabled
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                setShowWhenLocked(false)
                setTurnScreenOn(false)
            } catch (_: Throwable) {}
        }

        window.statusBarColor = NothingColors.BG_BLACK
        window.navigationBarColor = NothingColors.BG_BLACK
        window.setWindowAnimations(0)

        prefs = getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
        translator = LiveCallTranslator(this)

        // Prewarm SMS & Contacts disk snapshot + persistent observers before building UI
        CommSmsCache.loadFromDiskSnapshot(this)
        CommSmsCache.registerPersistentObservers(this)
        messagesController = EmbeddedMessagesViewController(this)
        googleContactsController = GoogleStyleContactsController(this)
        CommSmsCache.addListener(smsCacheListener)

        // Hydrate from in-RAM cache (or 1ms disk snapshot) BEFORE building UI so Frame 1 is instant
        hydrateFromRamOrDiskCacheFast()

        buildRootUi()
        setContentView(rootFrame)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleInAppBackNavigation()
            }
        })

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.decorView.windowInsetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        } catch (_: Throwable) {
        }

        handleLaunchIntent(intent)
        renderCurrentState(animate = false)

        // Start sticky RAM keep-alive service so swiping away from Recent Apps never kills process/cache
        try {
            startService(Intent(this, KeepAliveRamService::class.java))
        } catch (_: Throwable) {}

        // Defer permission checks, observers, and full database refresh to post-frame / background
        uiHandler.post {
            requestRuntimePermissionsAndDialerRole()
            ensureAntiHibernationExemption()
            registerContactsAndCallLogObservers()
            CommSmsCache.registerPersistentObservers(this)
            CommSmsCache.refreshAsync(this)
            reloadDeviceDataAsync(forceUiCheck = true)
            bgExecutor.execute {
                try {
                    requestGoogleContactsSyncAllAccounts(showToast = false)
                } catch (_: Throwable) {}
            }
        }
        uiHandler.postDelayed(liveRefreshWatchdog, 4500L)
        uiHandler.postDelayed(smsLivePollWatchdog, 2000L)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (handleInAppBackNavigation()) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleInAppBackNavigation()) {
            super.onBackPressed()
        }
    }

    private fun handleInAppBackNavigation(): Boolean {
        val now = SystemClock.uptimeMillis()
        return when {
            currentTab == MainTab.CONTACTS && ::googleContactsController.isInitialized && googleContactsController.handleBackPress() -> {
                lastOverlayClosedMs = now
                true
            }
            ::messagesController.isInitialized && messagesController.handleBackPress() -> {
                lastOverlayClosedMs = now
                true
            }
            isDialpadOpen && dialpadExpandedCallCardId != null -> {
                collapseDialpadActiveExpandedCardSmooth()
                lastOverlayClosedMs = now
                true
            }
            isDialpadOpen -> {
                closeDialpadSmooth()
                lastOverlayClosedMs = now
                true
            }
            currentTab == MainTab.CONTACT_PROFILE -> {
                closeInAppContactProfile()
                lastOverlayClosedMs = now
                true
            }
            currentTab == MainTab.CONTACTS -> {
                lastOverlayClosedMs = now
                switchTabSmooth(previousTabBeforeContacts)
                true
            }
            currentTab == MainTab.SETTINGS -> {
                lastOverlayClosedMs = now
                switchTabSmooth(previousTabBeforeSettings)
                true
            }
            isSearchOverlayOpen -> {
                closeContactSearch()
                lastOverlayClosedMs = now
                true
            }
            currentTab == MainTab.MESSAGES -> {
                lastOverlayClosedMs = now
                switchTabSmooth(MainTab.RECENTS)
                true
            }
            expandedCallCardId != null -> {
                collapseActiveExpandedCardSmooth()
                lastOverlayClosedMs = now
                true
            }
            recentsFilterType != 0 -> {
                recentsFilterType = 0
                lastBuiltRecentsSignature = ""
                renderTabContentOnly(animate = true)
                lastOverlayClosedMs = now
                true
            }
            else -> {
                // Already at the root Phone (Calls) tab with nothing open:
                // Never immediately dump to Home on a single accidental back swipe after closing an overlay!
                if (now - lastOverlayClosedMs < 600L) {
                    true
                } else if (now - lastRootBackPressMs < 1500L) {
                    moveTaskToBack(true)
                    true
                } else {
                    lastRootBackPressMs = now
                    true
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
        renderCurrentState(animate = false)
        reloadDeviceDataAsync(forceUiCheck = true)
        CommSmsCache.refreshAsync(this)
    }

    override fun onResume() {
        super.onResume()
        StatusBarCallChipManager.isMainActivityVisible = true
        StatusBarCallChipManager.updateOrShowChip(this)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        try {
            startService(Intent(this, KeepAliveRamService::class.java))
        } catch (_: Throwable) {}
        CommSmsCache.registerPersistentObservers(this)
        CommSmsCache.refreshAsync(this)
        reloadDeviceDataAsync(forceUiCheck = true)
        uiHandler.removeCallbacks(smsLivePollWatchdog)
        uiHandler.postDelayed(smsLivePollWatchdog, 2000L)
    }

    override fun onPause() {
        super.onPause()
        StatusBarCallChipManager.isMainActivityVisible = false
        StatusBarCallChipManager.updateOrShowChip(this)
    }

    override fun onStop() {
        super.onStop()
        StatusBarCallChipManager.isMainActivityVisible = false
        StatusBarCallChipManager.updateOrShowChip(this)
    }

    override fun onDestroy() {
        try {
            contentResolver.unregisterContentObserver(dataContentObserver)
        } catch (_: Exception) {}
        CommSmsCache.removeListener(smsCacheListener)
        uiHandler.removeCallbacksAndMessages(null)
        StealthCallRecorder.stopPlayback()
        translator.shutdown()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Public Bridge Helpers for MessagesAndContactsEngine.kt
    // -------------------------------------------------------------------------

    fun getRootFrame(): FrameLayout = rootFrame

    fun getCallLogsSnapshot(): List<CallLogEntry> = callLogs.toList()

    fun getContactsSnapshot(): List<ContactEntry> = contacts.toList()

    fun triggerHapticTick() = vibrateTick()

    fun triggerHapticDetent() = vibrateThresholdDetent()

    fun switchToMessagesConversation(address: String, prefillBody: String? = null) {
        val clean = address.trim()
        if (clean.isEmpty()) return
        isDialpadOpen = false
        if (::dialpadOverlayContainer.isInitialized) {
            dialpadOverlayContainer.animate().cancel()
            dialpadOverlayContainer.visibility = View.GONE
        }
        isSearchOverlayOpen = false
        if (::searchBarOverlayCard.isInitialized) {
            searchBarOverlayCard.visibility = View.GONE
        }
        currentTab = MainTab.MESSAGES
        renderCurrentState(animate = false)
        messagesController.openConversationByAddress(clean, prefillBody)
    }

    fun openGoogleContactProfile(
        number: String,
        name: String,
        contactId: Long = 0L,
        lookupKey: String = ""
    ) {
        openInAppContactProfile(number, name, contactId, lookupKey)
    }

    fun openFullContactsPage(focusAndShowKeyboard: Boolean = false) {
        if (currentTab != MainTab.CONTACTS && currentTab != MainTab.CONTACT_PROFILE && currentTab != MainTab.SETTINGS) {
            previousTabBeforeContacts = currentTab
        }
        isDialpadOpen = false
        if (::dialpadOverlayContainer.isInitialized) {
            dialpadOverlayContainer.animate().cancel()
            dialpadOverlayContainer.visibility = View.GONE
        }
        isSearchOverlayOpen = false
        if (::searchBarOverlayCard.isInitialized) {
            searchBarOverlayCard.visibility = View.GONE
        }
        if (::messagesController.isInitialized) {
            messagesController.closeAllOverlays()
        }
        searchQuery = ""
        if (::searchInput.isInitialized) {
            searchInput.setText("")
        }
        if (::googleContactsController.isInitialized) {
            googleContactsController.resetSearch(focusAndShowKeyboard)
        }
        switchTabSmooth(MainTab.CONTACTS)
    }

    fun notifyContactsMutated() {
        lastBuiltRecentsSignature = ""
        lastDialpadSuggestionsSignature = ""
        reloadDeviceDataAsync(forceUiCheck = true)
        CommSmsCache.refreshAsync(this)
    }

    fun requestDefaultSmsRoleExplicit() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = getSystemService(RoleManager::class.java)
                if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_SMS)) {
                    if (!roleManager.isRoleHeld(RoleManager.ROLE_SMS)) {
                        startActivityForResult(roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS), 1003)
                        return
                    }
                }
            }
            val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            }
            startActivityForResult(intent, 1003)
        } catch (_: Exception) {}
    }

    private fun ensureAntiHibernationExemption() {
        // Handled silently via KeepAliveRamService + ADB deviceidle whitelist without launching a blocking system overlay dialog on startup
    }

    private fun registerContactsAndCallLogObservers() {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                contentResolver.registerContentObserver(
                    ContactsContract.Contacts.CONTENT_URI,
                    true,
                    dataContentObserver
                )
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                contentResolver.registerContentObserver(
                    CallLog.Calls.CONTENT_URI,
                    true,
                    dataContentObserver
                )
            }
        } catch (_: Exception) {}
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        val openTab = intent.getStringExtra("open_tab")?.lowercase(Locale.US)
        when (openTab) {
            "recents", "calls" -> {
                isDialpadOpen = false
                isSearchOverlayOpen = false
                currentTab = MainTab.RECENTS
            }
            "messages", "sms" -> {
                isDialpadOpen = false
                isSearchOverlayOpen = false
                currentTab = MainTab.MESSAGES
                val openAddr = intent.getStringExtra("open_address")?.trim()
                if (!openAddr.isNullOrEmpty() && ::messagesController.isInitialized) {
                    uiHandler.post {
                        messagesController.openConversationByAddress(openAddr, null)
                    }
                }
            }
            "contacts" -> {
                isDialpadOpen = false
                isSearchOverlayOpen = false
                currentTab = MainTab.CONTACTS
            }
            "search" -> {
                isDialpadOpen = false
                currentTab = MainTab.RECENTS
                isSearchOverlayOpen = true
                val initialQuery = intent.getStringExtra("search_query")
                if (initialQuery != null && ::searchInput.isInitialized) {
                    searchInput.setText(initialQuery)
                    searchInput.setSelection(initialQuery.length)
                }
            }
            "settings" -> {
                isDialpadOpen = false
                isSearchOverlayOpen = false
                currentTab = MainTab.SETTINGS
            }
            "dialpad" -> {
                currentTab = MainTab.RECENTS
                isDialpadOpen = true
            }
            "contact_profile" -> {
                val num = intent.getStringExtra("profile_number").orEmpty()
                val name = intent.getStringExtra("profile_name").orEmpty()
                if (num.isNotBlank() || name.isNotBlank()) {
                    openInAppContactProfile(num, name)
                }
            }
            "incoming_rotary", "test_incoming" -> {
                CallStateRepository.callerName = "Thatha Velagathodu"
                CallStateRepository.callerNumber = "+91 89855 22233"
                CallStateRepository.isCallActive = false
                CallStateRepository.isAiScreeningMode = false
                uiHandler.postDelayed({
                    HeadsUpCallBannerManager.showIncomingBannerIfAllowed(this)
                }, 150L)
            }
        }
        val expandCallId = intent.getStringExtra("expand_call_id")
        if (!expandCallId.isNullOrBlank()) {
            expandedCallCardId = expandCallId
        }

        val scheme = intent.data?.scheme?.lowercase(Locale.US)
        if (scheme == "sms" || scheme == "smsto" || scheme == "mms" || scheme == "mmsto") {
            isDialpadOpen = false
            isSearchOverlayOpen = false
            currentTab = MainTab.MESSAGES
            val targetAddr = intent.data?.schemeSpecificPart?.substringBefore("?")?.trim().orEmpty()
            val prefillBody = intent.getStringExtra("sms_body")
                ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            uiHandler.post {
                if (::messagesController.isInitialized) {
                    if (targetAddr.isNotBlank()) {
                        messagesController.openConversationByAddress(targetAddr, prefillBody)
                    } else {
                        messagesController.openComposeOverlay(prefillBody)
                    }
                }
            }
            return
        }

        if (intent.action == Intent.ACTION_DIAL || (intent.action == Intent.ACTION_VIEW && scheme == "tel")) {
            val schemeSpecific = intent.data?.schemeSpecificPart
            if (!schemeSpecific.isNullOrBlank()) {
                dialpadDigits = schemeSpecific
                isDialpadOpen = true
            }
        }
    }

    private fun requestRuntimePermissionsAndDialerRole() {
        val needed = mutableListOf(
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.WRITE_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.GET_ACCOUNTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.RECEIVE_MMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val roleManager = getSystemService(RoleManager::class.java)
                if (roleManager != null &&
                    roleManager.isRoleAvailable(RoleManager.ROLE_DIALER) &&
                    !roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
                ) {
                    val roleIntent = roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER)
                    startActivityForResult(roleIntent, 1002)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        registerContactsAndCallLogObservers()
        CommSmsCache.registerPersistentObservers(this)
        CommSmsCache.refreshAsync(this)
        requestGoogleContactsSyncAllAccounts(showToast = false)
        reloadDeviceDataAsync(forceUiCheck = true)
    }

    // -------------------------------------------------------------------------
    // Glitch-Free Background Data Loading & Diffing
    // -------------------------------------------------------------------------

    private fun computeRecentsSignature(logs: List<CallLogEntry>): String {
        val blockedHash = BlockedNumbersManager.getBlockedNumbers(this).hashCode()
        val vmCount = AiCallScreenAndVoicemailManager.getVoicemails(this).size
        val recCount = StealthCallRecorder.getRecordings(this).size
        val capped = logs.take(120)
        val logsHash = capped.fold(17) { acc, it ->
            acc * 31 + "${it.id}:${it.name}:${it.number}:${it.type}:${it.timestamp}:${it.durationSec}".hashCode()
        }
        return "${capped.size}#$blockedHash#$vmCount#$recCount#$recentsFilterType#$logsHash"
    }

    private fun hydrateFromRamOrDiskCacheFast() {
        if (warmContactsCache.isNotEmpty() || warmCallLogsCache.isNotEmpty()) {
            contacts.clear()
            contacts.addAll(warmContactsCache)
            callLogs.clear()
            callLogs.addAll(warmCallLogsCache)
            return
        }
        // Fallback 1: 1ms disk snapshot of recent call logs so cold boot after device restart renders instantly
        try {
            val raw = prefs.getString(PREF_FAST_CALL_LOG_CACHE, null)
            if (!raw.isNullOrBlank()) {
                val parsed = mutableListOf<CallLogEntry>()
                for (line in raw.split("\n")) {
                    val parts = line.split("\t")
                    if (parts.size >= 7) {
                        parsed.add(
                            CallLogEntry(
                                id = parts[0],
                                name = parts[1],
                                number = parts[2],
                                type = parts[3].toIntOrNull() ?: CallLog.Calls.INCOMING_TYPE,
                                timestamp = parts[4].toLongOrNull() ?: 0L,
                                durationSec = parts[5].toLongOrNull() ?: 0L,
                                simLabel = parts[6]
                            )
                        )
                    }
                }
                if (parsed.isNotEmpty()) {
                    val grouped = groupConsecutiveCallLogs(parsed)
                    callLogs.clear()
                    callLogs.addAll(grouped)
                    warmCallLogsCache = grouped.toList()
                    return
                }
            }
        } catch (_: Throwable) {}

        // Fallback 2 (very first launch ever): 4ms query of top 20 call logs so Frame 1 is never empty/black
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            try {
                val projection = arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                )
                contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    val parsed = mutableListOf<CallLogEntry>()
                    var count = 0
                    while (cursor.moveToNext() && count < 20) {
                        val id = cursor.getString(0) ?: "$count"
                        val cachedName = cursor.getString(1)?.trim().orEmpty()
                        val number = cursor.getString(2)?.trim().orEmpty()
                        val type = cursor.getInt(3)
                        val date = cursor.getLong(4)
                        val duration = cursor.getLong(5)
                        if (number.isNotBlank() || cachedName.isNotBlank()) {
                            parsed.add(
                                CallLogEntry(
                                    id = id,
                                    name = cachedName,
                                    number = number,
                                    type = type,
                                    timestamp = date,
                                    durationSec = duration
                                )
                            )
                            count++
                        }
                    }
                    if (parsed.isNotEmpty()) {
                        val grouped = groupConsecutiveCallLogs(parsed)
                        callLogs.clear()
                        callLogs.addAll(grouped)
                        warmCallLogsCache = grouped.toList()
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun saveFastCallLogDiskSnapshot(logs: List<CallLogEntry>) {
        try {
            val serialized = logs.take(120).joinToString("\n") { e ->
                val cleanName = e.name.replace("\t", " ").replace("\n", " ")
                val cleanNum = e.number.replace("\t", " ").replace("\n", " ")
                val cleanSim = e.simLabel.replace("\t", " ").replace("\n", " ")
                "${e.id}\t$cleanName\t$cleanNum\t${e.type}\t${e.timestamp}\t${e.durationSec}\t$cleanSim"
            }
            prefs.edit().putString(PREF_FAST_CALL_LOG_CACHE, serialized).apply()
        } catch (_: Throwable) {}
    }

    private fun reloadDeviceDataSync() {
        val loadedContacts = queryContactsFromDeviceInternal()
        val loadedLogs = queryCallLogsFromDeviceInternal(loadedContacts)
        warmContactsCache = loadedContacts
        warmCallLogsCache = loadedLogs
        saveFastCallLogDiskSnapshot(loadedLogs)
        contacts.clear()
        contacts.addAll(loadedContacts)
        callLogs.clear()
        callLogs.addAll(loadedLogs)
    }

    private fun reloadDeviceDataAsync(forceUiCheck: Boolean = false) {
        bgExecutor.execute {
            try {
                val loadedContacts = queryContactsFromDeviceInternal()
                val loadedLogs = queryCallLogsFromDeviceInternal(loadedContacts)
                warmContactsCache = loadedContacts
                warmCallLogsCache = loadedLogs
                saveFastCallLogDiskSnapshot(loadedLogs)
                uiHandler.post {
                    if (isCardTouchActive || isCardAnimActive) {
                        uiHandler.postDelayed({ reloadDeviceDataAsync(forceUiCheck) }, 320L)
                        return@post
                    }
                    contacts.clear()
                    contacts.addAll(loadedContacts)
                    callLogs.clear()
                    callLogs.addAll(loadedLogs)

                    val newSig = computeRecentsSignature(callLogs)
                    if (cachedContactsTabView != null && forceUiCheck) {
                        googleContactsController.populateContactsList()
                    }
                    if (newSig != lastRenderedRecentsSignature) {
                        lastRenderedRecentsSignature = newSig
                        lastBuiltRecentsSignature = ""
                        lastDialpadSuggestionsSignature = ""
                        if (isDialpadOpen) {
                            updateDialpadSuggestions()
                        } else if (currentTab == MainTab.RECENTS && !isSearchOverlayOpen) {
                            val prevScroll = recentsScrollViewRef?.scrollY ?: 0
                            renderTabContentOnly(animate = false, restoreScrollY = prevScroll)
                        } else if (forceUiCheck) {
                            renderTabContentOnly(animate = false)
                        }
                    } else if (forceUiCheck && (currentTab == MainTab.CONTACT_PROFILE || isSearchOverlayOpen)) {
                        renderTabContentOnly(animate = false)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun discoverGoogleAccounts(): List<String> {
        val found = linkedSetOf<String>()
        found.addAll(syncedGoogleAccounts)
        try {
            val am = AccountManager.get(this)
            for (acc in am.getAccountsByType("com.google")) {
                if (acc.name.isNotBlank()) {
                    found.add(acc.name.trim())
                }
            }
        } catch (_: Exception) {}

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            try {
                contentResolver.query(
                    ContactsContract.RawContacts.CONTENT_URI,
                    arrayOf(
                        ContactsContract.RawContacts.ACCOUNT_NAME,
                        ContactsContract.RawContacts.ACCOUNT_TYPE
                    ),
                    "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
                    arrayOf("com.google"),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0)?.trim().orEmpty()
                        if (name.isNotBlank()) found.add(name)
                    }
                }
            } catch (_: Exception) {}
        }
        syncedGoogleAccounts.addAll(found)
        return found.toList()
    }

    private fun requestGoogleContactsSyncAllAccounts(showToast: Boolean = false) {
        val accounts = discoverGoogleAccounts()
        for (email in accounts) {
            try {
                val account = Account(email, "com.google")
                ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 1)
                ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)
                val extras = Bundle().apply {
                    putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                    putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                }
                ContentResolver.requestSync(account, ContactsContract.AUTHORITY, extras)
            } catch (_: Exception) {}
        }
        if (showToast) {
            Toast.makeText(
                this,
                "Syncing Google Contacts (${accounts.take(2).joinToString(" & ")})",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun queryContactsFromDeviceInternal(): List<ContactEntry> {
        val out = mutableListOf<ContactEntry>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            try {
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone._ID,
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.LABEL,
                    ContactsContract.RawContacts.ACCOUNT_NAME,
                    ContactsContract.RawContacts.ACCOUNT_TYPE
                )
                val byKey = linkedMapOf<String, ContactEntry>()
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone._ID)
                    val contactIdIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                    val lookupIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                    val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                    val labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                    val accNameIdx = cursor.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_NAME)
                    val accTypeIdx = cursor.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_TYPE)

                    var count = 0
                    while (cursor.moveToNext()) {
                        val id = if (idIdx >= 0) cursor.getString(idIdx) ?: "$count" else "$count"
                        val contactId = if (contactIdIdx >= 0) cursor.getLong(contactIdIdx) else 0L
                        val lookupKey = (if (lookupIdx >= 0) cursor.getString(lookupIdx) else null).orEmpty()
                        val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim().orEmpty()
                        val number = (if (numIdx >= 0) cursor.getString(numIdx) else null)?.trim().orEmpty()
                        val accName = (if (accNameIdx >= 0) cursor.getString(accNameIdx) else null)?.trim().orEmpty()
                        val accType = (if (accTypeIdx >= 0) cursor.getString(accTypeIdx) else null)?.trim().orEmpty()
                        if (name.isBlank() && number.isBlank()) continue

                        if (accType == "com.google" && accName.isNotBlank()) {
                            synchronized(syncedGoogleAccounts) {
                                syncedGoogleAccounts.add(accName)
                            }
                        }

                        val normDigits = normalizePhoneDigits(number)
                        val dedupKey = "${name.lowercase(Locale.US)}|${normDigits.takeLast(10).ifEmpty { number }}"

                        val existing = byKey[dedupKey]
                        if (existing != null) {
                            val updatedAccounts = existing.googleAccounts.toMutableSet()
                            if (accType == "com.google" && accName.isNotBlank()) {
                                updatedAccounts.add(accName)
                            }
                            val preferNewLookup = accType == "com.google" && existing.lookupKey.isBlank()
                            byKey[dedupKey] = existing.copy(
                                contactId = if (preferNewLookup || existing.contactId == 0L) contactId else existing.contactId,
                                lookupKey = if (preferNewLookup || existing.lookupKey.isBlank()) lookupKey else existing.lookupKey,
                                googleAccounts = updatedAccounts
                            )
                            continue
                        }

                        val phoneType = if (typeIdx >= 0) cursor.getInt(typeIdx) else ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                        val customLabel = if (labelIdx >= 0) cursor.getString(labelIdx) else null
                        val typeLabel = ContactsContract.CommonDataKinds.Phone.getTypeLabel(resources, phoneType, customLabel)?.toString() ?: "Mobile"

                        val words = name.split(Regex("[\\s._-]+")).filter { it.isNotBlank() }
                        val wordT9List = words.map { wordToT9Digits(it) }.filter { it.isNotEmpty() }
                        val fullT9 = wordToT9Digits(name)
                        val initialsT9 = buildString {
                            for (w in words) {
                                val d = charToT9Digit(w[0])
                                if (d != null) append(d)
                            }
                        }

                        val googleSet = if (accType == "com.google" && accName.isNotBlank()) setOf(accName) else emptySet()
                        byKey[dedupKey] = ContactEntry(
                            id = id,
                            name = name.ifBlank { number },
                            number = number,
                            label = typeLabel,
                            t9NameDigits = fullT9,
                            t9WordStarts = wordT9List,
                            t9Initials = initialsT9,
                            normalizedDigits = normDigits,
                            contactId = contactId,
                            lookupKey = lookupKey,
                            googleAccounts = googleSet
                        )
                        count++
                    }
                }
                out.addAll(byKey.values)
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun queryCallLogsFromDeviceInternal(contactPool: List<ContactEntry>): List<CallLogEntry> {
        val out = mutableListOf<CallLogEntry>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            try {
                val projection = arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                )
                contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(CallLog.Calls._ID)
                    val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                    val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                    val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                    val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
                    val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
                    var count = 0
                    while (cursor.moveToNext() && count < 300) {
                        val id = if (idIdx >= 0) cursor.getString(idIdx) ?: "$count" else "$count"
                        val cachedName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim().orEmpty()
                        val number = (if (numIdx >= 0) cursor.getString(numIdx) else null)?.trim().orEmpty()
                        val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE
                        val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else System.currentTimeMillis()
                        val duration = if (durIdx >= 0) cursor.getLong(durIdx) else 0L

                        if (number.isNotBlank() || cachedName.isNotBlank()) {
                            val liveContactName = contactPool.firstOrNull { phonesMatch(it.number, number) }?.name.orEmpty()
                            val resolvedName = if (liveContactName.isNotBlank()) {
                                liveContactName
                            } else {
                                cachedName
                            }
                            out.add(
                                CallLogEntry(
                                    id = id,
                                    name = resolvedName,
                                    number = number,
                                    type = type,
                                    timestamp = date,
                                    durationSec = duration
                                )
                            )
                            count++
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return groupConsecutiveCallLogs(out)
    }

    private fun groupConsecutiveCallLogs(rawLogs: List<CallLogEntry>): List<CallLogEntry> {
        if (rawLogs.isEmpty()) return emptyList()
        val grouped = mutableListOf<CallLogEntry>()
        var current: CallLogEntry? = null
        var count = 0
        val groupedIds = mutableListOf<String>()

        for (log in rawLogs) {
            if (current == null) {
                current = log
                count = 1
                groupedIds.add(log.id)
            } else {
                val samePerson = if (current.number.isNotBlank() && log.number.isNotBlank()) {
                    phonesMatch(current.number, log.number)
                } else {
                    current.name.isNotBlank() && current.name.equals(log.name, ignoreCase = true)
                }
                if (samePerson) {
                    count++
                    groupedIds.add(log.id)
                } else {
                    grouped.add(
                        current.copy(
                            repeatCount = count,
                            groupedIds = ArrayList(groupedIds)
                        )
                    )
                    current = log
                    count = 1
                    groupedIds.clear()
                    groupedIds.add(log.id)
                }
            }
        }
        if (current != null) {
            grouped.add(
                current.copy(
                    repeatCount = count,
                    groupedIds = ArrayList(groupedIds)
                )
            )
        }
        return grouped
    }

    private fun findContactByNumber(phone: String): ContactEntry? {
        if (phone.isBlank()) return null
        return contacts.firstOrNull { phonesMatch(it.number, phone) }
    }

    private fun normalizePhoneDigits(phone: String): String {
        val sb = StringBuilder(phone.length)
        for (ch in phone) {
            if (ch in '0'..'9') sb.append(ch)
        }
        return sb.toString()
    }

    private fun phonesMatch(a: String, b: String): Boolean {
        val da = normalizePhoneDigits(a)
        val db = normalizePhoneDigits(b)
        if (da.isEmpty() || db.isEmpty()) return false
        if (da == db) return true
        val tailA = if (da.length > 10) da.takeLast(10) else da
        val tailB = if (db.length > 10) db.takeLast(10) else db
        return tailA.length >= 7 && tailA == tailB
    }

    // -------------------------------------------------------------------------
    // Root Layout Construction (Clean OLED Pitch-Black #0B0B0C & Direct Settings Icon)
    // -------------------------------------------------------------------------

    private fun buildRootUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Header: Back Button + Editorial Serif Title + Direct Settings Icon
        headerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        headerBackBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF1A1A1E.toInt(), 0xFF2D2D34.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(14)
            }
            visibility = View.GONE
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_BACK_ARROW,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                handleInAppBackNavigation()
            }
        }
        headerContainer.addView(headerBackBtn)

        headerTitleView = TextView(this).apply {
            text = "Calls"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerContainer.addView(headerTitleView)

        // Top-right Mark All Read pill (shown on Messages tab when unread > 0)
        headerMarkReadBtn = TextView(this).apply {
            text = "Mark read"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBg(NothingColors.CARD_DARK, dp(16).toFloat(), 0xFF2B2B32.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            visibility = View.GONE
            attachSpringPressEffect(this, 0.94f)
            setOnClickListener {
                vibrateTick()
                if (::messagesController.isInitialized) {
                    messagesController.markAllMessagesReadAsync()
                }
            }
        }
        headerContainer.addView(headerMarkReadBtn)

        // Top-bar Contacts Book icon button: 1-tap access to full Reverse-Engineered Google Contacts Page
        headerContactsBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF18181C.toInt(), 0xFF2B2B32.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                marginEnd = dp(8)
            }
            addView(
                CommVectorIconView(
                    this@MainActivity,
                    CommVectorIconView.ICON_CONTACTS_BOOK,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                openFullContactsPage()
            }
        }
        headerContainer.addView(headerContactsBtn)

        // Top-right button: Directly opens Settings (No 3-dot dropdown!)
        headerSettingsBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF18181C.toInt(), 0xFF2B2B32.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_SETTINGS,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                openSettingsSmooth()
            }
        }
        headerContainer.addView(headerSettingsBtn)
        mainColumn.addView(headerContainer)

        // Search Bar Card (Shown at top of content when Contact Search is open)
        searchBarOverlayCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(26).toFloat(), 0xFF2C2C30.toInt(), dp(1))
            setPadding(dp(18), 0, dp(14), 0)
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52)
            )
            lp.setMargins(dp(16), dp(2), dp(16), dp(8))
            layoutParams = lp
        }

        val searchIcon = SearchIconView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(10)
            }
        }
        searchBarOverlayCard.addView(searchIcon)

        searchInput = EditText(this).apply {
            hint = "Search contacts by name or number..."
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            background = null
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString() ?: ""
                    renderTabContentOnly(animate = false)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        searchBarOverlayCard.addView(searchInput)

        val clearSearchBtn = TextView(this).apply {
            text = "✕"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                vibrateTick()
                if (searchQuery.isNotEmpty()) {
                    searchInput.setText("")
                } else {
                    closeContactSearch()
                }
            }
        }
        searchBarOverlayCard.addView(clearSearchBtn)
        mainColumn.addView(searchBarOverlayCard)

        // Main Content Area (Holds Cached Tab Views + Transient Page Container so tab switches are 0ms & 120fps)
        contentContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        transientPageContainer = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        contentContainer.addView(transientPageContainer)
        mainColumn.addView(contentContainer)

        rootFrame.addView(mainColumn)

        // Floating Bottom Navigation Bar (Left Action Circle + Center Phone/Messages Pill + Right Search/Contacts Circle)
        bottomBarWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(18))
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            layoutParams = lp
        }
        rootFrame.addView(bottomBarWrapper)

        // T9 Dot-Matrix Dialpad Overlay
        dialpadOverlayContainer = FrameLayout(this).apply {
            setBackgroundColor(NothingColors.BG_BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        buildDialpadOverlay()
        rootFrame.addView(dialpadOverlayContainer)
    }

    // -------------------------------------------------------------------------
    // Buttery-Smooth 120fps Transitions Between Home, Dialpad, Search, Contacts & Settings
    // -------------------------------------------------------------------------

    private fun switchTabSmooth(targetTab: MainTab) {
        val prevTab = currentTab
        val hadSearch = isSearchOverlayOpen
        isSearchOverlayOpen = false
        isDialpadOpen = false
        if (::dialpadOverlayContainer.isInitialized) {
            dialpadOverlayContainer.animate().cancel()
            dialpadOverlayContainer.visibility = View.GONE
        }
        if (::messagesController.isInitialized && targetTab != MainTab.MESSAGES) {
            messagesController.closeAllOverlays()
        }
        if (prevTab == targetTab && !hadSearch) {
            renderCurrentState(animate = false)
            return
        }
        currentTab = targetTab
        val direction = when {
            prevTab == MainTab.RECENTS && targetTab == MainTab.MESSAGES -> 1
            prevTab == MainTab.MESSAGES && targetTab == MainTab.RECENTS -> -1
            else -> 0
        }
        renderCurrentState(animate = true, transitionDirection = direction)
    }

    private fun openSettingsSmooth() {
        if (currentTab != MainTab.SETTINGS && currentTab != MainTab.CONTACT_PROFILE) {
            previousTabBeforeSettings = currentTab
        }
        isSearchOverlayOpen = false
        isDialpadOpen = false
        if (::dialpadOverlayContainer.isInitialized) {
            dialpadOverlayContainer.animate().cancel()
            dialpadOverlayContainer.visibility = View.GONE
        }
        if (::messagesController.isInitialized) {
            messagesController.closeAllOverlays()
        }
        switchTabSmooth(MainTab.SETTINGS)
    }

    private fun openDialpadSmooth() {
        dialpadOverlayContainer.animate().cancel()
        dialpadBottomSheet.animate().cancel()
        dialpadSuggestedScroll.animate().cancel()

        val sig = "$dialpadDigits#${computeRecentsSignature(callLogs)}#${contacts.size}#${dialpadExpandedCallCardId.orEmpty()}"
        if (sig != lastDialpadSuggestionsSignature || dialpadSuggestedContainer.childCount == 0) {
            updateDialpadSuggestions()
        } else {
            dialpadDigitsText.setText(dialpadDigits)
            dialpadDigitsRow.visibility = View.VISIBLE
        }

        if (isDialpadOpen &&
            dialpadOverlayContainer.visibility == View.VISIBLE &&
            dialpadBottomSheet.translationY == 0f &&
            dialpadOverlayContainer.alpha == 1f
        ) {
            return
        }

        val wasAlreadyVisible = dialpadOverlayContainer.visibility == View.VISIBLE
        isDialpadOpen = true
        dialpadOverlayContainer.visibility = View.VISIBLE
        if (!wasAlreadyVisible) {
            dialpadOverlayContainer.alpha = 0f
            dialpadBottomSheet.translationY = dp(220).toFloat()
            dialpadSuggestedScroll.translationY = dp(18).toFloat()
            dialpadSuggestedScroll.alpha = 0f
        } else if (dialpadBottomSheet.translationY <= 0f) {
            dialpadBottomSheet.translationY = dp(220).toFloat()
        }

        val springInterpolator = PathInterpolator(0.2f, 0.9f, 0.2f, 1f)
        dialpadBottomSheet.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        dialpadSuggestedScroll.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        dialpadOverlayContainer.animate()
            .alpha(1f)
            .setDuration(190L)
            .setInterpolator(springInterpolator)
            .start()

        dialpadBottomSheet.animate()
            .translationY(0f)
            .setDuration(230L)
            .setInterpolator(springInterpolator)
            .withEndAction {
                dialpadBottomSheet.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            .start()

        dialpadSuggestedScroll.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(210L)
            .setInterpolator(springInterpolator)
            .withEndAction {
                dialpadSuggestedScroll.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            .start()
    }

    private fun closeDialpadSmooth() {
        if (!isDialpadOpen && dialpadOverlayContainer.visibility != View.VISIBLE) return
        dialpadOverlayContainer.animate().cancel()
        dialpadBottomSheet.animate().cancel()
        dialpadSuggestedScroll.animate().cancel()

        isDialpadOpen = false
        lastOverlayClosedMs = SystemClock.uptimeMillis()
        if (dialpadExpandedCallCardId != null) {
            dialpadExpandedCallCardId = null
            dialpadActiveExpandedHolder = null
            dialpadActiveExpandedOuterCard = null
            lastDialpadSuggestionsSignature = ""
        }

        val closeInterpolator = PathInterpolator(0.32f, 0f, 0.67f, 0f)
        dialpadBottomSheet.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        dialpadBottomSheet.animate()
            .translationY(dp(220).toFloat())
            .setDuration(180L)
            .setInterpolator(closeInterpolator)
            .withEndAction {
                dialpadBottomSheet.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            .start()

        dialpadOverlayContainer.animate()
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator(1.5f))
            .withEndAction {
                if (!isDialpadOpen) {
                    dialpadOverlayContainer.visibility = View.GONE
                    dialpadBottomSheet.translationY = 0f
                }
            }
            .start()
    }

    private fun openContactSearch() {
        isSearchOverlayOpen = true
        searchBarOverlayCard.animate().cancel()
        searchBarOverlayCard.visibility = View.VISIBLE
        searchBarOverlayCard.alpha = 0f
        searchBarOverlayCard.translationY = -dp(14).toFloat()
        searchBarOverlayCard.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(210L)
            .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
            .start()

        headerBackBtn.visibility = View.VISIBLE
        headerTitleView.text = "Contacts"
        rebuildFloatingBottomBar()
        renderTabContentOnly(animate = true)
        searchInput.requestFocus()
        searchInput.post {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {}
        }
    }

    private fun closeContactSearch() {
        isSearchOverlayOpen = false
        lastOverlayClosedMs = SystemClock.uptimeMillis()
        searchQuery = ""
        searchInput.setText("")
        searchBarOverlayCard.animate().cancel()
        searchBarOverlayCard.visibility = View.GONE
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (_: Exception) {}
        if (::googleContactsController.isInitialized) {
            googleContactsController.resetSearch(false)
        }
        renderCurrentState(animate = true)
    }

    private fun openInAppContactProfile(
        number: String,
        name: String,
        contactId: Long = 0L,
        lookupKey: String = ""
    ) {
        if (currentTab != MainTab.CONTACT_PROFILE) {
            previousTabBeforeProfile = currentTab
            wasSearchOpenBeforeProfile = isSearchOverlayOpen
            wasDialpadOpenBeforeProfile = isDialpadOpen
        }
        isDialpadOpen = false
        dialpadOverlayContainer.animate().cancel()
        dialpadOverlayContainer.visibility = View.GONE
        isSearchOverlayOpen = false
        searchBarOverlayCard.visibility = View.GONE
        activeContactProfile = ContactProfileTarget(
            number = number,
            name = name,
            contactId = contactId,
            lookupKey = lookupKey
        )
        currentTab = MainTab.CONTACT_PROFILE
        renderCurrentState(animate = true)
    }

    private fun closeInAppContactProfile() {
        lastOverlayClosedMs = SystemClock.uptimeMillis()
        currentTab = previousTabBeforeProfile
        isSearchOverlayOpen = wasSearchOpenBeforeProfile
        val reopenDialpad = wasDialpadOpenBeforeProfile
        wasDialpadOpenBeforeProfile = false
        if (reopenDialpad) {
            renderCurrentState(animate = false)
            openDialpadSmooth()
        } else {
            renderCurrentState(animate = true)
        }
    }

    // -------------------------------------------------------------------------
    // State & Cached ViewStack Tab Rendering (120fps Hardware-Layer Transitions)
    // -------------------------------------------------------------------------

    private fun renderCurrentState(animate: Boolean = false, transitionDirection: Int = 0) {
        // Contacts and Contact Profile render their own full-bleed top headers
        val hideTopMainHeader = currentTab == MainTab.CONTACTS || currentTab == MainTab.CONTACT_PROFILE
        headerContainer.visibility = if (hideTopMainHeader) View.GONE else View.VISIBLE

        val showBack = currentTab == MainTab.SETTINGS ||
            currentTab == MainTab.CONTACT_PROFILE ||
            isSearchOverlayOpen
        headerBackBtn.visibility = if (showBack) View.VISIBLE else View.GONE
        headerSettingsBtn.visibility = if (currentTab == MainTab.SETTINGS) View.GONE else View.VISIBLE
        headerContactsBtn.visibility = if (currentTab == MainTab.RECENTS || currentTab == MainTab.MESSAGES) View.VISIBLE else View.GONE
        headerMarkReadBtn.visibility = if (currentTab == MainTab.MESSAGES && CommSmsCache.totalUnreadCount() > 0) View.VISIBLE else View.GONE

        headerTitleView.text = when {
            currentTab == MainTab.SETTINGS -> "Settings"
            currentTab == MainTab.MESSAGES -> "Messages"
            currentTab == MainTab.CONTACT_PROFILE -> "Contact"
            isSearchOverlayOpen -> "Contacts"
            else -> "Calls"
        }

        val hideFloatingFabs = currentTab == MainTab.SETTINGS || currentTab == MainTab.CONTACT_PROFILE
        bottomBarWrapper.visibility = if (hideFloatingFabs) View.GONE else View.VISIBLE
        searchBarOverlayCard.visibility = if (currentTab == MainTab.RECENTS && isSearchOverlayOpen) View.VISIBLE else View.GONE

        rebuildFloatingBottomBar()
        renderTabContentOnly(animate = animate, transitionDirection = transitionDirection)

        if (isDialpadOpen) {
            openDialpadSmooth()
        } else {
            dialpadOverlayContainer.animate().cancel()
            dialpadOverlayContainer.visibility = View.GONE
        }
    }

    private fun renderTabContentOnly(
        animate: Boolean = false,
        restoreScrollY: Int = 0,
        transitionDirection: Int = 0
    ) {
        val allManagedViews = listOfNotNull(
            cachedRecentsTabView,
            cachedMessagesTabView,
            cachedContactsTabView,
            transientPageContainer
        )
        val fromView = allManagedViews.firstOrNull { it.visibility == View.VISIBLE }

        val toView: View = when {
            currentTab == MainTab.SETTINGS -> {
                transientPageContainer.removeAllViews()
                transientPageContainer.addView(buildSettingsTabView())
                transientPageContainer
            }
            currentTab == MainTab.CONTACT_PROFILE -> {
                val target = activeContactProfile
                val profileView = if (target != null && ::googleContactsController.isInitialized) {
                    googleContactsController.buildRichContactProfileView(
                        number = target.number,
                        name = target.name,
                        contactId = target.contactId,
                        lookupKey = target.lookupKey,
                        onBack = { closeInAppContactProfile() }
                    )
                } else {
                    buildInAppContactProfileView()
                }
                transientPageContainer.removeAllViews()
                transientPageContainer.addView(profileView)
                transientPageContainer
            }
            currentTab == MainTab.CONTACTS -> {
                var contactsView = cachedContactsTabView
                if (contactsView == null) {
                    contactsView = googleContactsController.buildFullContactsPageView(
                        onBackClick = { switchTabSmooth(previousTabBeforeContacts) }
                    )
                    cachedContactsTabView = contactsView
                    contentContainer.addView(contactsView, 0)
                } else {
                    googleContactsController.populateContactsList()
                }
                contactsView
            }
            currentTab == MainTab.MESSAGES -> {
                var msgsView = cachedMessagesTabView
                if (msgsView == null) {
                    msgsView = messagesController.buildMessagesTabView()
                    cachedMessagesTabView = msgsView
                    contentContainer.addView(msgsView, 0)
                } else {
                    messagesController.onCacheUpdated()
                }
                msgsView
            }
            isSearchOverlayOpen -> {
                transientPageContainer.removeAllViews()
                transientPageContainer.addView(buildContactSearchView())
                transientPageContainer
            }
            else -> {
                val sig = computeRecentsSignature(callLogs)
                var recentsView = cachedRecentsTabView
                if (recentsView == null || sig != lastBuiltRecentsSignature || expandedCallCardId != lastBuiltRecentsExpandedId) {
                    recentsView?.let { contentContainer.removeView(it) }
                    activeExpandedHolder = null
                    activeExpandedOuterCard = null
                    val built = buildRecentsTabView(restoreScrollY)
                    cachedRecentsTabView = built
                    lastBuiltRecentsSignature = sig
                    lastBuiltRecentsExpandedId = expandedCallCardId
                    contentContainer.addView(built, 0)
                    recentsView = built
                } else if (restoreScrollY > 0) {
                    recentsScrollViewRef?.scrollTo(0, restoreScrollY)
                }
                recentsView
            }
        }

        // Ensure all other views in contentContainer are cleanly hidden
        for (v in listOfNotNull(cachedRecentsTabView, cachedMessagesTabView, cachedContactsTabView, transientPageContainer)) {
            if (v !== toView && v !== fromView) {
                v.animate().cancel()
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationX = 0f
                v.translationY = 0f
                v.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        }
        if (toView !== transientPageContainer) {
            transientPageContainer.removeAllViews()
        }

        if (animate) {
            animatePageTransition(fromView, toView, transitionDirection)
        } else {
            if (fromView != null && fromView !== toView) {
                fromView.animate().cancel()
                fromView.visibility = View.GONE
                fromView.alpha = 1f
                fromView.translationX = 0f
                fromView.translationY = 0f
                fromView.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            toView.animate().cancel()
            toView.visibility = View.VISIBLE
            toView.alpha = 1f
            toView.translationX = 0f
            toView.translationY = 0f
            toView.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    private fun animatePageTransition(fromView: View?, toView: View, direction: Int) {
        val quinticSpring = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        if (fromView != null && fromView !== toView) {
            fromView.animate().cancel()
            fromView.visibility = View.GONE
            fromView.alpha = 1f
            fromView.translationX = 0f
            fromView.translationY = 0f
            fromView.setLayerType(View.LAYER_TYPE_NONE, null)
        }

        toView.animate().cancel()
        toView.visibility = View.VISIBLE
        toView.alpha = 0f
        if (direction != 0) {
            toView.translationX = direction * dp(18).toFloat()
            toView.translationY = 0f
        } else {
            toView.translationX = 0f
            toView.translationY = dp(14).toFloat()
        }
        toView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        toView.animate()
            .alpha(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(210L)
            .setInterpolator(quinticSpring)
            .withEndAction {
                toView.setLayerType(View.LAYER_TYPE_NONE, null)
                toView.alpha = 1f
                toView.translationX = 0f
                toView.translationY = 0f
            }
            .start()
    }

    // -------------------------------------------------------------------------
    // Floating Bottom Navigation Bar:
    // Left Action Circle + Center Frosted Phone/Messages Pill + Right Search/Contacts Circle
    // -------------------------------------------------------------------------

    private fun rebuildFloatingBottomBar() {
        bottomBarWrapper.removeAllViews()

        // 1. Left floating circle button (#242426, 56dp):
        // - Phone tab: 10-dot T9 keypad icon -> opens T9 Dialpad
        // - Messages tab: + Compose icon -> opens New Message Compose overlay
        // - Contacts tab: + icon -> opens Create Google Contact dialog
        val leftCircle = FrameLayout(this).apply {
            background = ovalBg(NothingColors.CARD_ELEVATED, 0xFF323236.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            if (currentTab == MainTab.MESSAGES || currentTab == MainTab.CONTACTS) {
                addView(
                    CommVectorIconView(
                        this@MainActivity,
                        CommVectorIconView.ICON_COMPOSE_PLUS,
                        NothingColors.TEXT_PRIMARY
                    ).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                    }
                )
            } else {
                addView(
                    TenDotKeypadIconView(this@MainActivity, NothingColors.TEXT_PRIMARY).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                    }
                )
            }
            attachSpringPressEffect(this, 0.92f)
            setOnClickListener {
                vibrateTick()
                when (currentTab) {
                    MainTab.MESSAGES -> messagesController.openComposeOverlay()
                    MainTab.CONTACTS -> googleContactsController.showCreateOrEditContactDialog(existing = null)
                    else -> openDialpadSmooth()
                }
            }
        }
        bottomBarWrapper.addView(leftCircle)

        // 2. Center Frosted Bottom Pill Bar (Phone | Messages side by side with animated active pill indicator)
        val bottomNavPill = FrameLayout(this).apply {
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(30).toFloat()
                setColor(0xD918181C.toInt())
                setStroke(dp(1), 0xFF2E2E34.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
        }

        val isPhoneActive = currentTab == MainTab.RECENTS && !isSearchOverlayOpen
        val isMessagesActive = currentTab == MainTab.MESSAGES
        val newActiveIndex = when {
            isPhoneActive -> 0
            isMessagesActive -> 1
            else -> -1
        }

        if (newActiveIndex != -1) {
            val indicatorTrack = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val activePillIndicator = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(0xFF2A2A30.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            }
            val spacerSlot = Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            }
            if (newActiveIndex == 0) {
                indicatorTrack.addView(activePillIndicator)
                indicatorTrack.addView(spacerSlot)
            } else {
                indicatorTrack.addView(spacerSlot)
                indicatorTrack.addView(activePillIndicator)
            }
            if (lastBottomPillActiveIndex != -1 && lastBottomPillActiveIndex != newActiveIndex) {
                val slideDist = ((resources.displayMetrics.widthPixels - dp(170)) / 2f).coerceAtLeast(dp(72).toFloat())
                activePillIndicator.translationX = (lastBottomPillActiveIndex - newActiveIndex) * slideDist
                activePillIndicator.animate()
                    .translationX(0f)
                    .setDuration(220L)
                    .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
                    .start()
            }
            lastBottomPillActiveIndex = newActiveIndex
            bottomNavPill.addView(indicatorTrack)
        }

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val phoneTabItem = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            attachSpringPressEffect(this, 0.94f)
            setOnClickListener {
                vibrateTick()
                switchTabSmooth(MainTab.RECENTS)
            }
        }
        phoneTabItem.addView(
            CommVectorIconView(
                this,
                CommVectorIconView.ICON_PHONE_HANDSET,
                if (isPhoneActive) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(17), dp(17)).apply {
                    marginEnd = dp(6)
                }
            }
        )
        phoneTabItem.addView(
            TextView(this).apply {
                text = "Phone"
                setTextColor(if (isPhoneActive) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", if (isPhoneActive) Typeface.BOLD else Typeface.NORMAL)
                maxLines = 1
            }
        )
        tabsRow.addView(phoneTabItem)

        val unreadTotal = CommSmsCache.totalUnreadCount()
        val messagesTabItem = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            attachSpringPressEffect(this, 0.94f)
            setOnClickListener {
                vibrateTick()
                switchTabSmooth(MainTab.MESSAGES)
            }
        }
        messagesTabItem.addView(
            CommVectorIconView(
                this,
                CommVectorIconView.ICON_MESSAGES_BUBBLE,
                if (isMessagesActive) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(17), dp(17)).apply {
                    marginEnd = dp(6)
                }
            }
        )
        messagesTabItem.addView(
            TextView(this).apply {
                text = "Messages"
                setTextColor(if (isMessagesActive) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", if (isMessagesActive) Typeface.BOLD else Typeface.NORMAL)
                maxLines = 1
            }
        )
        if (unreadTotal > 0) {
            messagesTabItem.addView(
                TextView(this).apply {
                    text = if (unreadTotal > 99) "99+" else unreadTotal.toString()
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(10).toFloat()
                        setColor(NothingColors.NOTHING_RED)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dp(5)
                    }
                }
            )
        }
        tabsRow.addView(messagesTabItem)
        bottomNavPill.addView(tabsRow)
        bottomBarWrapper.addView(bottomNavPill)

        // 3. Right floating circle button (#242426, 56dp):
        // - Phone tab: opens Reverse-Engineered Google Contacts & Unified Search page
        // - Messages tab: opens Unified Messages & Contacts Search overlay
        val searchCircle = FrameLayout(this).apply {
            background = ovalBg(
                if (isSearchOverlayOpen || currentTab == MainTab.CONTACTS) NothingColors.NOTHING_RED else NothingColors.CARD_ELEVATED,
                0xFF323236.toInt(),
                dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            addView(
                SearchIconView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.92f)
            setOnClickListener {
                vibrateTick()
                when {
                    currentTab == MainTab.MESSAGES -> messagesController.openSearchOverlay()
                    currentTab == MainTab.CONTACTS -> {
                        if (::googleContactsController.isInitialized) {
                            googleContactsController.resetSearch(focusAndShowKeyboard = false)
                        }
                    }
                    isSearchOverlayOpen -> closeContactSearch()
                    else -> openFullContactsPage(focusAndShowKeyboard = false)
                }
            }
            setOnLongClickListener {
                vibrateThresholdDetent()
                when {
                    currentTab == MainTab.MESSAGES -> messagesController.openSearchOverlay()
                    else -> openFullContactsPage(focusAndShowKeyboard = true)
                }
                true
            }
        }
        bottomBarWrapper.addView(searchCircle)
    }

    // -------------------------------------------------------------------------
    // Contact Search View (In-App Contacts & Multi-Account Google Sync)
    // -------------------------------------------------------------------------

    private fun buildContactSearchView(): View {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(120))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val query = searchQuery.trim()
        val queryDigits = normalizePhoneDigits(query)
        val queryTokens = query.lowercase(Locale.US).split(Regex("\\s+")).filter { it.isNotBlank() }

        val matchedContacts = if (query.isEmpty()) {
            contacts.toList()
        } else {
            contacts.mapNotNull { c ->
                val nameLower = c.name.lowercase(Locale.US)
                val nameWords = nameLower.split(Regex("[\\s._-]+")).filter { it.isNotEmpty() }
                val allTokensMatch = queryTokens.isNotEmpty() && queryTokens.all { tok ->
                    val tokDigits = normalizePhoneDigits(tok)
                    nameLower.contains(tok) ||
                        c.number.contains(tok, ignoreCase = true) ||
                        (tokDigits.isNotEmpty() && (
                            c.normalizedDigits.contains(tokDigits) ||
                                c.t9NameDigits.contains(tokDigits) ||
                                c.t9Initials.contains(tokDigits)
                            ))
                }
                val directMatch = nameLower.contains(query.lowercase(Locale.US)) ||
                    c.number.contains(query, ignoreCase = true) ||
                    (queryDigits.isNotEmpty() && (
                        c.normalizedDigits.contains(queryDigits) ||
                            c.t9NameDigits.contains(queryDigits) ||
                            c.t9Initials.contains(queryDigits)
                        ))
                if (!allTokensMatch && !directMatch) {
                    null
                } else {
                    val qLower = query.lowercase(Locale.US)
                    val score = when {
                        nameLower == qLower -> 100
                        nameLower.startsWith(qLower) -> 95
                        nameWords.any { it.startsWith(qLower) } -> 90
                        queryTokens.size > 1 && queryTokens.all { tok -> nameWords.any { w -> w.startsWith(tok) } } -> 88
                        queryDigits.isNotEmpty() && c.normalizedDigits.takeLast(10).startsWith(queryDigits) -> 85
                        nameLower.contains(qLower) -> 78
                        allTokensMatch -> 74
                        else -> 65
                    }
                    score to c
                }
            }.sortedWith(
                compareByDescending<Pair<Int, ContactEntry>> { it.first }
                    .thenBy { it.second.name.lowercase(Locale.US) }
            ).map { it.second }
        }

        // Google Contacts Sync Status + Create Contact Action Row (No Emojis!)
        val syncBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(0xFF121215.toInt(), dp(16).toFloat(), 0xFF26262B.toInt(), dp(1))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                vibrateTick()
                requestGoogleContactsSyncAllAccounts(showToast = true)
                reloadDeviceDataAsync(forceUiCheck = true)
            }
        }
        syncBanner.addView(
            NothingVectorIconView(this, NothingVectorIconView.ICON_SYNC, NothingColors.CALL_GREEN).apply {
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) }
            }
        )
        val accountsSummary = discoverGoogleAccounts().take(2).joinToString(" · ")
        val syncTv = TextView(this).apply {
            text = "Google Contacts: $accountsSummary"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        syncBanner.addView(syncTv)

        val newContactChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(NothingColors.CARD_ELEVATED, dp(10).toFloat(), 0xFF34343C.toInt(), dp(1))
            setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener {
                vibrateTick()
                showCreateGoogleContactDialog(if (queryDigits.length >= 3) query else "", if (queryDigits.isEmpty()) query else "")
            }
        }
        newContactChip.addView(
            NothingVectorIconView(this, NothingVectorIconView.ICON_USER_PLUS, NothingColors.TEXT_PRIMARY).apply {
                layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(5) }
            }
        )
        newContactChip.addView(
            TextView(this).apply {
                text = "NEW"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
            }
        )
        syncBanner.addView(newContactChip)
        list.addView(syncBanner)

        val headerTv = TextView(this).apply {
            text = if (query.isEmpty()) {
                "All Contacts (${matchedContacts.size})"
            } else {
                "Matching Contacts (${matchedContacts.size})"
            }
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(6), dp(2), dp(6), dp(8))
        }
        list.addView(headerTv)

        if (queryDigits.length >= 3 && findContactByNumber(query) == null) {
            list.addView(buildNewNumberContactPromptCard(query))
        }

        if (matchedContacts.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = if (query.isEmpty()) {
                    "No contacts found on device."
                } else {
                    "No contacts matching \"$query\""
                }
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(32), dp(20), dp(20))
            }
            list.addView(emptyTv)
        } else {
            for (contact in matchedContacts) {
                list.addView(createContactSuggestionCard(contact))
            }
        }

        scroll.addView(list)
        return scroll
    }

    private fun createContactSuggestionCard(contact: ContactEntry): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(22).toFloat())
            setPadding(dp(14), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }
            setOnClickListener {
                vibrateTick()
                openInAppContactProfile(contact.number, contact.name, contact.contactId, contact.lookupKey)
            }
            setOnLongClickListener {
                vibrateTick()
                showContactOptionsDialog(contact)
                true
            }
        }

        // Tapping profile icon opens our built-in Nothing Contact Profile Page (no external Google Contacts app chooser!)
        val avatar = DotMatrixAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(14) }
            setAvatar(contact.name, false)
            isClickable = true
            setOnClickListener {
                vibrateTick()
                openInAppContactProfile(contact.number, contact.name, contact.contactId, contact.lookupKey)
            }
        }
        card.addView(avatar)

        val midCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nameView = TextView(this).apply {
            text = contact.name
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        midCol.addView(nameView)

        val accountBadge = if (contact.googleAccounts.isNotEmpty()) {
            " · Synced"
        } else {
            ""
        }
        val subView = TextView(this).apply {
            text = "${contact.number}  ·  ${contact.label}$accountBadge"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(2), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        midCol.addView(subView)
        card.addView(midCol)

        val callIcon = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(
                HandsetIconView(this@MainActivity, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                }
            )
            setOnClickListener {
                vibrateTick()
                initiateRealCall(contact.name, contact.number)
            }
        }
        card.addView(callIcon)

        return card
    }

    // -------------------------------------------------------------------------
    // Built-In Nothing OS In-App Contact Profile & Editor Page (No External App Needed!)
    // -------------------------------------------------------------------------

    private fun buildInAppContactProfileView(): View {
        val target = activeContactProfile ?: ContactProfileTarget("", "")
        val matchedContact = findContactByNumber(target.number)
        val displayName = when {
            matchedContact != null && matchedContact.name.isNotBlank() -> matchedContact.name
            target.name.isNotBlank() -> target.name
            else -> target.number
        }
        val displayNumber = matchedContact?.number?.ifBlank { target.number } ?: target.number
        val isSavedContact = matchedContact != null
        val isBlocked = BlockedNumbersManager.isBlocked(this, displayNumber)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(64))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Hero Contact Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedBg(NothingColors.CARD_DARK, dp(26).toFloat(), 0xFF2B2B32.toInt(), dp(1))
            setPadding(dp(20), dp(24), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val bigAvatar = DotMatrixAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply { bottomMargin = dp(14) }
            setAvatar(displayName.ifBlank { displayNumber }, isBlocked)
        }
        heroCard.addView(bigAvatar)

        val nameTv = TextView(this).apply {
            text = displayName
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        heroCard.addView(nameTv)

        val numberTv = TextView(this).apply {
            text = displayNumber
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(6))
        }
        heroCard.addView(numberTv)

        val accountsList = discoverGoogleAccounts().take(2).joinToString(" · ")
        val syncStatusTv = TextView(this).apply {
            text = if (isSavedContact) {
                "GOOGLE CONTACTS SYNCED · $accountsList"
            } else {
                "UNSAVED NUMBER · TAP SAVE TO SYNC TO GOOGLE CONTACTS"
            }
            setTextColor(if (isSavedContact) NothingColors.CALL_GREEN else NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(16))
        }
        heroCard.addView(syncStatusTv)

        // 3 Professional Vector Action Pills: Call, Message, Edit / Save Contact (Zero Emojis)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun buildProfileActionPill(
            label: String,
            iconType: Int,
            accentColor: Int,
            bgFill: Int = NothingColors.CARD_ELEVATED,
            onClick: () -> Unit
        ): View {
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = roundedBg(bgFill, dp(16).toFloat(), 0xFF34343C.toInt(), dp(1))
                setPadding(dp(10), dp(12), dp(10), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    vibrateTick()
                    onClick()
                }
            }
            pill.addView(
                NothingVectorIconView(this, iconType, accentColor).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(7) }
                }
            )
            pill.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(accentColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            return pill
        }

        actionRow.addView(
            buildProfileActionPill("Call", NothingVectorIconView.ICON_CALL, NothingColors.CALL_GREEN) {
                initiateRealCall(displayName, displayNumber)
            }
        )
        actionRow.addView(
            buildProfileActionPill("Message", NothingVectorIconView.ICON_MESSAGE, NothingColors.TEXT_PRIMARY) {
                openSmsMessage(displayNumber)
            }
        )
        actionRow.addView(
            buildProfileActionPill(
                if (isSavedContact) "Edit" else "Save",
                if (isSavedContact) NothingVectorIconView.ICON_EDIT else NothingVectorIconView.ICON_USER_PLUS,
                NothingColors.TEXT_PRIMARY
            ) {
                if (isSavedContact) {
                    showInAppEditContactDialog(matchedContact!!)
                } else {
                    showCreateGoogleContactDialog(displayNumber, if (displayName != displayNumber) displayName else "")
                }
            }
        )
        heroCard.addView(actionRow)
        col.addView(heroCard)

        // Contact-Specific Call History Section
        val contactCalls = callLogs.filter { phonesMatch(it.number, displayNumber) }
        val historyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(22).toFloat(), 0xFF26262C.toInt(), dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val histHeader = TextView(this).apply {
            text = "CALL HISTORY (${contactCalls.size})"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, dp(8))
        }
        historyCard.addView(histHeader)

        if (contactCalls.isEmpty()) {
            historyCard.addView(
                TextView(this).apply {
                    text = "No call history with $displayNumber"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(0, dp(8), 0, dp(8))
                }
            )
        } else {
            contactCalls.take(25).forEachIndexed { idx, item ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(9), 0, dp(9))
                }
                val dirLabel = when {
                    item.isMissed -> "↙ Missed"
                    item.type == CallLog.Calls.OUTGOING_TYPE -> "↗ Outgoing"
                    else -> "↙ Incoming"
                }
                row.addView(
                    TextView(this).apply {
                        text = dirLabel
                        setTextColor(if (item.isMissed) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        layoutParams = LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                )
                val durPart = if (item.durationSec > 0L) " · ${formatDurationShort(item.durationSec)}" else ""
                row.addView(
                    TextView(this).apply {
                        text = "${item.formattedFullDateTime}$durPart"
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                )
                val delBtn = TextView(this).apply {
                    text = "✕"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(8), dp(2), dp(4), dp(2))
                    setOnClickListener {
                        vibrateTick()
                        deleteSpecificCallLog(item)
                    }
                }
                row.addView(delBtn)
                historyCard.addView(row)

                if (idx < contactCalls.take(25).size - 1) {
                    historyCard.addView(
                        View(this).apply {
                            setBackgroundColor(0xFF232329.toInt())
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                        }
                    )
                }
            }
        }
        col.addView(historyCard)

        // Contact Management Card (Copy, Add to Existing, Block/Unblock, Delete Contact)
        val manageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(22).toFloat(), 0xFF26262C.toInt(), dp(1))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun buildManageRow(label: String, iconType: Int, color: Int, onClick: () -> Unit): View {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(14), dp(4), dp(14))
                setOnClickListener {
                    vibrateTick()
                    onClick()
                }
            }
            r.addView(
                NothingVectorIconView(this, iconType, color).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(12) }
                }
            )
            r.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(color)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                }
            )
            return r
        }

        manageCard.addView(
            buildManageRow("Copy phone number ($displayNumber)", NothingVectorIconView.ICON_COPY, NothingColors.TEXT_PRIMARY) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("phone", displayNumber))
                Toast.makeText(this, "Copied $displayNumber", Toast.LENGTH_SHORT).show()
            }
        )
        if (!isSavedContact && displayNumber.isNotBlank()) {
            manageCard.addView(
                View(this).apply {
                    setBackgroundColor(0xFF232329.toInt())
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                }
            )
            manageCard.addView(
                buildManageRow("Add $displayNumber to existing contact", NothingVectorIconView.ICON_USER_PLUS, NothingColors.TEXT_PRIMARY) {
                    showInAppAddToExistingContactDialog(displayNumber)
                }
            )
        }
        manageCard.addView(
            View(this).apply {
                setBackgroundColor(0xFF232329.toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            }
        )
        manageCard.addView(
            buildManageRow(
                if (isBlocked) "Unblock $displayNumber" else "Block $displayNumber",
                if (isBlocked) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_BLOCK,
                if (isBlocked) NothingColors.CALL_GREEN else NothingColors.NOTHING_RED
            ) {
                toggleBlockNumber(displayNumber, displayName)
            }
        )
        if (isSavedContact) {
            manageCard.addView(
                View(this).apply {
                    setBackgroundColor(0xFF232329.toInt())
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                }
            )
            manageCard.addView(
                buildManageRow("Delete contact from device & Google Contacts", NothingVectorIconView.ICON_TRASH, NothingColors.NOTHING_RED) {
                    deleteSavedContactFromDevice(matchedContact!!)
                }
            )
        }
        col.addView(manageCard)

        scroll.addView(col)
        return scroll
    }

    // -------------------------------------------------------------------------
    // Recents (Calls) View — In-Place Animated Expandable History/Message,
    // In-App Avatar Contact Profile, Bouncy Haptic Swipe Left=Call / Right=Message
    // -------------------------------------------------------------------------

    private fun buildRecentsTabView(restoreScrollY: Int = 0): View {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        recentsScrollViewRef = scroll

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(110))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        if (prefs.getBoolean("recents_filter", true)) {
            val filterRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(2), dp(2), dp(2), dp(10))
            }
            val filters = listOf(
                0 to "All",
                1 to "Missed",
                2 to "Incoming",
                3 to "Outgoing",
                4 to "Voicemail",
                5 to "Recorded"
            )
            for ((code, label) in filters) {
                val active = recentsFilterType == code
                val chip = TextView(this).apply {
                    text = label
                    setTextColor(if (active) NothingColors.BG_BLACK else NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    background = roundedBg(
                        if (active) NothingColors.TEXT_PRIMARY else NothingColors.CARD_DARK,
                        dp(16).toFloat()
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                    setOnClickListener {
                        vibrateTick()
                        recentsFilterType = code
                        renderTabContentOnly(animate = true)
                    }
                }
                filterRow.addView(chip)
            }
            list.addView(filterRow)
        }

        val voicemails = AiCallScreenAndVoicemailManager.getVoicemails(this)
        val recordings = StealthCallRecorder.getRecordings(this)
        val voicemailByCallId = matchVoicemailsToCalls(callLogs, voicemails).toMutableMap()
        val recordingByCallId = matchRecordingsToCalls(callLogs, recordings).toMutableMap()

        // Synthesize standalone entries for any unlinked Voicemails or Recordings so they are never lost!
        val combinedLogs = callLogs.toMutableList()
        val matchedVmIds = voicemailByCallId.values.map { it.id }.toSet()
        for (vm in voicemails) {
            if (vm.id !in matchedVmIds) {
                if (!vm.audioFilePath.isNullOrBlank()) {
                    val f = File(vm.audioFilePath)
                    if (!f.exists() || f.length() == 0L) continue
                }
                val syntheticCall = CallLogEntry(
                    id = "synth_vm_${vm.id}",
                    name = vm.callerName,
                    number = vm.callerNumber,
                    type = CallLog.Calls.MISSED_TYPE,
                    timestamp = vm.startedAtMs,
                    durationSec = vm.durationSec.toLong(),
                    simLabel = "Voicemail"
                )
                combinedLogs.add(syntheticCall)
                voicemailByCallId[syntheticCall.id] = vm
            }
        }
        val matchedRecIds = recordingByCallId.values.map { it.id }.toSet()
        for (rec in recordings) {
            if (rec.id !in matchedRecIds) {
                val f = File(rec.filePath)
                if (!f.exists() || f.length() == 0L) continue
                val syntheticCall = CallLogEntry(
                    id = "synth_rec_${rec.id}",
                    name = rec.contactName,
                    number = rec.phoneNumber,
                    type = CallLog.Calls.INCOMING_TYPE,
                    timestamp = rec.startedAtMs,
                    durationSec = rec.durationSec.toLong(),
                    simLabel = "Recording"
                )
                combinedLogs.add(syntheticCall)
                recordingByCallId[syntheticCall.id] = rec
            }
        }
        combinedLogs.sortByDescending { it.timestamp }

        val filtered = combinedLogs.filter { entry ->
            when (recentsFilterType) {
                1 -> entry.isMissed || voicemailByCallId.containsKey(entry.id)
                2 -> entry.type == CallLog.Calls.INCOMING_TYPE
                3 -> entry.type == CallLog.Calls.OUTGOING_TYPE
                4 -> voicemailByCallId.containsKey(entry.id)
                5 -> recordingByCallId.containsKey(entry.id)
                else -> true
            }
        }

        if (filtered.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No recent calls"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(64), dp(20), dp(20))
            }
            list.addView(emptyTv)
        } else {
            val initialBatchSize = if (restoreScrollY > 0) 60 else 22
            val firstBatch = filtered.take(initialBatchSize)
            for (entry in firstBatch) {
                val matchedVm = voicemailByCallId[entry.id]
                val matchedRec = recordingByCallId[entry.id]
                list.addView(createVoidCallerCallCard(entry, matchedVm, matchedRec))
            }
            if (filtered.size > initialBatchSize) {
                var nextIdx = initialBatchSize
                val batchAppender = object : Runnable {
                    override fun run() {
                        if (recentsScrollViewRef !== scroll || !list.isAttachedToWindow) return
                        if (isCardTouchActive || isCardAnimActive) {
                            uiHandler.postDelayed(this, 120L)
                            return
                        }
                        val endIdx = minOf(nextIdx + 25, filtered.size)
                        for (i in nextIdx until endIdx) {
                            val entry = filtered[i]
                            val matchedVm = voicemailByCallId[entry.id]
                            val matchedRec = recordingByCallId[entry.id]
                            list.addView(createVoidCallerCallCard(entry, matchedVm, matchedRec))
                        }
                        nextIdx = endIdx
                        if (nextIdx < filtered.size) {
                            uiHandler.postDelayed(this, 48L)
                        }
                    }
                }
                uiHandler.postDelayed(batchAppender, 48L)
            }
        }

        scroll.addView(list)
        if (restoreScrollY > 0) {
            scroll.post { scroll.scrollTo(0, restoreScrollY) }
        }
        lastRenderedRecentsSignature = computeRecentsSignature(callLogs)
        return scroll
    }

    private fun matchVoicemailsToCalls(
        calls: List<CallLogEntry>,
        voicemails: List<VoicemailItem>
    ): Map<String, VoicemailItem> {
        if (calls.isEmpty() || voicemails.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, VoicemailItem>()
        for (vm in voicemails) {
            if (!vm.audioFilePath.isNullOrBlank()) {
                val f = File(vm.audioFilePath)
                if (!f.exists() || f.length() == 0L) continue
            }
            // Voicemail strictly belongs to missed/unanswered incoming calls within 15 minutes
            val candidate = calls.filter { call ->
                call.isMissed && phonesMatch(call.number, vm.callerNumber) &&
                    minOf(abs(call.timestamp - vm.startedAtMs), abs(call.timestamp - vm.createdAtMs)) <= 15 * 60_000L
            }.minByOrNull { call ->
                minOf(abs(call.timestamp - vm.startedAtMs), abs(call.timestamp - vm.createdAtMs))
            }
            if (candidate != null && !result.containsKey(candidate.id)) {
                result[candidate.id] = vm
            }
        }
        return result
    }

    private fun matchRecordingsToCalls(
        calls: List<CallLogEntry>,
        recordings: List<CallRecordingItem>
    ): Map<String, CallRecordingItem> {
        if (calls.isEmpty() || recordings.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, CallRecordingItem>()
        for (rec in recordings) {
            val f = File(rec.filePath)
            if (!f.exists() || f.length() == 0L) continue
            val candidate = calls.filter { call ->
                phonesMatch(call.number, rec.phoneNumber) &&
                    minOf(abs(call.timestamp - rec.startedAtMs), abs(call.timestamp - rec.createdAtMs)) <= 15 * 60_000L
            }.minByOrNull { call ->
                minOf(abs(call.timestamp - rec.startedAtMs), abs(call.timestamp - rec.createdAtMs))
            }
            if (candidate != null && !result.containsKey(candidate.id)) {
                result[candidate.id] = rec
            }
        }
        return result
    }

    private fun createVoidCallerCallCard(
        entry: CallLogEntry,
        voicemail: VoicemailItem? = null,
        recording: CallRecordingItem? = null,
        inDialpad: Boolean = false
    ): View {
        val currentExpandedId = if (inDialpad) dialpadExpandedCallCardId else expandedCallCardId
        val isExpanded = currentExpandedId == entry.id
        val isBlocked = BlockedNumbersManager.isBlocked(this, entry.number)
        val effectiveIsMissed = entry.isMissed

        // Outer FrameLayout wrapper that supports Bouncy Haptic Swipe-Left (Call) and Swipe-Right (Message)
        val swipeWrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }
        }

        // Background layer revealed during horizontal swipe (Professional Vector Badges — No Emojis)
        val swipeBg = FrameLayout(this).apply {
            background = roundedBg(0xFF143820.toInt(), dp(22).toFloat())
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val swipeRightMsgHint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_MESSAGE,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
                }
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = "Message"
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
        }

        val swipeLeftCallHint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = "Call"
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, 0, dp(8), 0)
                }
            )
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_CALL,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                }
            )
        }

        swipeBg.addView(swipeRightMsgHint)
        swipeBg.addView(swipeLeftCallHint)
        swipeWrapper.addView(swipeBg)

        val outerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                if (isExpanded) 0xFF1E1E23.toInt() else NothingColors.CARD_DARK,
                dp(22).toFloat(),
                if (isExpanded) 0xFF34343C.toInt() else Color.TRANSPARENT,
                if (isExpanded) dp(1) else 0
            )
            setPadding(dp(14), dp(14), dp(16), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Holder for the expandable Contact Call History & 3 Quick Actions (animated in-place!)
        val expandedDetailsHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = if (isExpanded) View.VISIBLE else View.GONE
            if (isExpanded) {
                addView(buildExpandedCallDetailsPanel(entry))
            }
        }
        if (isExpanded) {
            if (inDialpad) {
                dialpadActiveExpandedHolder = expandedDetailsHolder
                dialpadActiveExpandedOuterCard = outerCard
            } else {
                activeExpandedHolder = expandedDetailsHolder
                activeExpandedOuterCard = outerCard
            }
        }

        val mainRow = buildSwipeableCallCardMainRow(
            cardView = outerCard,
            expandedHolder = expandedDetailsHolder,
            swipeBg = swipeBg,
            leftCallHint = swipeLeftCallHint,
            rightMsgHint = swipeRightMsgHint,
            entry = entry,
            inDialpad = inDialpad
        )

        // Left: DotMatrixAvatarView — Tapping profile icon opens our Built-In In-App Contact Profile Page!
        val matchedContact = findContactByNumber(entry.number)
        val avatar = DotMatrixAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                marginEnd = dp(14)
            }
            val initialSeed = if (entry.name.isNotBlank()) entry.name else entry.number
            setAvatar(initialSeed, effectiveIsMissed)
            isClickable = true
            setOnClickListener {
                vibrateTick()
                openInAppContactProfile(
                    number = entry.number,
                    name = entry.name,
                    contactId = matchedContact?.contactId ?: 0L,
                    lookupKey = matchedContact?.lookupKey.orEmpty()
                )
            }
        }
        mainRow.addView(avatar)

        // Middle column: Name + HD badge + Blocked badge + direction arrow + "Mobile · 4:49 PM" + Voicemail/Stealth symbols
        val midCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = entry.displayTitle
            setTextColor(if (effectiveIsMissed) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topRow.addView(titleView)

        val hdBadge = TextView(this).apply {
            text = "HD"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = roundedBg(Color.TRANSPARENT, dp(3).toFloat(), NothingColors.TEXT_SECONDARY, dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        topRow.addView(hdBadge)

        if (isBlocked) {
            val blockedBadge = TextView(this).apply {
                text = "BLOCKED"
                setTextColor(NothingColors.NOTHING_RED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = roundedBg(Color.TRANSPARENT, dp(4).toFloat(), NothingColors.NOTHING_RED, dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
            }
            topRow.addView(blockedBadge)
        }

        midCol.addView(topRow)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }

        val arrowText = when {
            effectiveIsMissed -> "↙"
            entry.type == CallLog.Calls.OUTGOING_TYPE -> "↗"
            else -> "↙"
        }
        val arrowView = TextView(this).apply {
            text = arrowText
            setTextColor(if (effectiveIsMissed) NothingColors.NOTHING_RED else NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, dp(6), 0)
        }
        bottomRow.addView(arrowView)

        val subText = TextView(this).apply {
            text = "${entry.simLabel}  ·  ${entry.formattedTime}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        bottomRow.addView(subText)

        // Pre-create inline player holders so clicking a symbol toggles in-place without resetting scroll position
        val vmPlayerHolder = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = if (voicemail != null && expandedVoicemailCallId == entry.id) View.VISIBLE else View.GONE
            if (voicemail != null) {
                addView(buildInlineVoicemailPlayer(voicemail))
            }
        }

        val recPlayerHolder = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = if (recording != null && expandedRecordingCallId == entry.id) View.VISIBLE else View.GONE
            if (recording != null) {
                addView(buildInlineRecordingPlayer(recording))
            }
        }

        if (voicemail != null) {
            val vmSymbolPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(NothingColors.CARD_ELEVATED, dp(12).toFloat(), NothingColors.NOTHING_RED, dp(1))
                setPadding(dp(9), dp(4), dp(9), dp(4))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener {
                    vibrateTick()
                    val nowExpanded = expandedVoicemailCallId != entry.id
                    expandedVoicemailCallId = if (nowExpanded) entry.id else null
                    if (nowExpanded) {
                        expandedRecordingCallId = null
                        recPlayerHolder.visibility = View.GONE
                        vmPlayerHolder.visibility = View.VISIBLE
                        vmPlayerHolder.alpha = 0f
                        vmPlayerHolder.translationY = -dp(4).toFloat()
                        vmPlayerHolder.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(160L)
                            .setInterpolator(DecelerateInterpolator(1.7f))
                            .start()
                    } else {
                        vmPlayerHolder.visibility = View.GONE
                    }
                }
            }
            vmSymbolPill.addView(
                BottomTabIconView(this, 2, NothingColors.NOTHING_RED).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                }
            )
            bottomRow.addView(vmSymbolPill)
        }

        if (recording != null) {
            val recSymbolPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(NothingColors.CARD_ELEVATED, dp(12).toFloat(), NothingColors.TEXT_SECONDARY, dp(1))
                setPadding(dp(9), dp(4), dp(9), dp(4))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                setOnClickListener {
                    vibrateTick()
                    val nowExpanded = expandedRecordingCallId != entry.id
                    expandedRecordingCallId = if (nowExpanded) entry.id else null
                    if (nowExpanded) {
                        expandedVoicemailCallId = null
                        vmPlayerHolder.visibility = View.GONE
                        recPlayerHolder.visibility = View.VISIBLE
                        recPlayerHolder.alpha = 0f
                        recPlayerHolder.translationY = -dp(4).toFloat()
                        recPlayerHolder.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(160L)
                            .setInterpolator(DecelerateInterpolator(1.7f))
                            .start()
                    } else {
                        recPlayerHolder.visibility = View.GONE
                    }
                }
            }
            recSymbolPill.addView(
                BottomTabIconView(this, 3, NothingColors.NOTHING_RED).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                }
            )
            bottomRow.addView(recSymbolPill)
        }

        midCol.addView(bottomRow)
        mainRow.addView(midCol)

        // Right: Handset Call Icon Button (Direct 1-tap call when tapping handset icon)
        val callBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(
                HandsetIconView(this@MainActivity, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                }
            )
            setOnClickListener {
                vibrateTick()
                initiateRealCall(entry.displayTitle, entry.number)
            }
        }
        mainRow.addView(callBtn)
        outerCard.addView(mainRow)

        if (voicemail != null) {
            outerCard.addView(vmPlayerHolder)
        }
        if (recording != null) {
            outerCard.addView(recPlayerHolder)
        }

        // Expandable Contact Call History & 3 Quick Actions Panel
        outerCard.addView(expandedDetailsHolder)

        swipeWrapper.addView(outerCard)
        return swipeWrapper
    }

    /**
     * Smoothly expands or collapses a call card in-place using ValueAnimator + DecelerateInterpolator
     * so there is zero ScrollView rebuild or scroll jump. Supports both Recents and Dialpad Suggested list.
     */
    private fun toggleCallCardExpansionSmooth(
        entry: CallLogEntry,
        outerCard: LinearLayout,
        holder: LinearLayout,
        inDialpad: Boolean = false
    ) {
        if (inDialpad) {
            val currentlyExpanded = dialpadExpandedCallCardId == entry.id
            if (currentlyExpanded) {
                dialpadExpandedCallCardId = null
                animateCollapseHolder(holder, outerCard)
                dialpadActiveExpandedHolder = null
                dialpadActiveExpandedOuterCard = null
                return
            }

            val prevHolder = dialpadActiveExpandedHolder
            val prevOuter = dialpadActiveExpandedOuterCard
            if (prevHolder != null && prevHolder !== holder && prevOuter != null) {
                animateCollapseHolder(prevHolder, prevOuter)
            }

            dialpadExpandedCallCardId = entry.id
            dialpadActiveExpandedHolder = holder
            dialpadActiveExpandedOuterCard = outerCard

            holder.removeAllViews()
            val panel = buildExpandedCallDetailsPanel(entry)
            holder.addView(panel)
            animateExpandHolder(holder, outerCard)
            return
        }

        val currentlyExpanded = expandedCallCardId == entry.id
        if (currentlyExpanded) {
            expandedCallCardId = null
            lastBuiltRecentsExpandedId = null
            animateCollapseHolder(holder, outerCard)
            activeExpandedHolder = null
            activeExpandedOuterCard = null
            return
        }

        // Collapse any previously expanded card smoothly
        val prevHolder = activeExpandedHolder
        val prevOuter = activeExpandedOuterCard
        if (prevHolder != null && prevHolder !== holder && prevOuter != null) {
            animateCollapseHolder(prevHolder, prevOuter)
        }

        expandedCallCardId = entry.id
        lastBuiltRecentsExpandedId = entry.id
        activeExpandedHolder = holder
        activeExpandedOuterCard = outerCard

        holder.removeAllViews()
        val panel = buildExpandedCallDetailsPanel(entry)
        holder.addView(panel)
        animateExpandHolder(holder, outerCard)
    }

    private fun collapseActiveExpandedCardSmooth() {
        val holder = activeExpandedHolder
        val outer = activeExpandedOuterCard
        expandedCallCardId = null
        lastBuiltRecentsExpandedId = null
        activeExpandedHolder = null
        activeExpandedOuterCard = null
        if (holder != null && outer != null) {
            animateCollapseHolder(holder, outer)
        }
    }

    private fun collapseDialpadActiveExpandedCardSmooth() {
        val holder = dialpadActiveExpandedHolder
        val outer = dialpadActiveExpandedOuterCard
        dialpadExpandedCallCardId = null
        dialpadActiveExpandedHolder = null
        dialpadActiveExpandedOuterCard = null
        if (holder != null && outer != null) {
            animateCollapseHolder(holder, outer)
        }
    }

    private fun animateExpandHolder(holder: LinearLayout, outerCard: LinearLayout) {
        isCardAnimActive = true
        outerCard.background = roundedBg(0xFF1E1E23.toInt(), dp(22).toFloat(), 0xFF34343C.toInt(), dp(1))
        holder.visibility = View.VISIBLE
        holder.alpha = 0f
        holder.translationY = -dp(8).toFloat()

        val availWidth = if (outerCard.width > 0) {
            outerCard.width - outerCard.paddingLeft - outerCard.paddingRight
        } else {
            resources.displayMetrics.widthPixels - dp(62)
        }
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            availWidth.coerceAtLeast(dp(260)),
            View.MeasureSpec.EXACTLY
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        holder.measure(widthSpec, heightSpec)
        val targetHeight = holder.measuredHeight.coerceAtLeast(dp(80))

        holder.layoutParams.height = 1
        holder.requestLayout()

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                holder.layoutParams.height = (targetHeight * f).toInt().coerceAtLeast(1)
                holder.alpha = f
                holder.translationY = (1f - f) * (-dp(8).toFloat())
                holder.requestLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    holder.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    holder.alpha = 1f
                    holder.translationY = 0f
                    holder.requestLayout()
                    isCardAnimActive = false
                }

                override fun onAnimationCancel(animation: Animator) {
                    isCardAnimActive = false
                }
            })
        }
        anim.start()
    }

    private fun animateCollapseHolder(holder: LinearLayout, outerCard: LinearLayout) {
        isCardAnimActive = true
        outerCard.background = roundedBg(NothingColors.CARD_DARK, dp(22).toFloat())
        val initialHeight = holder.height.coerceAtLeast(1)
        val anim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 190L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                holder.layoutParams.height = (initialHeight * f).toInt().coerceAtLeast(1)
                holder.alpha = f
                holder.requestLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    holder.visibility = View.GONE
                    holder.removeAllViews()
                    holder.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    holder.alpha = 1f
                    isCardAnimActive = false
                }

                override fun onAnimationCancel(animation: Animator) {
                    isCardAnimActive = false
                }
            })
        }
        anim.start()
    }

    /**
     * Bouncy Haptic Swipe, Long-Press & Tap Gesture Row:
     * - Intercepts horizontal swipes even when starting on child views (avatar, callBtn, pills)
     * - Fires long-press modal anywhere on the row while cancelling pending child click
     * - Crosses swipeTriggerPx -> fires distinct haptic threshold vibration + bouncy badge pop
     * - Elastic rubber-band damping past threshold
     * - Releases after threshold -> snaps back with OvershootInterpolator spring physics & executes Call (Left) or Message (Right)
     * - Tap on row body -> smooth in-place card expansion
     */
    private fun buildSwipeableCallCardMainRow(
        cardView: LinearLayout,
        expandedHolder: LinearLayout,
        swipeBg: FrameLayout,
        leftCallHint: View,
        rightMsgHint: View,
        entry: CallLogEntry,
        inDialpad: Boolean
    ): LinearLayout {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeTriggerPx = dp(74).toFloat()
        val maxDragPx = dp(156).toFloat()

        return object : LinearLayout(this@MainActivity) {
            private var downRawX = 0f
            private var downRawY = 0f
            private var isSwiping = false
            private var thresholdCrossed = false
            private var longPressTriggered = false

            private val longPressRunnable = Runnable {
                if (!isSwiping && !longPressTriggered) {
                    longPressTriggered = true
                    // Cancel any pressed child view so it won't fire performClick on ACTION_UP
                    val cancelEvent = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    super.dispatchTouchEvent(cancelEvent)
                    cancelEvent.recycle()
                    vibrateThresholdDetent()
                    showCallEntryOptionsDialog(entry)
                }
            }

            init {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            private fun updateSwipeTranslation(dx: Float) {
                val absDx = abs(dx)
                // Elastic rubber-band feel after crossing the haptic threshold
                val dampedAbs = if (absDx <= swipeTriggerPx) {
                    absDx * 0.96f
                } else {
                    swipeTriggerPx * 0.96f + (absDx - swipeTriggerPx) * 0.46f
                }
                val clamped = (sign(dx) * dampedAbs).coerceIn(-maxDragPx, maxDragPx)
                cardView.translationX = clamped

                val progress = (absDx / swipeTriggerPx).coerceIn(0f, 1.25f)
                swipeBg.alpha = progress.coerceIn(0f, 1f)

                val activeHint = if (clamped < 0f) leftCallHint else rightMsgHint
                if (clamped < 0f) {
                    // Swiping Left -> Call
                    swipeBg.background = roundedBg(
                        if (thresholdCrossed) 0xFF194B2A.toInt() else 0xFF14351F.toInt(),
                        dp(22).toFloat()
                    )
                    leftCallHint.visibility = View.VISIBLE
                    rightMsgHint.visibility = View.GONE
                } else {
                    // Swiping Right -> Message
                    swipeBg.background = roundedBg(
                        if (thresholdCrossed) 0xFF1C3A5E.toInt() else 0xFF142942.toInt(),
                        dp(22).toFloat()
                    )
                    leftCallHint.visibility = View.GONE
                    rightMsgHint.visibility = View.VISIBLE
                }

                // Haptic detent + bouncy spring pop when crossing threshold!
                if (absDx >= swipeTriggerPx && !thresholdCrossed) {
                    thresholdCrossed = true
                    vibrateThresholdDetent()
                    activeHint.animate()
                        .scaleX(1.18f)
                        .scaleY(1.18f)
                        .setDuration(170)
                        .setInterpolator(OvershootInterpolator(3.4f))
                        .start()
                    cardView.animate()
                        .scaleY(0.98f)
                        .setDuration(110)
                        .withEndAction {
                            cardView.animate().scaleY(1f).setDuration(140).setInterpolator(OvershootInterpolator(2.5f)).start()
                        }
                        .start()
                } else if (absDx < swipeTriggerPx * 0.88f && thresholdCrossed) {
                    thresholdCrossed = false
                    vibrateTick()
                    activeHint.animate()
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(130)
                        .start()
                } else if (!thresholdCrossed) {
                    val preScale = (0.72f + 0.28f * progress.coerceIn(0f, 1f))
                    activeHint.scaleX = preScale
                    activeHint.scaleY = preScale
                }
            }

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        isCardTouchActive = true
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        isSwiping = false
                        thresholdCrossed = false
                        longPressTriggered = false
                        cardView.animate().cancel()
                        swipeBg.animate().cancel()
                        uiHandler.removeCallbacks(longPressRunnable)
                        uiHandler.postDelayed(
                            longPressRunnable,
                            ViewConfiguration.getLongPressTimeout().toLong()
                        )
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            uiHandler.removeCallbacks(longPressRunnable)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        uiHandler.removeCallbacks(longPressRunnable)
                        if (longPressTriggered) {
                            isCardTouchActive = false
                            return true
                        }
                    }
                }
                val handled = super.dispatchTouchEvent(ev)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    isCardTouchActive = false
                }
                return handled
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (longPressTriggered || isSwiping) return true
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.12f) {
                        isSwiping = true
                        uiHandler.removeCallbacks(longPressRunnable)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        updateSwipeTranslation(dx)
                        return true
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> return true
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!isSwiping && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            uiHandler.removeCallbacks(longPressRunnable)
                            if (abs(dx) > abs(dy) * 1.12f) {
                                isSwiping = true
                                parent?.requestDisallowInterceptTouchEvent(true)
                            }
                        }
                        if (isSwiping) {
                            updateSwipeTranslation(dx)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        uiHandler.removeCallbacks(longPressRunnable)
                        val dx = event.rawX - downRawX

                        // Buttery smooth bouncy spring snap-back
                        cardView.animate()
                            .translationX(0f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(340)
                            .setInterpolator(OvershootInterpolator(2.35f))
                            .start()
                        swipeBg.animate()
                            .alpha(0f)
                            .setDuration(240)
                            .start()

                        if (isSwiping) {
                            if (thresholdCrossed || abs(dx) >= swipeTriggerPx) {
                                if (dx < 0f) {
                                    // Swiped Left past threshold -> Call
                                    vibrateThresholdDetent()
                                    initiateRealCall(entry.displayTitle, entry.number)
                                } else {
                                    // Swiped Right past threshold -> Message
                                    vibrateThresholdDetent()
                                    openSmsMessage(entry.number)
                                }
                            }
                        } else if (!longPressTriggered) {
                            // Tapped card -> Buttery smooth in-place expand / collapse
                            vibrateTick()
                            toggleCallCardExpansionSmooth(entry, cardView, expandedHolder, inDialpad)
                        }
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        uiHandler.removeCallbacks(longPressRunnable)
                        cardView.animate()
                            .translationX(0f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(260)
                            .setInterpolator(OvershootInterpolator(2.0f))
                            .start()
                        swipeBg.animate().alpha(0f).setDuration(180).start()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }
    }

    /**
     * Expanded panel inside a Call Card showing:
     * 1) Exactly 3 Professional Vector Quick Actions: Message, Call, Contact/Save (Block removed as requested!)
     * 2) Full Call History of that specific contact/phone number with per-item Delete option
     */
    private fun buildExpandedCallDetailsPanel(entry: CallLogEntry): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF101013.toInt(), dp(16).toFloat(), 0xFF2B2B30.toInt(), dp(1))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        // 3 Balanced Action Pills: Message, Call, Contact (or Save) — No Block button here, Zero Emojis!
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val matchedContact = findContactByNumber(entry.number)

        fun buildVectorActionChip(
            label: String,
            iconType: Int,
            accentColor: Int = NothingColors.TEXT_PRIMARY,
            onClick: () -> Unit
        ): View {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedBg(NothingColors.CARD_ELEVATED, dp(14).toFloat(), 0xFF323238.toInt(), dp(1))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    vibrateTick()
                    onClick()
                }
            }
            chip.addView(
                NothingVectorIconView(this, iconType, accentColor).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
                }
            )
            chip.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(accentColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            return chip
        }

        actionsRow.addView(
            buildVectorActionChip("Message", NothingVectorIconView.ICON_MESSAGE) {
                openSmsMessage(entry.number)
            }
        )
        actionsRow.addView(
            buildVectorActionChip("Call", NothingVectorIconView.ICON_CALL, NothingColors.CALL_GREEN) {
                initiateRealCall(entry.displayTitle, entry.number)
            }
        )
        actionsRow.addView(
            buildVectorActionChip(
                if (matchedContact != null) "Contact" else "Save",
                if (matchedContact != null) NothingVectorIconView.ICON_USER else NothingVectorIconView.ICON_USER_PLUS
            ) {
                openInAppContactProfile(
                    number = entry.number,
                    name = entry.name,
                    contactId = matchedContact?.contactId ?: 0L,
                    lookupKey = matchedContact?.lookupKey.orEmpty()
                )
            }
        )
        panel.addView(actionsRow)

        // Contact-Specific Call Log History
        val contactHistory = callLogs.filter { phonesMatch(it.number, entry.number) }
        val historyHeader = TextView(this).apply {
            text = "CALL HISTORY (${contactHistory.size})  ·  ${entry.number}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        panel.addView(historyHeader)

        contactHistory.take(10).forEachIndexed { idx, histItem ->
            val histRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }

            val dirArrow = when {
                histItem.isMissed -> "↙ Missed"
                histItem.type == CallLog.Calls.OUTGOING_TYPE -> "↗ Outgoing"
                else -> "↙ Incoming"
            }
            val typeTv = TextView(this).apply {
                text = dirArrow
                setTextColor(if (histItem.isMissed) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            histRow.addView(typeTv)

            val durStr = if (histItem.durationSec > 0L) {
                " · ${formatDurationShort(histItem.durationSec)}"
            } else {
                ""
            }
            val dateDurTv = TextView(this).apply {
                text = "${histItem.formattedFullDateTime}$durStr"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            histRow.addView(dateDurTv)

            val delItemBtn = TextView(this).apply {
                text = "✕"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                setOnClickListener {
                    vibrateTick()
                    deleteSpecificCallLog(histItem)
                }
            }
            histRow.addView(delItemBtn)
            panel.addView(histRow)

            if (idx < contactHistory.take(10).size - 1) {
                val div = View(this).apply {
                    setBackgroundColor(0xFF222226.toInt())
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                }
                panel.addView(div)
            }
        }

        return panel
    }

    private fun formatDurationShort(sec: Long): String {
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0) "${m}m ${s}s" else "${s}s"
    }

    /**
     * Custom Canvas-drawn Play / Stop vector icon inside the compact OEM inline audio capsule.
     * Zero ASCII text ("▶" / "■") — renders anti-aliased geometric vector shapes.
     */
    private class InlineAudioPlayStopIconView(
        context: Context,
        var isPlayingState: Boolean = false
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NothingColors.TEXT_PRIMARY
            style = Paint.Style.FILL
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val path = Path()
        private val rect = RectF()

        fun setPlaying(playing: Boolean) {
            if (isPlayingState != playing) {
                isPlayingState = playing
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val dp = resources.displayMetrics.density
            if (isPlayingState) {
                val pad = w * 0.27f
                rect.set(pad, pad, w - pad, h - pad)
                canvas.drawRoundRect(rect, 2.0f * dp, 2.0f * dp, paint)
            } else {
                path.reset()
                path.moveTo(w * 0.32f, h * 0.22f)
                path.lineTo(w * 0.76f, h * 0.50f)
                path.lineTo(w * 0.32f, h * 0.78f)
                path.close()
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun ensureNonFlatWaveform(raw: FloatArray): FloatArray {
        if (raw.isNotEmpty() && raw.any { it > 0.05f }) return raw
        return floatArrayOf(
            0.22f, 0.38f, 0.54f, 0.34f, 0.68f, 0.82f, 0.46f, 0.60f,
            0.76f, 0.42f, 0.30f, 0.64f, 0.88f, 0.52f, 0.36f, 0.72f,
            0.58f, 0.40f, 0.66f, 0.80f, 0.48f, 0.32f, 0.56f, 0.28f
        )
    }

    private fun buildInlineVoicemailPlayer(vm: VoicemailItem): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF111115.toInt(), dp(14).toFloat(), 0xFF26262E.toInt(), dp(1))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val playerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val playIconView = InlineAudioPlayStopIconView(this, StealthCallRecorder.isPlaying(vm.id)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
        }

        val playCircleBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                marginEnd = dp(10)
            }
            addView(playIconView)
        }

        val totalSecs = vm.durationSec.coerceAtLeast(1)
        val totalDurStr = String.format(Locale.US, "%d:%02d", totalSecs / 60, totalSecs % 60)

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }

        val metaTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val labelTv = TextView(this).apply {
            text = "Voicemail"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaTopRow.addView(labelTv)

        val durationTv = TextView(this).apply {
            text = totalDurStr
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        metaTopRow.addView(durationTv)
        centerCol.addView(metaTopRow)

        val waveView = WaveformScrubberView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(22)
            ).apply { topMargin = dp(3) }
            setAmplitudes(ensureNonFlatWaveform(vm.waveform))
            onSeekListener = { progress ->
                setProgress(progress)
                val curSec = (progress * totalSecs).toInt().coerceIn(0, totalSecs)
                durationTv.text = String.format(Locale.US, "%d:%02d / %s", curSec / 60, curSec % 60, totalDurStr)
                StealthCallRecorder.seekPlayback(progress)
            }
        }
        centerCol.addView(waveView)

        fun applyPlayBtnStyle(playing: Boolean) {
            playIconView.setPlaying(playing)
            playCircleBtn.background = roundedBg(
                if (playing) NothingColors.NOTHING_RED else 0xFF222228.toInt(),
                dp(16).toFloat(),
                if (playing) NothingColors.NOTHING_RED else 0xFF34343E.toInt(),
                dp(1)
            )
            if (!playing) {
                durationTv.text = totalDurStr
            }
        }
        applyPlayBtnStyle(StealthCallRecorder.isPlaying(vm.id))

        playCircleBtn.setOnClickListener {
            vibrateTick()
            val audioPath = vm.audioFilePath
            if (!audioPath.isNullOrBlank() && File(audioPath).exists()) {
                if (StealthCallRecorder.isPlaying(vm.id)) {
                    StealthCallRecorder.stopPlayback()
                    waveView.setProgress(0f)
                    applyPlayBtnStyle(false)
                } else {
                    applyPlayBtnStyle(true)
                    StealthCallRecorder.playAudioFile(
                        filePath = audioPath,
                        itemId = vm.id,
                        onProgress = { p ->
                            runOnUiThread {
                                waveView.setProgress(p)
                                val curSec = (p * totalSecs).toInt().coerceIn(0, totalSecs)
                                durationTv.text = String.format(Locale.US, "%d:%02d", curSec / 60, curSec % 60)
                            }
                        },
                        onComplete = {
                            runOnUiThread {
                                waveView.setProgress(0f)
                                applyPlayBtnStyle(false)
                            }
                        }
                    )
                }
            } else {
                if (activeVoicemailWaveView === waveView) {
                    uiHandler.removeCallbacks(voicemailPlaybackTicker)
                    activeVoicemailWaveView = null
                    waveView.setProgress(0f)
                    applyPlayBtnStyle(false)
                } else {
                    applyPlayBtnStyle(true)
                    activeVoicemailWaveView = waveView
                    voicemailAnimProgress = 0f
                    uiHandler.removeCallbacks(voicemailPlaybackTicker)
                    uiHandler.post(voicemailPlaybackTicker)
                    translator.speakText(
                        vm.englishTranscript.ifBlank { vm.nativeTranscript },
                        SupportedLanguage.ENGLISH
                    ) {
                        uiHandler.removeCallbacks(voicemailPlaybackTicker)
                        activeVoicemailWaveView = null
                        waveView.setProgress(0f)
                        applyPlayBtnStyle(false)
                    }
                }
            }
        }

        val deleteCircleBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            background = roundedBg(0xFF1B1B20.toInt(), dp(14).toFloat(), 0xFF2C2C34.toInt(), dp(1))
            addView(
                NothingVectorIconView(this@MainActivity, NothingVectorIconView.ICON_TRASH, NothingColors.TEXT_SECONDARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER)
                }
            )
            setOnClickListener {
                vibrateTick()
                StealthCallRecorder.stopPlayback()
                AiCallScreenAndVoicemailManager.deleteVoicemail(this@MainActivity, vm.id)
                expandedVoicemailCallId = null
                renderTabContentOnly(animate = false)
            }
        }

        playerRow.addView(playCircleBtn)
        playerRow.addView(centerCol)
        playerRow.addView(deleteCircleBtn)
        box.addView(playerRow)

        val cleanTranscript = vm.englishTranscript.trim().takeIf {
            it.isNotEmpty() && !it.startsWith("Voicemail recorded", ignoreCase = true)
        } ?: vm.nativeTranscript.trim().takeIf {
            it.isNotEmpty() && !it.startsWith("Voicemail recorded", ignoreCase = true)
        }

        if (!cleanTranscript.isNullOrBlank()) {
            val transcriptTv = TextView(this).apply {
                text = cleanTranscript
                setTextColor(0xFFB8B8C0.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(5), dp(2), dp(1))
            }
            box.addView(transcriptTv)
        }

        return box
    }

    private fun buildInlineRecordingPlayer(rec: CallRecordingItem): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(0xFF111115.toInt(), dp(14).toFloat(), 0xFF26262E.toInt(), dp(1))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val playIconView = InlineAudioPlayStopIconView(this, StealthCallRecorder.isPlaying(rec.id)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
        }

        val playCircleBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                marginEnd = dp(10)
            }
            addView(playIconView)
        }

        val totalSecs = rec.durationSec.coerceAtLeast(1)
        val totalDurStr = String.format(Locale.US, "%d:%02d", totalSecs / 60, totalSecs % 60)

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }

        val metaTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val labelTv = TextView(this).apply {
            text = "Call recording"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaTopRow.addView(labelTv)

        val durationTv = TextView(this).apply {
            text = totalDurStr
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        metaTopRow.addView(durationTv)
        centerCol.addView(metaTopRow)

        val scrubber = WaveformScrubberView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(22)
            ).apply { topMargin = dp(3) }
            setAmplitudes(ensureNonFlatWaveform(rec.amplitudes))
            onSeekListener = { progress ->
                setProgress(progress)
                val curSec = (progress * totalSecs).toInt().coerceIn(0, totalSecs)
                durationTv.text = String.format(Locale.US, "%d:%02d / %s", curSec / 60, curSec % 60, totalDurStr)
                StealthCallRecorder.seekPlayback(progress)
            }
        }
        centerCol.addView(scrubber)

        fun applyPlayBtnStyle(playing: Boolean) {
            playIconView.setPlaying(playing)
            playCircleBtn.background = roundedBg(
                if (playing) NothingColors.NOTHING_RED else 0xFF222228.toInt(),
                dp(16).toFloat(),
                if (playing) NothingColors.NOTHING_RED else 0xFF34343E.toInt(),
                dp(1)
            )
            if (!playing) {
                durationTv.text = totalDurStr
            }
        }
        applyPlayBtnStyle(StealthCallRecorder.isPlaying(rec.id))

        playCircleBtn.setOnClickListener {
            vibrateTick()
            if (StealthCallRecorder.isPlaying(rec.id)) {
                StealthCallRecorder.stopPlayback()
                scrubber.setProgress(0f)
                applyPlayBtnStyle(false)
            } else {
                applyPlayBtnStyle(true)
                StealthCallRecorder.playRecording(
                    context = this@MainActivity,
                    item = rec,
                    onProgress = { p ->
                        runOnUiThread {
                            scrubber.setProgress(p)
                            val curSec = (p * totalSecs).toInt().coerceIn(0, totalSecs)
                            durationTv.text = String.format(Locale.US, "%d:%02d", curSec / 60, curSec % 60)
                        }
                    },
                    onComplete = {
                        runOnUiThread {
                            scrubber.setProgress(0f)
                            applyPlayBtnStyle(false)
                        }
                    }
                )
            }
        }

        val deleteCircleBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            background = roundedBg(0xFF1B1B20.toInt(), dp(14).toFloat(), 0xFF2C2C34.toInt(), dp(1))
            addView(
                NothingVectorIconView(this@MainActivity, NothingVectorIconView.ICON_TRASH, NothingColors.TEXT_SECONDARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER)
                }
            )
            setOnClickListener {
                vibrateTick()
                StealthCallRecorder.stopPlayback()
                StealthCallRecorder.deleteRecording(this@MainActivity, rec.id)
                expandedRecordingCallId = null
                renderTabContentOnly(animate = false)
            }
        }

        box.addView(playCircleBtn)
        box.addView(centerCol)
        box.addView(deleteCircleBtn)

        return box
    }

    // -------------------------------------------------------------------------
    // Professional Vector-Styled Nothing OS Dark Modals & In-App Contact Management
    // (Zero Emojis, Zero External Contacts App Choosers!)
    // -------------------------------------------------------------------------

    private data class NothingDialogOption(
        val label: String,
        val iconType: Int,
        val isDestructive: Boolean = false,
        val onClick: () -> Unit
    )

    private fun showNothingOptionsDialog(
        title: String,
        subtitle: String = "",
        options: List<NothingDialogOption>
    ) {
        val dialog = AlertDialog.Builder(this).create()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF1A1A1E.toInt(), dp(24).toFloat(), 0xFF33333A.toInt(), dp(1))
            setPadding(dp(20), dp(20), dp(20), dp(14))
        }

        val titleTv = TextView(this).apply {
            text = title
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        card.addView(titleTv)

        if (subtitle.isNotBlank()) {
            val subTv = TextView(this).apply {
                text = subtitle
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, dp(12))
            }
            card.addView(subTv)
        } else {
            titleTv.setPadding(0, 0, 0, dp(12))
        }

        val divTop = View(this).apply {
            setBackgroundColor(0xFF2B2B30.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(8)
            }
        }
        card.addView(divTop)

        options.forEach { opt ->
            val tint = if (opt.isDestructive) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY
            val itemRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = roundedBg(0xFF232328.toInt(), dp(14).toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
                setOnClickListener {
                    vibrateTick()
                    dialog.dismiss()
                    opt.onClick()
                }
            }
            itemRow.addView(
                NothingVectorIconView(this, opt.iconType, tint).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(12) }
                }
            )
            itemRow.addView(
                TextView(this).apply {
                    text = opt.label
                    setTextColor(tint)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                }
            )
            card.addView(itemRow)
        }

        dialog.setView(card)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun showCallEntryOptionsDialog(entry: CallLogEntry) {
        val isBlocked = BlockedNumbersManager.isBlocked(this, entry.number)
        val matchedContact = findContactByNumber(entry.number)
        val opts = listOf(
            NothingDialogOption(
                label = "Delete this call log",
                iconType = NothingVectorIconView.ICON_TRASH,
                isDestructive = true
            ) {
                deleteSpecificCallLog(entry)
            },
            NothingDialogOption(
                label = if (isBlocked) "Unblock ${entry.number}" else "Block ${entry.number}",
                iconType = if (isBlocked) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_BLOCK,
                isDestructive = !isBlocked
            ) {
                toggleBlockNumber(entry.number, entry.displayTitle)
            },
            NothingDialogOption(
                label = "Send message to ${entry.number}",
                iconType = NothingVectorIconView.ICON_MESSAGE
            ) {
                openSmsMessage(entry.number)
            },
            NothingDialogOption(
                label = if (matchedContact != null) "View contact (${matchedContact.name})" else "Create new Google Contact",
                iconType = if (matchedContact != null) NothingVectorIconView.ICON_USER else NothingVectorIconView.ICON_USER_PLUS
            ) {
                if (matchedContact != null) {
                    openInAppContactProfile(
                        entry.number,
                        entry.name,
                        matchedContact.contactId,
                        matchedContact.lookupKey
                    )
                } else {
                    showCreateGoogleContactDialog(entry.number, entry.name)
                }
            },
            NothingDialogOption(
                label = "Add ${entry.number} to existing contact",
                iconType = NothingVectorIconView.ICON_USER_PLUS
            ) {
                showInAppAddToExistingContactDialog(entry.number)
            },
            NothingDialogOption(
                label = "Copy phone number",
                iconType = NothingVectorIconView.ICON_COPY
            ) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("phone", entry.number))
                Toast.makeText(this, "Copied ${entry.number}", Toast.LENGTH_SHORT).show()
            },
            NothingDialogOption(
                label = "Delete all call logs for ${entry.displayTitle}",
                iconType = NothingVectorIconView.ICON_TRASH,
                isDestructive = true
            ) {
                deleteAllCallLogsForNumber(entry.number, entry.displayTitle)
            }
        )
        showNothingOptionsDialog(
            title = entry.displayTitle,
            subtitle = "${entry.number} · ${entry.formattedFullDateTime}",
            options = opts
        )
    }

    private fun showContactOptionsDialog(contact: ContactEntry) {
        val isBlocked = BlockedNumbersManager.isBlocked(this, contact.number)
        val opts = listOf(
            NothingDialogOption(
                label = "Open contact profile",
                iconType = NothingVectorIconView.ICON_USER
            ) {
                openInAppContactProfile(contact.number, contact.name, contact.contactId, contact.lookupKey)
            },
            NothingDialogOption(
                label = "Edit contact",
                iconType = NothingVectorIconView.ICON_EDIT
            ) {
                showInAppEditContactDialog(contact)
            },
            NothingDialogOption(
                label = "Call ${contact.number}",
                iconType = NothingVectorIconView.ICON_CALL
            ) {
                initiateRealCall(contact.name, contact.number)
            },
            NothingDialogOption(
                label = "Send message to ${contact.number}",
                iconType = NothingVectorIconView.ICON_MESSAGE
            ) {
                openSmsMessage(contact.number)
            },
            NothingDialogOption(
                label = if (isBlocked) "Unblock ${contact.number}" else "Block ${contact.number}",
                iconType = if (isBlocked) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_BLOCK,
                isDestructive = !isBlocked
            ) {
                toggleBlockNumber(contact.number, contact.name)
            },
            NothingDialogOption(
                label = "Copy phone number",
                iconType = NothingVectorIconView.ICON_COPY
            ) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("phone", contact.number))
                Toast.makeText(this, "Copied ${contact.number}", Toast.LENGTH_SHORT).show()
            }
        )
        showNothingOptionsDialog(
            title = contact.name,
            subtitle = contact.number,
            options = opts
        )
    }

    private fun deleteSpecificCallLog(entry: CallLogEntry) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                contentResolver.delete(
                    CallLog.Calls.CONTENT_URI,
                    "${CallLog.Calls._ID} = ?",
                    arrayOf(entry.id)
                )
            }
        } catch (_: Exception) {}
        callLogs.removeAll { it.id == entry.id }
        if (expandedCallCardId == entry.id) {
            expandedCallCardId = null
        }
        if (dialpadExpandedCallCardId == entry.id) {
            dialpadExpandedCallCardId = null
        }
        lastBuiltRecentsSignature = ""
        lastDialpadSuggestionsSignature = ""
        Toast.makeText(this, "Call log deleted", Toast.LENGTH_SHORT).show()
        val prevScroll = recentsScrollViewRef?.scrollY ?: 0
        renderTabContentOnly(animate = false, restoreScrollY = prevScroll)
        if (isDialpadOpen) {
            updateDialpadSuggestions()
        }
    }

    private fun deleteAllCallLogsForNumber(number: String, title: String) {
        val matchingIds = callLogs.filter { phonesMatch(it.number, number) }.map { it.id }
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                for (id in matchingIds) {
                    contentResolver.delete(
                        CallLog.Calls.CONTENT_URI,
                        "${CallLog.Calls._ID} = ?",
                        arrayOf(id)
                    )
                }
            }
        } catch (_: Exception) {}
        callLogs.removeAll { phonesMatch(it.number, number) }
        expandedCallCardId = null
        dialpadExpandedCallCardId = null
        lastBuiltRecentsSignature = ""
        lastDialpadSuggestionsSignature = ""
        Toast.makeText(this, "Deleted call history for $title", Toast.LENGTH_SHORT).show()
        val prevScroll = recentsScrollViewRef?.scrollY ?: 0
        renderTabContentOnly(animate = false, restoreScrollY = prevScroll)
        if (isDialpadOpen) {
            updateDialpadSuggestions()
        }
    }

    private fun toggleBlockNumber(number: String, displayName: String) {
        if (BlockedNumbersManager.isBlocked(this, number)) {
            BlockedNumbersManager.unblockNumber(this, number)
            Toast.makeText(this, "Unblocked $displayName ($number)", Toast.LENGTH_SHORT).show()
        } else {
            BlockedNumbersManager.blockNumber(this, number)
            Toast.makeText(this, "Blocked $displayName ($number)", Toast.LENGTH_SHORT).show()
        }
        lastBuiltRecentsSignature = ""
        lastDialpadSuggestionsSignature = ""
        val prevScroll = recentsScrollViewRef?.scrollY ?: 0
        renderTabContentOnly(animate = false, restoreScrollY = prevScroll)
        if (isDialpadOpen) {
            updateDialpadSuggestions()
        }
    }

    private fun openSmsMessage(number: String) {
        val clean = number.trim()
        if (clean.isBlank()) return
        switchToMessagesConversation(clean)
    }

    private fun showUnsavedNumberContactPromptDialog(number: String, suggestedName: String = "") {
        showNothingOptionsDialog(
            title = "Save to Contacts",
            subtitle = "$number · Sync to Google Contacts",
            options = listOf(
                NothingDialogOption(
                    label = "Create new contact (Both Google Accounts)",
                    iconType = NothingVectorIconView.ICON_USER_PLUS
                ) {
                    showCreateGoogleContactDialog(number, suggestedName)
                },
                NothingDialogOption(
                    label = "Add to existing contact",
                    iconType = NothingVectorIconView.ICON_USER
                ) {
                    showInAppAddToExistingContactDialog(number)
                },
                NothingDialogOption(
                    label = "Send message to $number",
                    iconType = NothingVectorIconView.ICON_MESSAGE
                ) {
                    openSmsMessage(number)
                }
            )
        )
    }

    /**
     * Built-in In-App Contact Picker to append a phone number to an existing contact
     * and sync to Google Contacts — never launches an external Contacts app!
     */
    private fun showInAppAddToExistingContactDialog(newPhoneNumber: String) {
        val dialog = AlertDialog.Builder(this).create()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF1A1A1E.toInt(), dp(24).toFloat(), 0xFF33333A.toInt(), dp(1))
            setPadding(dp(20), dp(20), dp(20), dp(16))
        }

        val titleTv = TextView(this).apply {
            text = "Add to Existing Contact"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        box.addView(titleTv)

        val subTv = TextView(this).apply {
            text = "Number: $newPhoneNumber · Syncs to Google Contacts"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(3), 0, dp(10))
        }
        box.addView(subTv)

        val filterInput = EditText(this).apply {
            hint = "Filter contacts by name..."
            setTextColor(NothingColors.TEXT_PRIMARY)
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat(), 0xFF34343B.toInt(), dp(1))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        box.addView(filterInput)

        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280)
            )
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        listScroll.addView(listContainer)
        box.addView(listScroll)

        fun populateContactsList(q: String) {
            listContainer.removeAllViews()
            val trimmed = q.trim().lowercase(Locale.US)
            val filtered = if (trimmed.isEmpty()) {
                contacts.take(45)
            } else {
                contacts.filter {
                    it.name.lowercase(Locale.US).contains(trimmed) || it.number.contains(trimmed)
                }.take(45)
            }
            for (c in filtered) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(0xFF232328.toInt(), dp(12).toFloat())
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        vibrateTick()
                        dialog.dismiss()
                        val primaryTwo = discoverGoogleAccounts()
                        saveContactToGoogleAccounts(c.name, newPhoneNumber, primaryTwo)
                        requestGoogleContactsSyncAllAccounts(showToast = false)
                        reloadDeviceDataSync()
                        if (currentTab == MainTab.CONTACT_PROFILE) {
                            activeContactProfile = ContactProfileTarget(newPhoneNumber, c.name, c.contactId, c.lookupKey)
                        }
                        renderTabContentOnly(animate = false)
                        if (isDialpadOpen) updateDialpadSuggestions()
                        Toast.makeText(
                            this@MainActivity,
                            "Added $newPhoneNumber to ${c.name} (Synced to Google Contacts)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                row.addView(
                    NothingVectorIconView(this, NothingVectorIconView.ICON_USER, NothingColors.TEXT_PRIMARY).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
                    }
                )
                row.addView(
                    TextView(this).apply {
                        text = "${c.name}  ·  ${c.number}"
                        setTextColor(NothingColors.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                listContainer.addView(row)
            }
        }

        filterInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populateContactsList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        populateContactsList("")

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat())
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                vibrateTick()
                dialog.dismiss()
            }
        }
        box.addView(cancelBtn)

        dialog.setView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    /**
     * Built-in In-App Contact Editor Dialog (Updates name & phone in ContactsContract and syncs to Google Contacts).
     */
    private fun showInAppEditContactDialog(contact: ContactEntry) {
        val primaryTwo = discoverGoogleAccounts()
        val dialog = AlertDialog.Builder(this).create()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF1A1A1E.toInt(), dp(24).toFloat(), 0xFF33333A.toInt(), dp(1))
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }

        val titleTv = TextView(this).apply {
            text = "Edit Contact"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            setPadding(0, 0, 0, dp(4))
        }
        box.addView(titleTv)

        val syncInfoTv = TextView(this).apply {
            text = "Synced with Google Contacts:\n• ${primaryTwo.joinToString("\n• ")}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, 0, 0, dp(14))
        }
        box.addView(syncInfoTv)

        val nameInput = EditText(this).apply {
            hint = "Full Name"
            setText(contact.name)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat(), 0xFF34343B.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        box.addView(nameInput)

        val phoneInput = EditText(this).apply {
            hint = "Phone Number"
            setText(contact.number)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat(), 0xFF34343B.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        box.addView(phoneInput)

        val saveBtn = TextView(this).apply {
            text = "Save Changes & Sync"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(NothingColors.CALL_GREEN, dp(16).toFloat())
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                vibrateTick()
                val newName = nameInput.text?.toString()?.trim().orEmpty()
                val newPhone = phoneInput.text?.toString()?.trim().orEmpty()
                if (newName.isBlank() || newPhone.isBlank()) {
                    Toast.makeText(this@MainActivity, "Name and phone number required", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                updateExistingContactInDevice(contact, newName, newPhone)
                activeContactProfile = ContactProfileTarget(newPhone, newName, contact.contactId, contact.lookupKey)
                requestGoogleContactsSyncAllAccounts(showToast = false)
                reloadDeviceDataSync()
                renderCurrentState(animate = false)
                if (isDialpadOpen) updateDialpadSuggestions()
                Toast.makeText(this@MainActivity, "Updated \"$newName\" in Google Contacts", Toast.LENGTH_SHORT).show()
            }
        }
        box.addView(saveBtn)

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat())
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                vibrateTick()
                dialog.dismiss()
            }
        }
        box.addView(cancelBtn)

        dialog.setView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun updateExistingContactInDevice(contact: ContactEntry, newName: String, newPhone: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        try {
            if (contact.contactId > 0L) {
                val nameOps = ArrayList<ContentProviderOperation>()
                nameOps.add(
                    ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                        .withSelection(
                            "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                            arrayOf(
                                contact.contactId.toString(),
                                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                            )
                        )
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, newName)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, "")
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME, "")
                        .build()
                )
                contentResolver.applyBatch(ContactsContract.AUTHORITY, nameOps)

                // Update only the specific phone number row matching contact.number so multi-number contacts are preserved
                val phoneValues = ContentValues().apply {
                    put(ContactsContract.CommonDataKinds.Phone.NUMBER, newPhone)
                }
                val updatedCount = contentResolver.update(
                    ContactsContract.Data.CONTENT_URI,
                    phoneValues,
                    "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ? AND ${ContactsContract.CommonDataKinds.Phone.NUMBER} = ?",
                    arrayOf(
                        contact.contactId.toString(),
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                        contact.number
                    )
                )
                if (updatedCount == 0) {
                    contentResolver.update(
                        ContactsContract.Data.CONTENT_URI,
                        phoneValues,
                        "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                        arrayOf(
                            contact.contactId.toString(),
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                        )
                    )
                }
            } else {
                saveContactToGoogleAccounts(newName, newPhone, discoverGoogleAccounts())
            }

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                val logValues = ContentValues().apply {
                    put(CallLog.Calls.CACHED_NAME, newName)
                }
                contentResolver.update(
                    CallLog.Calls.CONTENT_URI,
                    logValues,
                    "${CallLog.Calls.NUMBER} = ? OR ${CallLog.Calls.NUMBER} = ?",
                    arrayOf(contact.number, newPhone)
                )
            }
        } catch (_: Exception) {}
    }

    private fun deleteSavedContactFromDevice(contact: ContactEntry) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        try {
            if (contact.contactId > 0L) {
                contentResolver.delete(
                    ContactsContract.RawContacts.CONTENT_URI,
                    "${ContactsContract.RawContacts.CONTACT_ID} = ?",
                    arrayOf(contact.contactId.toString())
                )
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                val logValues = ContentValues().apply {
                    putNull(CallLog.Calls.CACHED_NAME)
                }
                contentResolver.update(
                    CallLog.Calls.CONTENT_URI,
                    logValues,
                    "${CallLog.Calls.NUMBER} = ?",
                    arrayOf(contact.number)
                )
            }
        } catch (_: Exception) {}
        requestGoogleContactsSyncAllAccounts(showToast = false)
        reloadDeviceDataSync()
        if (isDialpadOpen) updateDialpadSuggestions()
        Toast.makeText(this, "Deleted ${contact.name}", Toast.LENGTH_SHORT).show()
        closeInAppContactProfile()
    }

    /**
     * Built-In Dialog to create a new contact and sync it to Google Contacts across active Google accounts — 100% in-app!
     */
    private fun showCreateGoogleContactDialog(phoneNumber: String, initialName: String = "") {
        val primaryTwo = discoverGoogleAccounts()
        val dialog = AlertDialog.Builder(this).create()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF1A1A1E.toInt(), dp(24).toFloat(), 0xFF33333A.toInt(), dp(1))
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }

        val titleTv = TextView(this).apply {
            text = "Create Google Contact"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            setPadding(0, 0, 0, dp(6))
        }
        box.addView(titleTv)

        val syncInfoTv = TextView(this).apply {
            text = "Syncs to Google Contacts (Both Accounts):\n• ${primaryTwo.joinToString("\n• ")}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(14))
        }
        box.addView(syncInfoTv)

        val nameInput = EditText(this).apply {
            hint = "Full Name"
            setText(if (initialName != phoneNumber) initialName else "")
            setTextColor(NothingColors.TEXT_PRIMARY)
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat(), 0xFF34343B.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        box.addView(nameInput)

        val phoneInput = EditText(this).apply {
            hint = "Phone Number"
            setText(phoneNumber)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat(), 0xFF34343B.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        box.addView(phoneInput)

        val saveBtn = TextView(this).apply {
            text = "Save & Sync to Both Google Accounts"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(NothingColors.CALL_GREEN, dp(16).toFloat())
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                vibrateTick()
                val finalName = nameInput.text?.toString()?.trim().orEmpty()
                val finalPhone = phoneInput.text?.toString()?.trim().orEmpty().ifEmpty { phoneNumber }
                if (finalName.isBlank()) {
                    Toast.makeText(this@MainActivity, "Please enter a contact name", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                saveContactToGoogleAccounts(finalName, finalPhone, primaryTwo)
                requestGoogleContactsSyncAllAccounts(showToast = false)
                reloadDeviceDataSync()
                if (currentTab == MainTab.CONTACT_PROFILE) {
                    activeContactProfile = ContactProfileTarget(finalPhone, finalName)
                }
                if (isDialpadOpen) {
                    updateDialpadSuggestions()
                } else {
                    renderTabContentOnly(animate = false)
                }
                Toast.makeText(
                    this@MainActivity,
                    "Saved \"$finalName\" & synced to Google Contacts",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        box.addView(saveBtn)

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            background = roundedBg(0xFF242429.toInt(), dp(14).toFloat())
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                vibrateTick()
                dialog.dismiss()
            }
        }
        box.addView(cancelBtn)

        dialog.setView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun saveContactToGoogleAccounts(
        name: String,
        phone: String,
        targetGoogleAccounts: List<String>
    ): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        var anySaved = false
        for (accountEmail in targetGoogleAccounts) {
            try {
                val ops = ArrayList<ContentProviderOperation>()
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, "com.google")
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, accountEmail)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(
                            ContactsContract.CommonDataKinds.Phone.TYPE,
                            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                        )
                        .build()
                )
                contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                anySaved = true
            } catch (_: Exception) {}
        }
        return anySaved
    }

    private fun buildNewNumberContactPromptCard(number: String): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFF161619.toInt(), dp(20).toFloat(), 0xFF2D2D34.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val badgeDot = View(this).apply {
            background = ovalBg(NothingColors.NOTHING_RED)
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
        }
        headerRow.addView(badgeDot)

        val titleTv = TextView(this).apply {
            text = "New number: $number  ·  Sync to Google Contacts"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(titleTv)
        card.addView(headerRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun buildVectorPromptBtn(label: String, iconType: Int, isLeft: Boolean, onClick: () -> Unit): View {
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedBg(NothingColors.CARD_ELEVATED, dp(14).toFloat(), 0xFF35353C.toInt(), dp(1))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (isLeft) marginEnd = dp(6) else marginStart = dp(6)
                }
                setOnClickListener {
                    vibrateTick()
                    onClick()
                }
            }
            btn.addView(
                NothingVectorIconView(this, iconType, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(7) }
                }
            )
            btn.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            return btn
        }

        btnRow.addView(
            buildVectorPromptBtn("Create new contact", NothingVectorIconView.ICON_USER_PLUS, true) {
                showCreateGoogleContactDialog(number, "")
            }
        )
        btnRow.addView(
            buildVectorPromptBtn("Add to contact", NothingVectorIconView.ICON_USER, false) {
                showInAppAddToExistingContactDialog(number)
            }
        )
        card.addView(btnRow)

        return card
    }

    private fun initiateRealCall(name: String, number: String) {
        CallStateRepository.placeRealCall(
            this,
            name = name.ifBlank { number },
            number = number
        )
    }

    // -------------------------------------------------------------------------
    // Settings View
    // -------------------------------------------------------------------------

    private fun buildSettingsTabView(): View {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(48))
        }

        val groupsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val currentThemeId = prefs.getString("selected_call_theme", CallTheme.CLASSIC_DOT.id)
        val currentTheme = CallTheme.values().firstOrNull { it.id == currentThemeId } ?: CallTheme.CLASSIC_DOT

        val allGroups = listOf(
            listOf(
                SettingsRowSpec(
                    title = "Voicemail / Auto-Voicemail",
                    subtitle = "Auto-answer calls after 15s and record caller voicemail",
                    prefKey = "voicemail_master_enabled",
                    defaultBool = false
                ),
                SettingsRowSpec(
                    title = "Live Call Translate (${translator.activeTargetLanguage.displayName})",
                    subtitle = "6-Language Engine: Hindi, Telugu, Tamil, Kannada, Malayalam, English",
                    prefKey = "live_translate_enabled",
                    defaultBool = true,
                    onRowClick = { showStrictSixLanguagePickerDialog() }
                ),
                SettingsRowSpec(
                    title = "Essential Key Push-to-Talk",
                    subtitle = "Hold Essential Key in-call to speak English -> Target Language",
                    prefKey = "essential_key_ptt_enabled",
                    defaultBool = true
                ),
                SettingsRowSpec(
                    title = "Auto Silent Call Recording",
                    subtitle = "Automatically record active calls with zero announcement",
                    prefKey = "stealth_auto_record",
                    defaultBool = false
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "Blocked Contacts",
                    onRowClick = { showBlockedContactsDialog() }
                ),
                SettingsRowSpec(
                    title = "Speed Dial",
                    subtitle = "Keys 2–9 instant one-touch dialing",
                    onRowClick = { showSpeedDialDialog() }
                ),
                SettingsRowSpec(
                    title = "App Vibration",
                    prefKey = "app_vibration",
                    defaultBool = true
                ),
                SettingsRowSpec(
                    title = "SIM Selection",
                    subtitle = prefs.getString("sim_selection", "SIM 1"),
                    onRowClick = { showSimSelectionDialog() }
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "Auto-delete OTP & Codes",
                    subtitle = "Delete after: ${CommSmsCache.getRetentionLabel(CommSmsCache.getOtpRetention(this))}",
                    onRowClick = { showOtpRetentionDialog() }
                ),
                SettingsRowSpec(
                    title = "Auto-delete Marketing messages",
                    subtitle = "Delete after: ${CommSmsCache.getRetentionLabel(CommSmsCache.getMarketingRetention(this))}",
                    onRowClick = { showMarketingRetentionDialog() }
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "Recents Filter",
                    prefKey = "recents_filter",
                    defaultBool = false
                ),
                SettingsRowSpec(
                    title = "Language",
                    subtitle = "${translator.activeTargetLanguage.displayName} (${translator.activeTargetLanguage.nativeName})",
                    onRowClick = { showStrictSixLanguagePickerDialog() }
                ),
                SettingsRowSpec(
                    title = "Call Name Announcement",
                    prefKey = "call_name_announcement",
                    defaultBool = false
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "App Theme",
                    subtitle = "Nothing OLED Pitch Black (#0B0B0C)"
                ),
                SettingsRowSpec(
                    title = "Call Themes",
                    subtitle = "Active: ${currentTheme.title}",
                    onRowClick = { showUnlockedCallThemesDialog() }
                ),
                SettingsRowSpec(
                    title = "Quick Reply",
                    subtitle = "6 On-Device AI & SMS Quick Responses",
                    onRowClick = { showQuickRepliesDialog() }
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "Lift to ear to answer calls",
                    prefKey = "lift_to_ear",
                    defaultBool = true
                ),
                SettingsRowSpec(
                    title = "Auto switch to receiver",
                    prefKey = "auto_switch_receiver",
                    defaultBool = true
                ),
                SettingsRowSpec(
                    title = "Flip to mute incoming calls",
                    prefKey = "flip_to_mute",
                    defaultBool = true
                )
            ),
            listOf(
                SettingsRowSpec(
                    title = "Export Call History",
                    onRowClick = {
                        val outFile = File(filesDir, "call_history_export.json")
                        val arr = org.json.JSONArray()
                        for (entry in callLogs) {
                            val obj = org.json.JSONObject()
                            obj.put("id", entry.id)
                            obj.put("name", entry.name)
                            obj.put("number", entry.number)
                            obj.put("type", entry.type)
                            obj.put("timestamp", entry.timestamp)
                            obj.put("durationSec", entry.durationSec)
                            arr.put(obj)
                        }
                        val root = org.json.JSONObject()
                        root.put("exported", callLogs.size)
                        root.put("timestamp", System.currentTimeMillis())
                        root.put("calls", arr)
                        outFile.writeText(root.toString())
                        Toast.makeText(this, "Exported ${callLogs.size} calls to ${outFile.name}", Toast.LENGTH_SHORT).show()
                    }
                ),
                SettingsRowSpec(
                    title = "Export Contacts",
                    onRowClick = {
                        val outFile = File(filesDir, "contacts_export.vcf")
                        val sb = StringBuilder()
                        for (c in contacts) {
                            sb.append("BEGIN:VCARD\nVERSION:3.0\n")
                            sb.append("FN:").append(c.name.replace("\n", " ")).append("\n")
                            sb.append("TEL;TYPE=CELL:").append(c.number).append("\n")
                            sb.append("END:VCARD\n")
                        }
                        outFile.writeText(sb.toString())
                        Toast.makeText(this, "Exported ${contacts.size} contacts to ${outFile.name}", Toast.LENGTH_SHORT).show()
                    }
                ),
                SettingsRowSpec(
                    title = "Call Analysis",
                    subtitle = "On-device call duration, voicemail & recording metrics",
                    onRowClick = { showCallAnalysisDialog() }
                )
            )
        )

        fun populateFilteredGroups() {
            groupsContainer.removeAllViews()
            val q = settingsSearchQuery.trim()
            var anyAdded = false
            for (group in allGroups) {
                val filteredRows = if (q.isEmpty()) {
                    group
                } else {
                    group.filter { spec ->
                        spec.title.contains(q, ignoreCase = true) ||
                            (spec.subtitle?.contains(q, ignoreCase = true) == true)
                    }
                }
                if (filteredRows.isNotEmpty()) {
                    groupsContainer.addView(buildSettingsGroupCard(filteredRows))
                    anyAdded = true
                }
            }
            if (!anyAdded) {
                val emptyTv = TextView(this).apply {
                    text = "No settings matching \"$q\""
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(48), dp(20), dp(20))
                }
                groupsContainer.addView(emptyTv)
            }
        }

        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(24).toFloat())
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { bottomMargin = dp(14) }
        }
        searchBox.addView(
            SearchIconView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
            }
        )
        val settingsSearchEdit = EditText(this).apply {
            hint = "Search settings"
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setText(settingsSearchQuery)
            setSelection(settingsSearchQuery.length)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = null
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    settingsSearchQuery = s?.toString() ?: ""
                    populateFilteredGroups()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        searchBox.addView(settingsSearchEdit)
        container.addView(searchBox)

        populateFilteredGroups()
        container.addView(groupsContainer)

        scroll.addView(container)
        return scroll
    }

    data class SettingsRowSpec(
        val title: String,
        val subtitle: String? = null,
        val prefKey: String? = null,
        val defaultBool: Boolean = false,
        val onRowClick: (() -> Unit)? = null
    )

    private fun buildSettingsGroupCard(rows: List<SettingsRowSpec>): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(NothingColors.CARD_DARK, dp(22).toFloat())
            setPadding(dp(18), dp(6), dp(18), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(7)
                bottomMargin = dp(7)
            }
        }

        rows.forEachIndexed { index, spec ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(14))
                isClickable = true
                setOnClickListener {
                    vibrateTick()
                    if (spec.onRowClick != null) {
                        spec.onRowClick.invoke()
                    } else if (spec.prefKey != null) {
                        val cur = prefs.getBoolean(spec.prefKey, spec.defaultBool)
                        prefs.edit().putBoolean(spec.prefKey, !cur).apply()
                        if (spec.prefKey == "live_translate_enabled") {
                            translator.isLiveTranslateEnabled = !cur
                        }
                        renderTabContentOnly(animate = false)
                    }
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }

            textCol.addView(
                TextView(this).apply {
                    text = spec.title
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                }
            )

            if (!spec.subtitle.isNullOrBlank()) {
                textCol.addView(
                    TextView(this).apply {
                        text = spec.subtitle
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(0, dp(2), 0, 0)
                    }
                )
            }

            rowLayout.addView(textCol)

            if (spec.prefKey != null) {
                val isChecked = prefs.getBoolean(spec.prefKey, spec.defaultBool)
                val pillSwitch = NothingPillSwitchView(this, isChecked).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(50), dp(28))
                    setOnClickListener {
                        vibrateTick()
                        val next = !prefs.getBoolean(spec.prefKey, spec.defaultBool)
                        prefs.edit().putBoolean(spec.prefKey, next).apply()
                        if (spec.prefKey == "live_translate_enabled") {
                            translator.isLiveTranslateEnabled = next
                        }
                        renderTabContentOnly(animate = false)
                    }
                }
                rowLayout.addView(pillSwitch)
            }

            card.addView(rowLayout)

            if (index < rows.size - 1) {
                val divider = View(this).apply {
                    setBackgroundColor(0xFF252529.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(1)
                    )
                }
                card.addView(divider)
            }
        }

        return card
    }

    private fun showStrictSixLanguagePickerDialog() {
        val langs = SupportedLanguage.values()
        showNothingOptionsDialog(
            title = "Live Call Translate",
            subtitle = "6-Language On-Device Engine",
            options = langs.map { lang ->
                NothingDialogOption(
                    label = "${lang.displayName}  ·  ${lang.nativeName}",
                    iconType = if (lang == translator.activeTargetLanguage) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_SYNC
                ) {
                    translator.activeTargetLanguage = lang
                    prefs.edit().putString("target_language", lang.code).apply()
                    Toast.makeText(
                        this,
                        "Active language: ${lang.displayName} (${lang.nativeName})",
                        Toast.LENGTH_SHORT
                    ).show()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showUnlockedCallThemesDialog() {
        val themes = CallTheme.values()
        val currentId = prefs.getString("selected_call_theme", CallTheme.CLASSIC_DOT.id)
        showNothingOptionsDialog(
            title = "comm. Themes",
            subtitle = "Unified Dot-Matrix Styles (Calls · Messages · Contacts)",
            options = themes.map { t ->
                NothingDialogOption(
                    label = "${t.title} — ${t.subtitle}",
                    iconType = if (t.id == currentId) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_SETTINGS
                ) {
                    prefs.edit().putString("selected_call_theme", t.id).apply()
                    Toast.makeText(this, "Theme applied: ${t.title}", Toast.LENGTH_SHORT).show()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showSpeedDialDialog() {
        val speedList = contacts.take(8)
        if (speedList.isEmpty()) {
            Toast.makeText(this, "No contacts available for Speed Dial", Toast.LENGTH_SHORT).show()
            return
        }
        showNothingOptionsDialog(
            title = "Speed Dial",
            subtitle = "Hold keys 2–9 on Keypad",
            options = speedList.mapIndexed { idx, c ->
                NothingDialogOption(
                    label = "Key ${idx + 2}  →  ${c.name} (${c.number})",
                    iconType = NothingVectorIconView.ICON_CALL
                ) {
                    initiateRealCall(c.name, c.number)
                }
            }
        )
    }

    private fun showBlockedContactsDialog() {
        val blockedList = BlockedNumbersManager.getBlockedNumbers(this)
        if (blockedList.isEmpty()) {
            showNothingOptionsDialog(
                title = "Blocked Contacts",
                subtitle = "No blocked numbers currently active",
                options = listOf(
                    NothingDialogOption("Close", NothingVectorIconView.ICON_CHECK) {}
                )
            )
            return
        }
        showNothingOptionsDialog(
            title = "Blocked Contacts (${blockedList.size})",
            subtitle = "Tap any number to unblock",
            options = blockedList.map { num ->
                val name = findContactByNumber(num)?.name
                val label = if (!name.isNullOrBlank()) "$name ($num) — Unblock" else "$num — Unblock"
                NothingDialogOption(label, NothingVectorIconView.ICON_BLOCK, isDestructive = true) {
                    BlockedNumbersManager.unblockNumber(this, num)
                    Toast.makeText(this, "Unblocked $num", Toast.LENGTH_SHORT).show()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showSimSelectionDialog() {
        val sims = listOf("SIM 1", "SIM 2", "Ask Every Time")
        showNothingOptionsDialog(
            title = "SIM Selection",
            subtitle = "Default outbound line",
            options = sims.map { s ->
                NothingDialogOption(s, NothingVectorIconView.ICON_CALL) {
                    prefs.edit().putString("sim_selection", s).apply()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showOtpRetentionDialog() {
        val current = CommSmsCache.getOtpRetention(this)
        showNothingOptionsDialog(
            title = "Auto-delete OTP & Codes",
            subtitle = "Automatically clean up expired verification codes",
            options = CommSmsCache.RETENTION_OPTIONS.map { (ms, label) ->
                val isSelected = (ms == current)
                NothingDialogOption(
                    label = if (isSelected) "$label  ✓" else label,
                    iconType = if (isSelected) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_MESSAGE
                ) {
                    CommSmsCache.setOtpRetention(this, ms)
                    Toast.makeText(this, "OTP auto-delete: $label", Toast.LENGTH_SHORT).show()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showMarketingRetentionDialog() {
        val current = CommSmsCache.getMarketingRetention(this)
        showNothingOptionsDialog(
            title = "Auto-delete Marketing Messages",
            subtitle = "Automatically delete promotional and marketing SMS",
            options = CommSmsCache.RETENTION_OPTIONS.map { (ms, label) ->
                val isSelected = (ms == current)
                NothingDialogOption(
                    label = if (isSelected) "$label  ✓" else label,
                    iconType = if (isSelected) NothingVectorIconView.ICON_CHECK else NothingVectorIconView.ICON_MESSAGE
                ) {
                    CommSmsCache.setMarketingRetention(this, ms)
                    Toast.makeText(this, "Marketing auto-delete: $label", Toast.LENGTH_SHORT).show()
                    renderTabContentOnly(animate = false)
                }
            }
        )
    }

    private fun showQuickRepliesDialog() {
        showNothingOptionsDialog(
            title = "AI & In-Call Quick Replies",
            subtitle = "Instant responses during incoming or active calls",
            options = AiCallScreenAndVoicemailManager.QUICK_CHIPS.map { chip ->
                NothingDialogOption(chip, NothingVectorIconView.ICON_MESSAGE) {}
            }
        )
    }

    private fun showCallAnalysisDialog() {
        val totalCalls = callLogs.size
        val outgoing = callLogs.count { it.type == CallLog.Calls.OUTGOING_TYPE }
        val incoming = callLogs.count { it.type == CallLog.Calls.INCOMING_TYPE }
        val missed = callLogs.count { it.isMissed }
        val totalDurMin = callLogs.sumOf { it.durationSec } / 60L
        val vmCount = AiCallScreenAndVoicemailManager.getVoicemails(this).size
        val recCount = StealthCallRecorder.getRecordings(this).size
        val accountsStr = discoverGoogleAccounts().take(2).joinToString(" & ")

        showNothingOptionsDialog(
            title = "On-Device Call Analysis",
            subtitle = "0x061 // TELEMETRY METRICS",
            options = listOf(
                NothingDialogOption("Total Calls: $totalCalls ($outgoing Out · $incoming In · $missed Missed)", NothingVectorIconView.ICON_CALL) {},
                NothingDialogOption("Total Talk Duration: ${totalDurMin}m", NothingVectorIconView.ICON_SYNC) {},
                NothingDialogOption("Contacts Synced: ${contacts.size} ($accountsStr)", NothingVectorIconView.ICON_USER) {},
                NothingDialogOption("Captured Voicemails: $vmCount  ·  Recordings: $recCount", NothingVectorIconView.ICON_SETTINGS) {}
            )
        )
    }

    // -------------------------------------------------------------------------
    // T9 Dot-Matrix Dialpad Overlay (With Top Header Back Button, Search/Settings
    // Quick Access, Secret 0x061 Easter Egg Codes, & Sonic Call Capsule)
    // -------------------------------------------------------------------------

    private fun buildDialpadOverlay() {
        dialpadOverlayContainer.removeAllViews()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Header Bar inside Dialpad (Fixes the missing top navigation in Dialpad!)
        // Includes <- Back button (just like Search!), Editorial Title, and Search/Settings buttons!
        val dialpadTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val dialpadBackBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF1A1A1E.toInt(), 0xFF2D2D34.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(14)
            }
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_BACK_ARROW,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                closeDialpadSmooth()
            }
        }
        dialpadTopBar.addView(dialpadBackBtn)

        dialpadSuggestedHeader = TextView(this).apply {
            text = "Suggested"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        dialpadTopBar.addView(dialpadSuggestedHeader)

        // Quick Search button right inside Dialpad top bar
        val dialpadSearchJumpBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF18181C.toInt(), 0xFF2B2B32.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(8) }
            addView(
                SearchIconView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                isDialpadOpen = false
                dialpadOverlayContainer.visibility = View.GONE
                openContactSearch()
            }
        }
        dialpadTopBar.addView(dialpadSearchJumpBtn)

        // Quick Settings button inside Dialpad top bar
        val dialpadSettingsJumpBtn = FrameLayout(this).apply {
            background = ovalBg(0xFF18181C.toInt(), 0xFF2B2B32.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_SETTINGS,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                isDialpadOpen = false
                dialpadOverlayContainer.visibility = View.GONE
                openSettingsSmooth()
            }
        }
        dialpadTopBar.addView(dialpadSettingsJumpBtn)
        col.addView(dialpadTopBar)

        // Suggested Contacts Scroll Area
        dialpadSuggestedScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        dialpadSuggestedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(2), dp(14), dp(8))
        }
        dialpadSuggestedScroll.addView(dialpadSuggestedContainer)
        col.addView(dialpadSuggestedScroll)

        // Bottom Rounded Sheet (#121214)
        dialpadBottomSheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(NothingColors.DIALPAD_SHEET)
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            setPadding(dp(14), dp(10), dp(14), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Subtle drag handle pill at top of keypad sheet (tapping or swiping down closes dialpad smoothly)
        val sheetHandleWrap = FrameLayout(this).apply {
            setPadding(0, dp(2), 0, dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                vibrateTick()
                closeDialpadSmooth()
            }
        }
        sheetHandleWrap.addView(
            View(this).apply {
                background = roundedBg(0xFF383842.toInt(), dp(3).toFloat())
                layoutParams = FrameLayout.LayoutParams(dp(38), dp(4), Gravity.CENTER)
            }
        )
        dialpadBottomSheet.addView(sheetHandleWrap)

        // Typed Digits Display Row + Quick Add-Contact Vector Button (Visible dedicated space above keypad)
        dialpadDigitsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
            minimumHeight = dp(52)
            visibility = View.VISIBLE
            isClickable = true
            isFocusable = true
            attachSpringPressEffect(this, 0.98f)
            setOnLongClickListener {
                pasteNumberFromClipboard()
                true
            }
            setOnClickListener {
                if (dialpadDigits.isEmpty()) {
                    pasteNumberFromClipboard()
                }
            }
        }

        val quickAddBtn = FrameLayout(this).apply {
            background = roundedBg(NothingColors.CARD_ELEVATED, dp(14).toFloat(), 0xFF323238.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(34))
            visibility = View.INVISIBLE
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_USER_PLUS,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                val num = dialpadDigits.trim()
                if (num.isNotEmpty()) {
                    showUnsavedNumberContactPromptDialog(num, "")
                }
            }
        }
        dialpadDigitsRow.addView(quickAddBtn)

        dialpadDigitsRow.setOnLongClickListener {
            if (dialpadDigits.isEmpty()) {
                pasteNumberFromClipboard()
                true
            } else {
                false
            }
        }

        dialpadDigitsText = EditText(this).apply {
            setText("")
            hint = null
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 1
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            background = null
            isCursorVisible = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                showSoftInputOnFocus = false
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnLongClickListener {
                if (dialpadDigits.isEmpty()) {
                    pasteNumberFromClipboard()
                    true
                } else {
                    false
                }
            }
            setOnClickListener {
                if (dialpadDigits.isEmpty()) {
                    pasteNumberFromClipboard()
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val cur = s?.toString().orEmpty()
                    if (cur != dialpadDigits) {
                        dialpadDigits = cur
                        updateDialpadSuggestions(skipEditTextSync = true)
                    }
                }
            })
        }
        dialpadDigitsRow.addView(dialpadDigitsText)

        dialpadDigitsRow.addView(
            Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(1))
            }
        )
        dialpadBottomSheet.addView(dialpadDigitsRow)

        // 3x4 Grid of #1C1C1E Pill Buttons with tactile spring scale feedback
        val keys = listOf(
            Triple("1", "OO", "1"),
            Triple("2", "ABC", "2"),
            Triple("3", "DEF", "3"),
            Triple("4", "GHI", "4"),
            Triple("5", "JKL", "5"),
            Triple("6", "MNO", "6"),
            Triple("7", "PQRS", "7"),
            Triple("8", "TUV", "8"),
            Triple("9", "WXYZ", "9"),
            Triple("*", "", "*"),
            Triple("0", "+", "0"),
            Triple("#", "", "#")
        )

        for (rowIdx in 0 until 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                }
            }

            for (colIdx in 0 until 3) {
                val (mainChar, subLabel, valueChar) = keys[rowIdx * 3 + colIdx]
                val keyPill = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = roundedBg(NothingColors.DIALPAD_KEY, dp(34).toFloat())
                    layoutParams = LinearLayout.LayoutParams(0, dp(62), 1f).apply {
                        marginStart = dp(5)
                        marginEnd = dp(5)
                    }
                    attachSpringPressEffect(this, 0.92f)
                    setOnClickListener {
                        vibrateTick()
                        insertDialpadDigit(valueChar)
                    }
                    setOnLongClickListener {
                        vibrateThresholdDetent()
                        if (valueChar == "0") {
                            insertDialpadDigit("+")
                            true
                        } else if (valueChar in "2".."9") {
                            val idx = valueChar.toInt() - 2
                            val speedContact = contacts.getOrNull(idx)
                            if (speedContact != null) {
                                initiateRealCall(speedContact.name, speedContact.number)
                            }
                            true
                        } else {
                            false
                        }
                    }
                }

                val digitTv = TextView(this).apply {
                    text = mainChar
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 27f)
                    typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                    gravity = Gravity.CENTER
                }
                keyPill.addView(digitTv)

                if (subLabel.isNotEmpty()) {
                    val subTv = TextView(this).apply {
                        text = subLabel
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                        gravity = Gravity.CENTER
                    }
                    keyPill.addView(subTv)
                }

                row.addView(keyPill)
            }
            dialpadBottomSheet.addView(row)
        }

        // Bottom Bar inside Dialpad: Left 10-dot collapse, Center Modern Nothing Sonic Call Capsule, Right vector backspace
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(2))
        }

        val collapseBtn = FrameLayout(this).apply {
            background = ovalBg(NothingColors.CARD_ELEVATED, 0xFF303036.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            addView(
                TenDotKeypadIconView(this@MainActivity, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                closeDialpadSmooth()
            }
        }
        actionRow.addView(collapseBtn)

        actionRow.addView(
            Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
            }
        )

        val sonicCallBtn = ModernNothingCallButtonView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(136), dp(60))
            attachSpringPressEffect(this, 0.94f)
            setOnClickListener {
                vibrateThresholdDetent()
                val targetNumber = dialpadDigits.trim()
                if (targetNumber.isEmpty()) {
                    val lastCall = callLogs.firstOrNull()
                    if (lastCall != null) {
                        dialpadDigits = lastCall.number
                        updateDialpadSuggestions()
                    }
                    return@setOnClickListener
                }
                val matchedContact = findContactByNumber(targetNumber)
                initiateRealCall(matchedContact?.name ?: targetNumber, targetNumber)
            }
        }
        actionRow.addView(sonicCallBtn)

        actionRow.addView(
            Space(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
            }
        )

        val backspaceBtn = FrameLayout(this).apply {
            background = ovalBg(NothingColors.CARD_ELEVATED, 0xFF303036.toInt(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            addView(
                NothingVectorIconView(
                    this@MainActivity,
                    NothingVectorIconView.ICON_BACKSPACE,
                    NothingColors.TEXT_PRIMARY
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                }
            )
            attachSpringPressEffect(this, 0.90f)
            setOnClickListener {
                vibrateTick()
                deleteDialpadDigit()
            }
            setOnLongClickListener {
                vibrateThresholdDetent()
                dialpadDigits = ""
                dialpadDigitsText.setText("")
                updateDialpadSuggestions(skipEditTextSync = true)
                true
            }
        }
        actionRow.addView(backspaceBtn)

        dialpadBottomSheet.addView(actionRow)
        col.addView(dialpadBottomSheet)
        dialpadOverlayContainer.addView(col)
    }

    private fun insertDialpadDigit(str: String) {
        val editable = dialpadDigitsText.text
        if (editable == null) {
            dialpadDigits += str
            updateDialpadSuggestions()
            return
        }
        val start = dialpadDigitsText.selectionStart.coerceAtLeast(0)
        val end = dialpadDigitsText.selectionEnd.coerceAtLeast(0)
        val selStart = minOf(start, end)
        val selEnd = maxOf(start, end)
        editable.replace(selStart, selEnd, str)
        dialpadDigits = editable.toString()
        dialpadDigitsText.setSelection((selStart + str.length).coerceAtMost(dialpadDigits.length))
        updateDialpadSuggestions(skipEditTextSync = true)
    }

    private fun deleteDialpadDigit() {
        val editable = dialpadDigitsText.text ?: return
        val start = dialpadDigitsText.selectionStart.coerceAtLeast(0)
        val end = dialpadDigitsText.selectionEnd.coerceAtLeast(0)
        val selStart = minOf(start, end)
        val selEnd = maxOf(start, end)
        if (selStart != selEnd) {
            editable.delete(selStart, selEnd)
            dialpadDigits = editable.toString()
            dialpadDigitsText.setSelection(selStart.coerceAtMost(dialpadDigits.length))
            updateDialpadSuggestions(skipEditTextSync = true)
        } else if (selStart > 0) {
            editable.delete(selStart - 1, selStart)
            dialpadDigits = editable.toString()
            dialpadDigitsText.setSelection((selStart - 1).coerceAtMost(dialpadDigits.length))
            updateDialpadSuggestions(skipEditTextSync = true)
        }
    }

    private fun pasteNumberFromClipboard(): Boolean {
        try {
            if (dialpadDigitsText.onTextContextMenuItem(android.R.id.paste)) {
                vibrateThresholdDetent()
                return true
            }
        } catch (_: Throwable) {}
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val clip = clipboard?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val raw = clip.getItemAt(0)?.text?.toString()?.trim() ?: ""
                if (raw.isNotEmpty()) {
                    val filtered = raw.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                    if (filtered.isNotEmpty()) {
                        insertDialpadDigit(filtered)
                        vibrateThresholdDetent()
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun updateDialpadSuggestions(skipEditTextSync: Boolean = false) {
        dialpadDigitsRow.visibility = View.VISIBLE
        if (dialpadDigits.isEmpty()) {
            if (!skipEditTextSync && dialpadDigitsText.text?.toString()?.isNotEmpty() == true) {
                dialpadDigitsText.setText("")
            }
            dialpadDigitsText.hint = null
            dialpadDigitsRow.getChildAt(0)?.visibility = View.INVISIBLE
        } else {
            dialpadDigitsText.hint = null
            if (!skipEditTextSync && dialpadDigitsText.text?.toString() != dialpadDigits) {
                dialpadDigitsText.setText(dialpadDigits)
                dialpadDigitsText.setSelection(dialpadDigits.length)
            }
            dialpadDigitsRow.getChildAt(0)?.visibility = View.VISIBLE
        }
        lastDialpadSuggestionsSignature = "$dialpadDigits#${computeRecentsSignature(callLogs)}#${contacts.size}#${dialpadExpandedCallCardId.orEmpty()}"

        dialpadActiveExpandedHolder = null
        dialpadActiveExpandedOuterCard = null
        dialpadSuggestedContainer.removeAllViews()
        val query = dialpadDigits.trim()
        val queryDigits = normalizePhoneDigits(query)

        if (query.isEmpty()) {
            dialpadSuggestedHeader.text = "Suggested"
            for (entry in callLogs.take(15)) {
                dialpadSuggestedContainer.addView(createVoidCallerCallCard(entry, inDialpad = true))
            }
            return
        }

        val exactSavedMatch = contacts.any {
            it.normalizedDigits.isNotEmpty() &&
                (it.normalizedDigits == queryDigits || it.normalizedDigits.takeLast(10) == queryDigits.takeLast(10)) &&
                queryDigits.length >= 10
        }
        if (!exactSavedMatch) {
            dialpadSuggestedContainer.addView(buildNewNumberContactPromptCard(query))
        }

        val scoredSuggestions = mutableListOf<Pair<Int, ContactEntry>>()
        val seenNumbers = mutableSetOf<String>()

        for (contact in contacts) {
            val score = computeT9AndNumberMatchScore(contact, query, queryDigits)
            if (score > 0) {
                val dedupKey = contact.normalizedDigits.takeLast(10).ifEmpty { contact.number }
                if (seenNumbers.add("${contact.name.lowercase(Locale.US)}|$dedupKey")) {
                    scoredSuggestions.add(score to contact)
                }
            }
        }

        for (log in callLogs) {
            val normLog = normalizePhoneDigits(log.number)
            val dedupKey = "${log.name.lowercase(Locale.US)}|${normLog.takeLast(10).ifEmpty { log.number }}"
            if (dedupKey in seenNumbers) continue

            val tempContact = ContactEntry(
                id = "log_${log.id}",
                name = log.displayTitle,
                number = log.number,
                label = log.formattedTime,
                t9NameDigits = wordToT9Digits(log.name),
                t9WordStarts = log.name.split(Regex("\\s+")).map { wordToT9Digits(it) }.filter { it.isNotEmpty() },
                t9Initials = "",
                normalizedDigits = normLog
            )
            val score = computeT9AndNumberMatchScore(tempContact, query, queryDigits)
            if (score > 0 && seenNumbers.add(dedupKey)) {
                scoredSuggestions.add((score - 5).coerceAtLeast(1) to tempContact)
            }
        }

        scoredSuggestions.sortWith(
            compareByDescending<Pair<Int, ContactEntry>> { it.first }
                .thenBy { it.second.name.lowercase(Locale.US) }
        )

        dialpadSuggestedHeader.text = if (scoredSuggestions.isEmpty()) {
            "New Number"
        } else {
            "Suggested (${scoredSuggestions.size})"
        }

        for ((_, contact) in scoredSuggestions.take(35)) {
            dialpadSuggestedContainer.addView(createContactSuggestionCard(contact))
        }
    }

    private fun computeT9AndNumberMatchScore(
        contact: ContactEntry,
        rawQuery: String,
        queryDigits: String
    ): Int {
        if (queryDigits.isEmpty()) {
            return if (contact.number.contains(rawQuery)) 50 else 0
        }

        var bestScore = 0

        if (contact.t9NameDigits.isNotEmpty()) {
            when {
                contact.t9NameDigits == queryDigits -> bestScore = maxOf(bestScore, 100)
                contact.t9NameDigits.startsWith(queryDigits) -> bestScore = maxOf(bestScore, 95)
                contact.t9WordStarts.any { it.startsWith(queryDigits) } -> bestScore = maxOf(bestScore, 90)
                contact.t9Initials.length >= 2 && contact.t9Initials.startsWith(queryDigits) -> bestScore = maxOf(bestScore, 85)
                contact.t9NameDigits.contains(queryDigits) -> bestScore = maxOf(bestScore, 75)
            }
        }

        val numDigits = contact.normalizedDigits
        val tail10 = if (numDigits.length > 10) numDigits.takeLast(10) else numDigits
        if (numDigits.isNotEmpty()) {
            when {
                tail10.startsWith(queryDigits) || numDigits.startsWith(queryDigits) -> bestScore = maxOf(bestScore, 88)
                tail10.endsWith(queryDigits) -> bestScore = maxOf(bestScore, 72)
                numDigits.contains(queryDigits) -> bestScore = maxOf(bestScore, 65)
            }
        } else if (contact.number.replace(" ", "").contains(rawQuery)) {
            bestScore = maxOf(bestScore, 60)
        }

        return bestScore
    }

    private fun charToT9Digit(ch: Char): Char? = when (ch.uppercaseChar()) {
        'A', 'B', 'C' -> '2'
        'D', 'E', 'F' -> '3'
        'G', 'H', 'I' -> '4'
        'J', 'K', 'L' -> '5'
        'M', 'N', 'O' -> '6'
        'P', 'Q', 'R', 'S' -> '7'
        'T', 'U', 'V' -> '8'
        'W', 'X', 'Y', 'Z' -> '9'
        '0' -> '0'
        '1' -> '1'
        '2' -> '2'
        '3' -> '3'
        '4' -> '4'
        '5' -> '5'
        '6' -> '6'
        '7' -> '7'
        '8' -> '8'
        '9' -> '9'
        else -> null
    }

    private fun wordToT9Digits(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val d = charToT9Digit(ch)
            if (d != null) sb.append(d)
        }
        return sb.toString()
    }

    // -------------------------------------------------------------------------
    // Custom Vector Icons & Sonic Call Button
    // -------------------------------------------------------------------------

    /**
     * Crisp Geometric Nothing OS Vector Icon View — Replaces all emojis across the app.
     */
    private class NothingVectorIconView(
        context: Context,
        private val iconType: Int,
        private val iconColor: Int
    ) : View(context) {

        companion object {
            const val ICON_CALL = 1
            const val ICON_MESSAGE = 2
            const val ICON_USER = 3
            const val ICON_USER_PLUS = 4
            const val ICON_EDIT = 5
            const val ICON_TRASH = 6
            const val ICON_BLOCK = 7
            const val ICON_CHECK = 8
            const val ICON_COPY = 9
            const val ICON_SYNC = 10
            const val ICON_SETTINGS = 11
            const val ICON_BACKSPACE = 12
            const val ICON_BACK_ARROW = 13
        }

        private val density = context.resources.displayMetrics.density
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.STROKE
            strokeWidth = density * 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val backArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.STROKE
            strokeWidth = density * 2.2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            when (iconType) {
                ICON_CALL -> {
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
                ICON_MESSAGE -> {
                    val rect = RectF(w * 0.14f, h * 0.18f, w * 0.86f, h * 0.72f)
                    canvas.drawRoundRect(rect, w * 0.16f, w * 0.16f, strokePaint)
                    canvas.drawLine(w * 0.28f, h * 0.72f, w * 0.20f, h * 0.88f, strokePaint)
                    canvas.drawLine(w * 0.20f, h * 0.88f, w * 0.44f, h * 0.72f, strokePaint)
                    canvas.drawLine(w * 0.30f, h * 0.40f, w * 0.70f, h * 0.40f, strokePaint)
                    canvas.drawLine(w * 0.30f, h * 0.54f, w * 0.56f, h * 0.54f, strokePaint)
                }
                ICON_USER -> {
                    canvas.drawCircle(w * 0.50f, h * 0.32f, w * 0.19f, strokePaint)
                    val arcRect = RectF(w * 0.18f, h * 0.56f, w * 0.82f, h * 0.98f)
                    canvas.drawArc(arcRect, 180f, 180f, false, strokePaint)
                }
                ICON_USER_PLUS -> {
                    canvas.drawCircle(w * 0.42f, h * 0.32f, w * 0.17f, strokePaint)
                    val arcRect = RectF(w * 0.12f, h * 0.56f, w * 0.72f, h * 0.96f)
                    canvas.drawArc(arcRect, 180f, 180f, false, strokePaint)
                    canvas.drawLine(w * 0.78f, h * 0.28f, w * 0.78f, h * 0.54f, strokePaint)
                    canvas.drawLine(w * 0.65f, h * 0.41f, w * 0.91f, h * 0.41f, strokePaint)
                }
                ICON_EDIT -> {
                    val path = Path().apply {
                        moveTo(w * 0.20f, h * 0.80f)
                        lineTo(w * 0.34f, h * 0.76f)
                        lineTo(w * 0.78f, h * 0.32f)
                        lineTo(w * 0.68f, h * 0.22f)
                        lineTo(w * 0.24f, h * 0.66f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                }
                ICON_TRASH -> {
                    canvas.drawLine(w * 0.20f, h * 0.26f, w * 0.80f, h * 0.26f, strokePaint)
                    canvas.drawLine(w * 0.38f, h * 0.16f, w * 0.62f, h * 0.16f, strokePaint)
                    val body = RectF(w * 0.26f, h * 0.26f, w * 0.74f, h * 0.84f)
                    canvas.drawRoundRect(body, w * 0.08f, w * 0.08f, strokePaint)
                    canvas.drawLine(w * 0.42f, h * 0.40f, w * 0.42f, h * 0.70f, strokePaint)
                    canvas.drawLine(w * 0.58f, h * 0.40f, w * 0.58f, h * 0.70f, strokePaint)
                }
                ICON_BLOCK -> {
                    val r = w.coerceAtMost(h) * 0.36f
                    canvas.drawCircle(w * 0.5f, h * 0.5f, r, strokePaint)
                    canvas.drawLine(w * 0.26f, h * 0.26f, w * 0.74f, h * 0.74f, strokePaint)
                }
                ICON_CHECK -> {
                    canvas.drawLine(w * 0.20f, h * 0.52f, w * 0.42f, h * 0.74f, strokePaint)
                    canvas.drawLine(w * 0.42f, h * 0.74f, w * 0.82f, h * 0.26f, strokePaint)
                }
                ICON_COPY -> {
                    val back = RectF(w * 0.20f, h * 0.18f, w * 0.66f, h * 0.68f)
                    val front = RectF(w * 0.34f, h * 0.32f, w * 0.80f, h * 0.82f)
                    canvas.drawRoundRect(back, w * 0.08f, w * 0.08f, strokePaint)
                    canvas.drawRoundRect(front, w * 0.08f, w * 0.08f, strokePaint)
                }
                ICON_SYNC -> {
                    val rect = RectF(w * 0.18f, h * 0.18f, w * 0.82f, h * 0.82f)
                    canvas.drawArc(rect, -30f, 130f, false, strokePaint)
                    canvas.drawArc(rect, 150f, 130f, false, strokePaint)
                }
                ICON_SETTINGS -> {
                    // Nothing OS clean geometric 3-slider control icon
                    canvas.drawLine(w * 0.20f, h * 0.28f, w * 0.80f, h * 0.28f, strokePaint)
                    canvas.drawCircle(w * 0.38f, h * 0.28f, w * 0.09f, fillPaint)
                    canvas.drawLine(w * 0.20f, h * 0.50f, w * 0.80f, h * 0.50f, strokePaint)
                    canvas.drawCircle(w * 0.64f, h * 0.50f, w * 0.09f, fillPaint)
                    canvas.drawLine(w * 0.20f, h * 0.72f, w * 0.80f, h * 0.72f, strokePaint)
                    canvas.drawCircle(w * 0.44f, h * 0.72f, w * 0.09f, fillPaint)
                }
                ICON_BACKSPACE -> {
                    val path = Path().apply {
                        moveTo(w * 0.16f, h * 0.50f)
                        lineTo(w * 0.36f, h * 0.26f)
                        lineTo(w * 0.84f, h * 0.26f)
                        lineTo(w * 0.84f, h * 0.74f)
                        lineTo(w * 0.36f, h * 0.74f)
                        close()
                    }
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(w * 0.48f, h * 0.39f, w * 0.68f, h * 0.61f, strokePaint)
                    canvas.drawLine(w * 0.68f, h * 0.39f, w * 0.48f, h * 0.61f, strokePaint)
                }
                ICON_BACK_ARROW -> {
                    val cy = h * 0.50f
                    val startX = w * 0.20f
                    val endX = w * 0.82f
                    val wingLen = w * 0.26f
                    canvas.drawLine(startX, cy, endX, cy, backArrowPaint)
                    val chevron = Path().apply {
                        moveTo(startX + wingLen, cy - wingLen)
                        lineTo(startX, cy)
                        lineTo(startX + wingLen, cy + wingLen)
                    }
                    canvas.drawPath(chevron, backArrowPaint)
                }
            }
        }
    }

    private class TenDotKeypadIconView(context: Context, private val dotColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = dotColor
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = (w.coerceAtMost(h) * 0.10f).coerceAtLeast(2.5f)
            val cols = floatArrayOf(w * 0.25f, w * 0.50f, w * 0.75f)
            val rows = floatArrayOf(h * 0.16f, h * 0.39f, h * 0.62f, h * 0.85f)
            for (ri in 0..2) {
                for (ci in 0..2) {
                    canvas.drawCircle(cols[ci], rows[ri], r, paint)
                }
            }
            canvas.drawCircle(cols[1], rows[3], r, paint)
        }
    }

    private class HandsetIconView(context: Context, private val iconColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = iconColor
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 2.0f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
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
            canvas.drawPath(path, paint)
        }
    }

    /**
     * Modern Nothing OS Sonic Call Capsule (Replaces old-fashioned "CALL" text button in Dialpad).
     */
    private class ModernNothingCallButtonView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val outerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF17271D.toInt()
            style = Paint.Style.FILL
        }
        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF2B5239.toInt()
            style = Paint.Style.STROKE
            strokeWidth = density * 1.4f
        }
        private val coreFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NothingColors.CALL_GREEN
            style = Paint.Style.FILL
        }
        private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NothingColors.TEXT_PRIMARY
            style = Paint.Style.STROKE
            strokeWidth = density * 2.2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = density * 1.8f
            strokeCap = Paint.Cap.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NothingColors.TEXT_PRIMARY
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            val pad = density * 1.5f

            canvas.drawRoundRect(pad, pad, w - pad, h - pad, r, r, outerFillPaint)
            canvas.drawRoundRect(pad, pad, w - pad, h - pad, r, r, outerRingPaint)

            val inset = density * 5f
            val innerR = (h - inset * 2f) / 2f
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, innerR, innerR, coreFillPaint)

            val dotR = density * 2.0f
            canvas.drawCircle(w * 0.20f, h * 0.50f, dotR, dotPaint)
            canvas.drawCircle(w * 0.80f, h * 0.50f, dotR, dotPaint)

            val s = h * 0.42f
            val hx = w * 0.43f - s * 0.5f
            val hy = h * 0.50f - s * 0.5f
            val path = Path().apply {
                moveTo(hx + s * 0.22f, hy + s * 0.26f)
                quadTo(hx + s * 0.18f, hy + s * 0.52f, hx + s * 0.48f, hy + s * 0.76f)
                quadTo(hx + s * 0.68f, hy + s * 0.86f, hx + s * 0.80f, hy + s * 0.74f)
                lineTo(hx + s * 0.68f, hy + s * 0.58f)
                lineTo(hx + s * 0.56f, hy + s * 0.66f)
                quadTo(hx + s * 0.40f, hy + s * 0.54f, hx + s * 0.34f, hy + s * 0.42f)
                lineTo(hx + s * 0.44f, hy + s * 0.32f)
                close()
            }
            canvas.drawPath(path, iconStrokePaint)

            val arcCenterX = w * 0.48f
            val arcCenterY = h * 0.48f
            val r1 = h * 0.14f
            val r2 = h * 0.23f
            canvas.drawArc(
                RectF(arcCenterX - r1, arcCenterY - r1, arcCenterX + r1, arcCenterY + r1),
                -42f,
                84f,
                false,
                wavePaint
            )
            canvas.drawArc(
                RectF(arcCenterX - r2, arcCenterY - r2, arcCenterX + r2, arcCenterY + r2),
                -42f,
                84f,
                false,
                wavePaint
            )
        }
    }

    private class SearchIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NothingColors.TEXT_PRIMARY
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 2.0f
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawCircle(w * 0.44f, h * 0.44f, w * 0.26f, paint)
            canvas.drawLine(w * 0.64f, h * 0.64f, w * 0.84f, h * 0.84f, paint)
        }
    }

    private class BottomTabIconView(
        context: Context,
        private val kind: Int,
        private val tint: Int
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 1.8f
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            when (kind) {
                0 -> {
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.38f, strokePaint)
                    canvas.drawLine(w * 0.5f, h * 0.5f, w * 0.5f, h * 0.28f, strokePaint)
                    canvas.drawLine(w * 0.5f, h * 0.5f, w * 0.68f, h * 0.5f, strokePaint)
                }
                1 -> {
                    canvas.drawCircle(w * 0.5f, h * 0.33f, w * 0.18f, strokePaint)
                    val rect = RectF(w * 0.20f, h * 0.58f, w * 0.80f, h * 0.96f)
                    canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                }
                2 -> {
                    canvas.drawCircle(w * 0.28f, h * 0.5f, w * 0.18f, strokePaint)
                    canvas.drawCircle(w * 0.72f, h * 0.5f, w * 0.18f, strokePaint)
                    canvas.drawLine(w * 0.28f, h * 0.68f, w * 0.72f, h * 0.68f, strokePaint)
                }
                else -> {
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.36f, strokePaint)
                    canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.16f, fillPaint)
                }
            }
        }
    }

    private class NothingPillSwitchView(
        context: Context,
        private val checked: Boolean
    ) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            trackPaint.color = if (checked) 0xFF3A3A40.toInt() else 0xFF232327.toInt()
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)

            val pad = h * 0.16f
            val thumbR = (h - pad * 2f) / 2f
            val cx = if (checked) w - pad - thumbR else pad + thumbR
            thumbPaint.color = if (checked) NothingColors.TEXT_PRIMARY else 0xFF787880.toInt()
            canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
        }
    }

    // -------------------------------------------------------------------------
    // UI & Haptics Helpers
    // -------------------------------------------------------------------------

    private fun attachSpringPressEffect(view: View, minScale: Float = 0.94f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(minScale)
                        .scaleY(minScale)
                        .setDuration(75L)
                        .setInterpolator(DecelerateInterpolator(1.5f))
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(190L)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }

    private fun ovalBg(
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

    private fun vibrateTick() {
        if (!prefs.getBoolean("app_vibration", true)) return
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vib?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(10L)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Distinct tactile detent vibration fired when crossing the swipe threshold on a call card
     * or activating a secret 0x061 glyph interaction.
     */
    private fun vibrateThresholdDetent() {
        if (!prefs.getBoolean("app_vibration", true)) return
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vib?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(24L)
            }
        } catch (_: Exception) {
        }
    }
}

class NothingDialerApp : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        prewarmRamCacheFromDisk(this)
        try {
            CommSmsCache.loadFromDiskSnapshot(this)
            CommSmsCache.registerPersistentObservers(this)
            CommSmsCache.refreshAsync(this)
        } catch (_: Throwable) {}
        try {
            startService(Intent(this, KeepAliveRamService::class.java))
        } catch (_: Throwable) {}
    }

    companion object {
        fun prewarmRamCacheFromDisk(context: Context) {
            try {
                CommSmsCache.loadFromDiskSnapshot(context)
                CommSmsCache.registerPersistentObservers(context)
            } catch (_: Throwable) {}
            if (MainActivity.warmCallLogsCache.isNotEmpty()) return
            try {
                val prefs = context.getSharedPreferences("nothing_dialer_prefs", Context.MODE_PRIVATE)
                val raw = prefs.getString("fast_call_log_cache_v2", null)
                if (!raw.isNullOrBlank()) {
                    val parsed = mutableListOf<MainActivity.CallLogEntry>()
                    for (line in raw.split("\n")) {
                        val parts = line.split("\t")
                        if (parts.size >= 7) {
                            parsed.add(
                                MainActivity.CallLogEntry(
                                    id = parts[0],
                                    name = parts[1],
                                    number = parts[2],
                                    type = parts[3].toIntOrNull() ?: CallLog.Calls.INCOMING_TYPE,
                                    timestamp = parts[4].toLongOrNull() ?: 0L,
                                    durationSec = parts[5].toLongOrNull() ?: 0L,
                                    simLabel = parts[6]
                                )
                            )
                        }
                    }
                    if (parsed.isNotEmpty()) {
                        MainActivity.warmCallLogsCache = parsed.toList()
                    }
                }
            } catch (_: Throwable) {}
        }
    }
}

class KeepAliveRamService : android.app.Service() {
    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NothingDialerApp.prewarmRamCacheFromDisk(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NothingDialerApp.prewarmRamCacheFromDisk(applicationContext)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        try {
            val restartIntent = Intent(applicationContext, KeepAliveRamService::class.java).apply {
                setPackage(packageName)
            }
            val pi = android.app.PendingIntent.getService(
                applicationContext,
                1,
                restartIntent,
                android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            am?.set(
                android.app.AlarmManager.ELAPSED_REALTIME,
                android.os.SystemClock.elapsedRealtime() + 250L,
                pi
            )
            startService(restartIntent)
        } catch (_: Throwable) {}
    }
}

class KeepAliveBootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            NothingDialerApp.prewarmRamCacheFromDisk(context)
            context.startService(Intent(context, KeepAliveRamService::class.java))
        } catch (_: Throwable) {}
    }
}

class NothingDeviceAdminReceiver : android.app.admin.DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
            val admin = android.content.ComponentName(context, NothingDeviceAdminReceiver::class.java)
            if (dpm != null && (dpm.isDeviceOwnerApp(context.packageName) || dpm.isProfileOwnerApp(context.packageName))) {
                dpm.setUninstallBlocked(admin, "tech.nothing.dialer", true)
                dpm.setUninstallBlocked(admin, "tech.nothing.messages", true)
            }
        } catch (_: Throwable) {}
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "System OEM Phone & Messages protection is active and cannot be uninstalled."
    }
}


