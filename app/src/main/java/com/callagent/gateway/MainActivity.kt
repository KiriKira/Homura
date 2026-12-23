package com.callagent.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.callagent.gateway.background.BackgroundStatus
import com.callagent.gateway.background.GatewayBackgroundRuntime
import com.callagent.gateway.data.CredentialStore
import com.callagent.gateway.data.GatewayDatabase
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.mesh.JoinLink
import com.callagent.gateway.net.ControlApiClient
import com.callagent.gateway.net.ControlApiException
import com.callagent.gateway.net.MappingProposal
import com.callagent.gateway.net.ServerMapping
import com.callagent.gateway.service.CallLogEntry
import com.callagent.gateway.service.CallLogStore
import com.callagent.gateway.service.GatewayService
import com.callagent.gateway.sim.SimAutoSync
import com.callagent.gateway.sim.SimRegistry
import com.callagent.gateway.sms.SmsOutbox
import com.callagent.gateway.sms.SmsProviderRecovery
import com.callagent.gateway.ui.DetailList
import com.callagent.gateway.ui.GatewayHealth
import com.callagent.gateway.ui.GatewaySetupCard
import com.callagent.gateway.ui.GatewaySetupChecklist
import com.callagent.gateway.ui.GatewayUi
import com.callagent.gateway.ui.MeshNodesSection
import com.callagent.gateway.ui.Motion
import com.callagent.gateway.ui.SignalCard
import com.callagent.gateway.ui.StatusCard
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import com.google.android.material.R as MaterialR

/**
 * Homura's only screen: three pages behind a bottom navigation bar (status,
 * call and SMS records, settings), and the pages one goes into from there
 * (five settings pages and the run log), built in code in the same style as
 * the Madoka host app.
 *
 * Pages are built once. Status broadcasts and timers change texts, switches
 * and colors in place, so a refresh never takes focus away from a field being
 * edited or moves a list under the finger.
 */
class MainActivity : AppCompatActivity() {

    // ── Page structure ───────────────────────────────────
    private lateinit var rootWindow: LinearLayout
    private lateinit var tabHome: ScrollView
    private lateinit var tabTraffic: ScrollView
    private lateinit var tabConfig: ScrollView
    private lateinit var tabLogs: LinearLayout
    private lateinit var bottomNavigation: BottomNavigationView
    /** Every page by its name, tabs first. */
    private val pages = LinkedHashMap<String, View>()
    private var currentTab = ""
    /** Where "back" leads from a page that is not a tab. */
    private var returnTab = "config"
    private var syncingNavigation = false

    // ── Status page ──────────────────────────────────────
    private lateinit var statusCard: StatusCard
    private lateinit var homeCallCard: MaterialCardView
    private lateinit var callCardState: TextView
    private lateinit var callCardTimer: TextView
    private lateinit var callCardNumber: TextView
    private lateinit var callCardDetail: TextView
    private lateinit var btnHomeMute: MaterialButton
    private lateinit var btnHomeSnoop: MaterialButton
    private lateinit var btnHomeEnd: MaterialButton
    private lateinit var setupCard: GatewaySetupCard
    private lateinit var mobileCard: SignalCard
    private lateinit var wifiCard: SignalCard
    private lateinit var homeSimTile: GatewayUi.LiveTile
    private var permissionNotice: String? = null

    // ── Records page ─────────────────────────────────────
    private lateinit var trafficList: LinearLayout
    /** "all" | "in" | "out" | "sms" — what the records list shows.  A missed
     *  call is an inbound one that never carried audio, so it belongs under
     *  Incoming rather than in a category of its own. */
    private var callFilter = "all"
    /** What the list shows now; the same records are never drawn twice. */
    private var renderedTraffic: Triple<String, String, List<CallLogEntry>>? = null

    // ── Settings page ────────────────────────────────────
    /** The pairing form stands here until this phone is paired, then on the server page. */
    private lateinit var settingsFormSlot: LinearLayout
    private lateinit var serverFormSlot: LinearLayout
    private lateinit var pairedGroup: LinearLayout
    private lateinit var pairedTile: GatewayUi.LiveTile
    private lateinit var repairTile: GatewayUi.LiveTile
    private lateinit var pairingForm: LinearLayout
    private lateinit var serverEntry: GatewayUi.LiveTile
    private lateinit var simEntry: GatewayUi.LiveTile
    private lateinit var voiceEntry: GatewayUi.LiveTile
    private lateinit var smsEntry: GatewayUi.LiveTile
    private lateinit var backgroundEntry: GatewayUi.LiveTile
    private lateinit var controlUrl: TextInputEditText
    private lateinit var controlDeviceName: TextInputEditText
    private lateinit var controlPairingCode: TextInputEditText
    private lateinit var controlPairButton: MaterialButton
    private lateinit var controlStatus: TextView
    private var pairingFormOpen = false
    private lateinit var meshNodesSection: MeshNodesSection
    private lateinit var relayTile: GatewayUi.LiveTile
    private lateinit var localSimTile: GatewayUi.LiveTile
    private lateinit var simProposeTile: View
    private lateinit var simStatus: TextView
    private lateinit var simBindings: LinearLayout
    private lateinit var simConfirm: MaterialButton
    private lateinit var voiceTile: GatewayUi.LiveTile
    private lateinit var recoveryTile: GatewayUi.LiveTile
    private lateinit var scanTile: GatewayUi.LiveTile
    private lateinit var backgroundSwitch: MaterialSwitch
    private lateinit var notificationTile: GatewayUi.LiveTile
    private lateinit var batteryTile: GatewayUi.LiveTile

    // ── Logs page ────────────────────────────────────────
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView

    // ── Gateway state from the service ───────────────────
    private var bridgeState = "IDLE"
    /** Whether server call control is ready, as reported by the service. */
    private var callControlReady = false
    /** Whether the user started the voice runtime and it is still up. */
    private var voiceRunning = false
    private var callIncoming = true
    private var agentMuted = false
    private var monitoring = false
    /** When the service says the bridge came up.  Authoritative: the activity
     *  can be started, stopped and restarted several times during one call. */
    private var serviceCallStart = 0L
    private var callStartTime = 0L

    // ── SIM binding and SMS recovery ─────────────────────
    private val selectedSimBindings = mutableMapOf<String, SimRegistry.SimSubscription>()
    private var pendingMappingProposal: MappingProposal? = null
    private var simProposalSubscriptions: List<SimRegistry.SimSubscription> = emptyList()
    private var simChangeListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private val simChangeRunnable = Runnable { if (!isFinishing && !isDestroyed) refreshSimSummary() }
    private var controlBusy = false
    private var setupActiveSimCount = 0
    private var setupDetectedSimCount = 0
    private var pendingRecoveryMode: SmsProviderRecovery.HistoryMode? = null
    private var pendingRecoveryGatewayId: String? = null
    private var pendingRecoveryControlBaseUrl: String? = null
    private var recoveryPermissionRequestInFlight = false
    private val recoveryBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    // ── Editor restore across recreation ─────────────────
    private data class ConfigEditorRestore(
        val fieldId: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
        val imeVisible: Boolean
    )
    private var pendingConfigEditorRestore: ConfigEditorRestore? = null
    private var configEditorRestorePosted = false
    private var activityWindowHasFocus = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val netRunnable = object : Runnable {
        override fun run() {
            refreshNetworkInfo()
            // Signal and link speed drift constantly; five seconds is often
            // enough to be useful without being a battery drain.
            mainHandler.postDelayed(this, 5000)
        }
    }
    private val callTimerRunnable = object : Runnable {
        override fun run() {
            if (callStartTime <= 0) return
            val elapsedMs = System.currentTimeMillis() - callStartTime
            callCardTimer.text = formatElapsed(elapsedMs / 1000)
            callCardDetail.text = com.callagent.rtcmedia.RelayStatus.latest()?:"WebRTC 语音 · 服务器通话控制"
            // Tick on the second boundary of the call, not 1000ms after
            // whenever this happened to run: a flat delay accumulates the
            // handler's own latency, so the display drifts off the real
            // elapsed time and eventually skips or repeats a second.
            mainHandler.postDelayed(this, 1000 - (elapsedMs % 1000))
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                GatewayService.STATUS_ACTION -> {
                    val state = intent.getStringExtra("state") ?: return
                    val info = intent.getStringExtra("info") ?: ""
                    callControlReady = intent.getBooleanExtra("registered", callControlReady)
                    voiceRunning = intent.getBooleanExtra("voice_running", voiceRunning)
                    serviceCallStart = intent.getLongExtra("call_start", 0L)
                    updateCallState(state, info)
                    refreshBackgroundStatus()
                    appendLog("[$state] $info")
                }
                GatewayService.LOG_ACTION -> appendLog(intent.getStringExtra("msg") ?: return)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        voiceRunning = GatewayService.voiceRuntimeActive
        buildWindow()
        restoreControlUiState()
        if (savedInstanceState == null) handleJoinLink(intent)
        restorePendingSimProposal()

        // Only prompt on a fresh launch. The system permission sheet can
        // recreate this Activity on rotation; asking again would cover a
        // settings form the user is already editing.
        if (savedInstanceState == null) requestSmsPermissions()

        if (savedInstanceState != null) restoreUiState(savedInstanceState)
        restorePendingSmsRecovery(savedInstanceState)
        val restoredTab = savedInstanceState?.getString(STATE_CURRENT_TAB)
            ?.takeIf { it in pages } ?: "home"
        switchTab(restoredTab)
        if (savedInstanceState != null && restoredTab in FORM_TABS) queueConfigEditorRestore(savedInstanceState)
        savedInstanceState?.getInt(STATE_PAGE_SCROLL_Y, 0)?.takeIf { it > 0 && restoredTab in SETTINGS_PAGES }?.let { y ->
            val scroll = (pages.getValue(restoredTab) as LinearLayout).getChildAt(1)
            scroll.post { scroll.scrollTo(0, y) }
        }
        refreshBackgroundStatus()
        refreshSimSummary()

        // Restore only paired HTTPS control sync; voice needs an explicit
        // user-triggered diagnostic and confirmation.
        autoStartGateway()
        if (savedInstanceState != null && pendingRecoveryMode != null && !recoveryPermissionRequestInFlight) {
            window.decorView.post { if (!isFinishing && !isDestroyed) requestRecoveryPermissionOrConfigure() }
        }
    }

    // ── Window and pages ─────────────────────────────────

    private fun buildWindow() {
        tabHome = pageScroll(R.id.tabHome).also { it.addView(centered(buildHomePage())) }
        tabTraffic = pageScroll(R.id.tabTraffic).also { it.addView(centered(buildTrafficPage())) }
        tabConfig = pageScroll(R.id.tabConfig).also { it.addView(centered(buildSettingsPage())) }
        tabLogs = buildLogsPage()
        pages["home"] = tabHome
        pages["traffic"] = tabTraffic
        pages["config"] = tabConfig
        pages["logs"] = tabLogs
        pages["server"] = settingsPage(R.id.pageServer, "服务器与节点", ::buildServerPage)
        pages["sims"] = settingsPage(R.id.pageSims, "SIM 卡", ::buildSimPage)
        pages["voice"] = settingsPage(R.id.pageVoice, "远程通话", ::buildVoicePage)
        pages["sms"] = settingsPage(R.id.pageSms, "短信补收", ::buildSmsPage)
        pages["background"] = settingsPage(R.id.pageBackground, "后台与权限", ::buildBackgroundPage)
        val pageFrame = FrameLayout(this)
        pages.values.forEach {
            it.visibility = View.GONE
            pageFrame.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        bottomNavigation = BottomNavigationView(this).apply {
            id = R.id.bottomNavigation
            inflateMenu(R.menu.main_navigation)
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            // The root already pads for system bars and the keyboard; Material
            // would add the same bottom inset again and stretch the bar.
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets -> insets }
            setOnItemSelectedListener { item ->
                if (syncingNavigation) return@setOnItemSelectedListener true
                val destination = when (item.itemId) {
                    R.id.navHome -> "home"
                    R.id.navTraffic -> "traffic"
                    R.id.navSettings -> "config"
                    else -> return@setOnItemSelectedListener false
                }
                if (destination != currentTab) switchTab(destination)
                true
            }
        }
        rootWindow = LinearLayout(this).apply {
            id = R.id.rootWindow
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(MaterialR.attr.colorSurface))
            addView(pageFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomNavigation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootWindow) { view, insets ->
            val handledInsets = WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
            val safeArea = insets.getInsets(handledInsets)
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            // The root owns these insets. Passing them on lets Material's
            // BottomNavigationView apply the IME inset a second time,
            // stretching the bar to fill the keyboard height.
            WindowInsetsCompat.Builder(insets)
                .setInsets(handledInsets, Insets.NONE)
                .build()
        }
        setContentView(rootWindow)
        ViewCompat.requestApplyInsets(rootWindow)
    }

    private fun pageScroll(viewId: Int) = ScrollView(this).apply {
        id = viewId
        isFillViewport = true
        clipToPadding = false
    }

    /** Page content, width-capped and centered on tablets and unfolded phones. */
    private fun centered(content: View): FrameLayout = FrameLayout(this).apply {
        val widthDp = resources.configuration.screenWidthDp
        val width = if (widthDp > MAX_CONTENT_DP) dp(MAX_CONTENT_DP) else ViewGroup.LayoutParams.MATCH_PARENT
        addView(content, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }

    private fun verticalRoot(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
    }

    private fun buildHomePage(): LinearLayout {
        val content = verticalRoot()
        content.addView(title("Homura"))
        statusCard = StatusCard(this, ::handleHealthAction) { page ->
            switchTab(when (page) {
                GatewayHealth.Page.SIMS -> "sims"
                GatewayHealth.Page.LOGS -> "logs"
                GatewayHealth.Page.BACKGROUND -> "background"
            })
        }.apply { id = R.id.tvHomeStatusPill }
        content.addView(statusCard, fullWidthParams(bottom = 8))
        content.addView(buildCallCard())

        val setup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setupCard = GatewaySetupCard(setup, ::handleSetupAction)
        content.addView(setup)

        content.addView(GatewayUi.groupHeader(this, "信号"))
        val links = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        mobileCard = SignalCard(this, "移动网络", start = true) { showLinkDetails(mobile = true) }
        mobileCard.valueView.id = R.id.tvNetMobile
        wifiCard = SignalCard(this, "Wi-Fi", start = false) { showLinkDetails(mobile = false) }
        wifiCard.valueView.id = R.id.tvNetWifi
        links.addView(mobileCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        links.addView(wifiCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(2) })
        content.addView(links)
        homeSimTile = GatewayUi.LiveTile(this, GatewayUi.Position.LAST, "SIM 卡", R.drawable.ic_ui_sim,
            GatewayUi.chevron(this)) { switchTab("sims") }
        homeSimTile.summaryView.id = R.id.tvSimSummary
        content.addView(homeSimTile.view)
        return content
    }

    private fun buildCallCard(): MaterialCardView {
        homeCallCard = MaterialCardView(this).apply {
            id = R.id.homeCallCard
            radius = dp(28).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(color(MaterialR.attr.colorPrimaryContainer))
            layoutParams = fullWidthParams(bottom = 8)
            visibility = View.GONE
        }
        val onContainer = color(MaterialR.attr.colorOnPrimaryContainer)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        callCardState = MaterialTextView(this).apply {
            setTextAppearance(MaterialR.style.TextAppearance_Material3_LabelLarge)
            setTextColor(onContainer)
        }
        top.addView(callCardState, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        callCardTimer = MaterialTextView(this).apply {
            setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleMedium)
            setTextColor(onContainer)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        top.addView(callCardTimer)
        body.addView(top)
        callCardNumber = MaterialTextView(this).apply {
            setTextAppearance(MaterialR.style.TextAppearance_Material3_HeadlineSmall)
            setTextColor(onContainer)
            setPadding(0, dp(8), 0, 0)
            setTextIsSelectable(true)
        }
        body.addView(callCardNumber)
        callCardDetail = MaterialTextView(this).apply {
            setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
            setTextColor(onContainer)
            setPadding(0, dp(2), 0, dp(12))
        }
        body.addView(callCardDetail)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnHomeMute = callButton(R.id.btnHomeMute, "静音", R.drawable.ic_ui_mic_off, MaterialR.attr.colorSurfaceContainerLowest) { toggleAgentMute() }
        btnHomeSnoop = callButton(R.id.btnHomeSnoop, "监听", R.drawable.call_ui_speaker, MaterialR.attr.colorSurfaceContainerLowest) { toggleMonitor() }
        btnHomeEnd = callButton(R.id.btnHomeEnd, "挂断", R.drawable.call_ui_end, androidx.appcompat.R.attr.colorError) { endCall() }
        btnHomeEnd.setTextColor(color(MaterialR.attr.colorOnError))
        btnHomeEnd.iconTint = ColorStateList.valueOf(color(MaterialR.attr.colorOnError))
        listOf(btnHomeMute, btnHomeSnoop, btnHomeEnd).forEachIndexed { index, button ->
            buttons.addView(button, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
        body.addView(buttons)
        homeCallCard.addView(body)
        return homeCallCard
    }

    private fun callButton(viewId: Int, label: String, icon: Int, fillAttr: Int, onClick: () -> Unit) =
        MaterialButton(this).apply {
            id = viewId
            text = label
            isAllCaps = false
            setIconResource(icon)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(26)
            insetTop = 0
            insetBottom = 0
            backgroundTintList = ColorStateList.valueOf(color(fillAttr))
            setTextColor(color(MaterialR.attr.colorOnSurface))
            iconTint = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
            Motion.press(this, 0.95f)
            setOnClickListener { onClick() }
        }

    private fun buildTrafficPage(): LinearLayout {
        val content = verticalRoot()
        val header = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        header.addView(title("记录"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(iconButton(R.id.btnCfgClearRecents, R.drawable.ic_ui_delete, "清除最近记录") { confirmClearRecents() },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { bottomMargin = dp(4) })
        content.addView(header)
        val filters = ChipGroup(this).apply {
            id = R.id.trafficFilter
            isSingleSelection = true
            isSelectionRequired = true
            layoutParams = fullWidthParams(bottom = 8)
        }
        listOf(Triple(R.id.btnFilterAll, "全部", "all"), Triple(R.id.btnFilterIncoming, "来电", "in"),
            Triple(R.id.btnFilterOutgoing, "去电", "out"), Triple(R.id.btnFilterSms, "短信", "sms")).forEach { (viewId, label, filter) ->
            filters.addView(Chip(this, null, MaterialR.attr.chipStyle).apply {
                id = viewId
                text = label
                isCheckable = true
                isChecked = filter == callFilter
                setOnCheckedChangeListener { _, checked -> if (checked) setCallFilter(filter) }
            })
        }
        content.addView(filters)
        trafficList = LinearLayout(this).apply {
            id = R.id.homeTrafficList
            orientation = LinearLayout.VERTICAL
        }
        content.addView(trafficList)
        return content
    }

    /** The settings home: one line per page, and the pairing form while there is nothing else to set. */
    private fun buildSettingsPage(): LinearLayout {
        val content = verticalRoot()
        content.addView(title("设置"))
        pairingForm = buildPairingForm()
        settingsFormSlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(pairingForm) }
        content.addView(settingsFormSlot, fullWidthParams(bottom = 8))

        fun entry(position: GatewayUi.Position, title: String, icon: Int, page: String, viewId: Int) =
            GatewayUi.LiveTile(this, position, title, icon, GatewayUi.chevron(this)) { switchTab(page) }
                .also { it.view.id = viewId; content.addView(it.view) }
        serverEntry = entry(GatewayUi.Position.FIRST, "服务器与节点", R.drawable.ic_ui_server, "server", R.id.settingsServer)
        simEntry = entry(GatewayUi.Position.MIDDLE, "SIM 卡", R.drawable.ic_ui_sim, "sims", R.id.settingsSims)
        voiceEntry = entry(GatewayUi.Position.MIDDLE, "远程通话", R.drawable.call_ui_phone, "voice", R.id.settingsVoice)
        smsEntry = entry(GatewayUi.Position.MIDDLE, "短信补收", R.drawable.ic_ui_sms, "sms", R.id.settingsSms)
        backgroundEntry = entry(GatewayUi.Position.LAST, "后台与权限", R.drawable.ic_ui_battery, "background", R.id.settingsBackground)

        content.addView(GatewayUi.groupHeader(this, "备份"))
        content.addView(smsBackupTile(GatewayUi.Position.FIRST, R.id.btnCfgSmsBackup))
        content.addView(GatewayUi.tile(this, GatewayUi.Position.LAST, "全量备份与恢复",
            summary = "设置、配对、SIM 绑定和本机数据，加密存成一个文件",
            icon = R.drawable.ic_ui_archive, trailing = GatewayUi.chevron(this),
            onClick = { startActivity(Intent(this, com.callagent.gateway.backup.GatewayFullBackupActivity::class.java)) }
        ).apply { id = R.id.btnCfgFullBackup })

        content.addView(GatewayUi.groupHeader(this, "关于"))
        content.addView(GatewayUi.tile(this, GatewayUi.Position.FIRST, "运行日志",
            summary = "网关、通话与同步的最近事件", icon = R.drawable.ic_ui_logs,
            trailing = GatewayUi.chevron(this), onClick = { switchTab("logs") }).apply { id = R.id.btnCfgLogs })
        content.addView(GatewayUi.tile(this, GatewayUi.Position.LAST, "Homura",
            summary = "SIM 网关 · v${BuildConfig.VERSION_NAME}", icon = R.drawable.ic_ui_info))
        return content
    }

    /** A page one goes into: a bar with a way back, and [build]'s content below it. */
    private fun settingsPage(viewId: Int, title: String, build: (LinearLayout) -> Unit): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        build(content)
        return LinearLayout(this).apply {
            id = viewId
            orientation = LinearLayout.VERTICAL
            addView(centered(pageBar(title, R.id.btnPageBack).apply { setPadding(dp(4), dp(4), dp(8), 0) }),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(pageScroll(View.NO_ID).apply { addView(centered(content)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun pageBar(title: String, backId: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        addView(iconButton(backId, R.drawable.call_ui_back, "返回") { goBack() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(MaterialTextView(this@MainActivity).apply {
            text = title
            setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleLarge)
            setTextColor(color(MaterialR.attr.colorOnSurface))
            setPadding(dp(12), 0, dp(8), 0)
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun buildServerPage(content: LinearLayout) {
        pairedGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairedTile = GatewayUi.LiveTile(this, GatewayUi.Position.FIRST, "", R.drawable.ic_ui_server)
        pairedGroup.addView(pairedTile.view)
        repairTile = GatewayUi.LiveTile(this, GatewayUi.Position.LAST, "重新配对", R.drawable.ic_ui_link_off) {
            pairingFormOpen = !pairingFormOpen
            renderPairing()
        }
        repairTile.summary("换一台服务器会替换现在的配对")
        repairTile.view.id = R.id.btnControlRepair
        pairedGroup.addView(repairTile.view)
        serverFormSlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairedGroup.addView(serverFormSlot, fullWidthParams(top = 8))
        content.addView(pairedGroup)

        content.addView(GatewayUi.groupHeader(this, "其他节点"))
        val mesh = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(mesh)
        content.addView(note("每条短信会送到所有节点，主手机自动切换，不会重复收到，也不会重复发送。SIM 只需在主节点确认一次。"))
        meshNodesSection = MeshNodesSection(this, mesh,
            deviceName = { controlDeviceName.text.toString().trim().ifEmpty { Build.MODEL ?: "SIM 网关" } },
            onChanged = { GatewayService.startControl(this) })

        content.addView(GatewayUi.groupHeader(this, "网络"))
        relayTile = GatewayUi.LiveTile(this, GatewayUi.Position.SINGLE, "TURN 中继",
            com.callagent.rtcmedia.R.drawable.rtc_relay_ic_relay, GatewayUi.chevron(this)) {
            startActivity(Intent(this, com.callagent.rtcmedia.RelaySettingsActivity::class.java))
        }
        relayTile.view.id = R.id.settingsTurnRelay
        content.addView(relayTile.view)
    }

    private fun buildSimPage(content: LinearLayout) {
        localSimTile = GatewayUi.LiveTile(this, GatewayUi.Position.FIRST, "本机 SIM", R.drawable.ic_ui_sim)
        content.addView(localSimTile.view)
        simProposeTile = GatewayUi.tile(this, GatewayUi.Position.LAST, "同步 SIM 列表",
            summary = "插卡、拔卡或换卡后会自动同步，也可以在这里手动同步", icon = R.drawable.ic_ui_refresh,
            onClick = { proposeSimBindings() }).apply { id = R.id.btnSimPropose }
        content.addView(simProposeTile)
        simStatus = note("").apply { id = R.id.tvSimStatus; visibility = View.GONE }
        content.addView(simStatus)
        simBindings = LinearLayout(this).apply {
            id = R.id.llSimBindings
            orientation = LinearLayout.VERTICAL
        }
        content.addView(simBindings, fullWidthParams(top = 8))
        simConfirm = button("确认所选 SIM").apply {
            id = R.id.btnSimConfirm
            visibility = View.GONE
            setOnClickListener { confirmSimBindings() }
        }
        content.addView(simConfirm)
        content.addView(note("SIM 身份由服务器分配，ICCID 与 IMSI 不会上传。"))
    }

    private fun buildVoicePage(content: LinearLayout) {
        voiceTile = GatewayUi.LiveTile(this, GatewayUi.Position.FIRST, "", R.drawable.call_ui_phone,
            trailing = GatewayUi.chevron(this)) {
            if (!voiceRunning) openGatewayDiagnostics()
        }
        content.addView(voiceTile.view)
        content.addView(agentVolumeTile())
        content.addView(silenceHandsetTile())
    }

    private fun buildSmsPage(content: LinearLayout) {
        recoveryTile = GatewayUi.LiveTile(this, GatewayUi.Position.FIRST, "短信补收", R.drawable.ic_ui_sms,
            trailing = GatewayUi.chevron(this)) {
            if (runCatching { SmsProviderRecovery.status(this).configured }.getOrDefault(false)) return@LiveTile
            offerSmsRecovery()
        }
        recoveryTile.view.id = R.id.btnEnableSmsRecovery
        content.addView(recoveryTile.view)
        scanTile = GatewayUi.LiveTile(this, GatewayUi.Position.LAST, "立即补收并同步", R.drawable.ic_ui_refresh) {
            if (!recoveryBusy.get() && runCatching { SmsProviderRecovery.status(this).configured }.getOrDefault(false)) scanSmsRecovery()
        }
        scanTile.view.id = R.id.btnScanSmsRecovery
        content.addView(scanTile.view)
        content.addView(note("Homura 没在运行时，短信只存在系统收件箱里。补收会把它们读出来并送到服务器。"))
    }

    private fun buildBackgroundPage(content: LinearLayout) {
        backgroundSwitch = MaterialSwitch(this).apply {
            id = R.id.swBackgroundEnabled
            isSaveEnabled = false
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content.addView(switchTile(GatewayUi.Position.FIRST, "后台运行",
            "开机或被系统停止后自动恢复同步。通话需在诊断后手动启动。", R.drawable.ic_ui_refresh, backgroundSwitch) {
            setBackgroundEnabled(!backgroundSwitch.isChecked)
        })
        notificationTile = GatewayUi.LiveTile(this, GatewayUi.Position.MIDDLE, "通知", R.drawable.ic_ui_notifications,
            GatewayUi.chevron(this)) { openNotificationPermission() }
        notificationTile.view.id = R.id.btnOpenNotificationSettings
        content.addView(notificationTile.view)
        batteryTile = GatewayUi.LiveTile(this, GatewayUi.Position.LAST, "电池优化", R.drawable.ic_ui_battery,
            GatewayUi.chevron(this)) { GatewayBackgroundRuntime.openBatterySettings(this) }
        batteryTile.view.id = R.id.btnOpenBatterySettings
        content.addView(batteryTile.view)
    }

    private fun buildPairingForm(): LinearLayout {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(12))
            background = GatewayUi.tileBackground(this@MainActivity, GatewayUi.Position.SINGLE)
            layoutParams = GatewayUi.tileParams(this@MainActivity, GatewayUi.Position.SINGLE)
        }
        form.addView(body("在服务器上生成一次性的 gateway 配对码，填到这里。", selectable = false))
        val urlField = inputField("服务器地址（http:// 或 https://）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        controlUrl = (urlField.editText as TextInputEditText).apply {
            id = R.id.etControlUrl
            isSaveEnabled = false
            setSingleLine(true)
        }
        form.addView(urlField)
        val nameField = inputField("设备名称", InputType.TYPE_CLASS_TEXT)
        controlDeviceName = (nameField.editText as TextInputEditText).apply {
            id = R.id.etControlDeviceName
            isSaveEnabled = false
            setSingleLine(true)
        }
        form.addView(nameField)
        val codeField = inputField("一次性配对码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        controlPairingCode = (codeField.editText as TextInputEditText).apply {
            id = R.id.etControlPairingCode
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            // Not setSingleLine(): it replaces the password transformation
            // and would show the one-time code in clear text.
            maxLines = 1
        }
        form.addView(codeField)
        controlPairButton = button("配对网关").apply {
            id = R.id.btnControlPair
            setOnClickListener { pairControlGateway() }
        }
        form.addView(controlPairButton)
        controlStatus = body(UNPAIRED_STATUS).apply { id = R.id.tvControlStatus }
        form.addView(controlStatus)
        return form
    }

    private fun agentVolumeTile(): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
            background = GatewayUi.tileBackground(this@MainActivity, GatewayUi.Position.MIDDLE)
            layoutParams = GatewayUi.tileParams(this@MainActivity, GatewayUi.Position.MIDDLE)
        }
        val step = getSharedPreferences("gateway", MODE_PRIVATE).getInt("agent_vol_step", 0).coerceIn(-3, 3)
        val value = GatewayUi.subtitle(this, stepText(step))
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(GatewayUi.iconBadge(this, R.drawable.ic_ui_volume), LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(16) })
        head.addView(GatewayUi.title(this, "对方听到的音量"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(value)
        tile.addView(head)
        tile.addView(Slider(this).apply {
            id = R.id.sbCfgAgentVolume
            valueFrom = -3f
            valueTo = 3f
            stepSize = 1f
            this.value = step.toFloat()
            contentDescription = "对方听到的音量"
            addOnChangeListener { _, newValue, fromUser ->
                value.text = stepText(newValue.toInt())
                if (fromUser) getSharedPreferences("gateway", MODE_PRIVATE).edit()
                    .putInt("agent_vol_step", newValue.toInt()).apply()
            }
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) = Unit
                override fun onStopTrackingTouch(slider: Slider) = applyCallAudioSettings()
            })
        })
        tile.addView(GatewayUi.subtitle(this, "0 为默认，每一级约三分之一。对方说声音小就调高，失真就调低。", lines = 4))
        return tile
    }

    private fun silenceHandsetTile(): View {
        val switch = MaterialSwitch(this).apply {
            id = R.id.swCfgSilenceHandset
            isChecked = getSharedPreferences("gateway", MODE_PRIVATE).getBoolean("silence_handset", true)
            isSaveEnabled = false
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        return switchTile(GatewayUi.Position.LAST, "通话时静音本机",
            "关闭本机麦克风和听筒，避免回音。对方听不到主手机的声音时，请关闭此项。",
            R.drawable.call_ui_mic, switch) {
            switch.isChecked = !switch.isChecked
            getSharedPreferences("gateway", MODE_PRIVATE).edit().putBoolean("silence_handset", switch.isChecked).apply()
            applyCallAudioSettings()
        }
    }

    private fun buildLogsPage(): LinearLayout {
        val page = LinearLayout(this).apply {
            id = R.id.tabLogs
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(8), dp(12))
        }
        val bar = pageBar("运行日志", R.id.btnLogsBack)
        bar.addView(iconButton(R.id.btnLogsCopy, R.drawable.ic_ui_copy, "复制日志") { copyLog() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(iconButton(R.id.btnLogsClear, R.drawable.ic_ui_delete, "清除日志") { clearLog() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        page.addView(bar)
        tvLog = MaterialTextView(this).apply {
            id = R.id.tvLog
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(color(MaterialR.attr.colorOnSurface))
            setTextIsSelectable(true)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        svLog = ScrollView(this).apply {
            id = R.id.svLog
            background = GatewayUi.tileBackground(this@MainActivity, GatewayUi.Position.SINGLE)
            addView(tvLog)
        }
        page.addView(svLog, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            marginStart = dp(12)
            marginEnd = dp(8)
        })
        return page
    }

    private fun iconButton(viewId: Int, icon: Int, description: String, onClick: () -> Unit) =
        MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            id = viewId
            setIconResource(icon)
            iconTint = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
            iconSize = dp(24)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            contentDescription = description
            cornerRadius = dp(24)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }

    // ── Navigation ───────────────────────────────────────

    /** Show one of the pages and keep the bottom navigation in sync. */
    private fun switchTab(tab: String) {
        if (tab == currentTab) return
        val previous = currentTab
        if (tab !in TABS && previous.isNotBlank()) returnTab = if (previous in TABS) previous else "config"
        currentTab = tab
        pages.forEach { (name, page) -> page.visibility = if (name == tab) View.VISIBLE else View.GONE }
        val selectedId = when (tab) {
            "home" -> R.id.navHome
            "traffic" -> R.id.navTraffic
            else -> R.id.navSettings
        }
        if (bottomNavigation.selectedItemId != selectedId) {
            syncingNavigation = true
            bottomNavigation.selectedItemId = selectedId
            syncingNavigation = false
        }
        if (previous.isNotBlank()) Motion.enter(pages.getValue(tab), when {
            tab !in TABS -> Motion.Enter.FORWARD
            previous !in TABS && tab == returnTab -> Motion.Enter.BACKWARD
            else -> Motion.Enter.FADE
        })
        when (tab) {
            "home" -> refreshNetworkInfo()
            "traffic" -> renderTraffic()
            // The view scrolls as lines arrive, but only while it is visible;
            // opening it has to jump to the newest entry itself.
            "logs" -> svLog.post { svLog.fullScroll(ScrollView.FOCUS_DOWN) }
            else -> {
                if (tab == "server") meshNodesSection.render()
                refreshSettings()
            }
        }
    }

    /** Bring up the pairing form, wherever it stands now. */
    private fun openPairing() {
        pairingFormOpen = true
        renderPairing()
        val unpaired = CredentialStore.load(this) == null
        switchTab(if (unpaired) "config" else "server")
        // The form is the first thing on that page, which may have been left further down.
        if (unpaired) tabConfig.scrollTo(0, 0)
    }

    private fun goBack() = switchTab(returnTab)

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when (currentTab) {
            "home" -> super.onBackPressed()
            "traffic", "config" -> switchTab("home")
            else -> goBack()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleJoinLink(intent)
    }

    // ── Saved state ──────────────────────────────────────

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CURRENT_TAB, currentTab)
        outState.putString(STATE_LOGS_RETURN_TAB, returnTab)
        outState.putString(STATE_CALL_FILTER, callFilter)
        // The pairing code is a one-time secret and is never saved.
        outState.putString(STATE_CONTROL_URL, controlUrl.text.toString())
        outState.putString(STATE_CONTROL_DEVICE_NAME, controlDeviceName.text.toString())
        outState.putBoolean(STATE_PAIRING_FORM_OPEN, pairingFormOpen)
        outState.putInt(STATE_CFG_SCROLL_Y, tabConfig.scrollY)
        if (currentTab in SETTINGS_PAGES) {
            outState.putInt(STATE_PAGE_SCROLL_Y, (pages.getValue(currentTab) as LinearLayout).getChildAt(1).scrollY)
        }
        val focusedField = rootWindow.findFocus() as? EditText
        if (currentTab in FORM_TABS && focusedField != null && focusedField.id in CONFIG_RESTORABLE_FOCUS_FIELD_IDS) {
            outState.putInt(STATE_CONFIG_FOCUSED_FIELD_ID, focusedField.id)
            outState.putInt(STATE_CONFIG_SELECTION_START, focusedField.selectionStart.coerceAtLeast(0))
            outState.putInt(STATE_CONFIG_SELECTION_END, focusedField.selectionEnd.coerceAtLeast(0))
            outState.putBoolean(STATE_CONFIG_IME_VISIBLE,
                ViewCompat.getRootWindowInsets(rootWindow)?.isVisible(WindowInsetsCompat.Type.ime()) == true)
        }
        outState.putString(STATE_RECOVERY_MODE, pendingRecoveryMode?.name)
        outState.putString(STATE_RECOVERY_GATEWAY_ID, pendingRecoveryGatewayId)
        outState.putString(STATE_RECOVERY_CONTROL_BASE_URL, pendingRecoveryControlBaseUrl)
        outState.putBoolean(STATE_RECOVERY_PERMISSION_IN_FLIGHT, recoveryPermissionRequestInFlight)
    }

    private fun restoreUiState(state: Bundle) {
        returnTab = state.getString(STATE_LOGS_RETURN_TAB)?.takeIf { it in TABS } ?: "config"
        callFilter = state.getString(STATE_CALL_FILTER)?.takeIf { it in setOf("all", "in", "out", "sms") } ?: "all"
        listOf(R.id.btnFilterAll to "all", R.id.btnFilterIncoming to "in", R.id.btnFilterOutgoing to "out", R.id.btnFilterSms to "sms")
            .forEach { (viewId, filter) -> findViewById<Chip>(viewId).isChecked = filter == callFilter }
        state.getString(STATE_CONTROL_URL)?.let { controlUrl.setText(it) }
        state.getString(STATE_CONTROL_DEVICE_NAME)?.let { controlDeviceName.setText(it) }
        pairingFormOpen = state.getBoolean(STATE_PAIRING_FORM_OPEN)
        renderPairing()
        tabConfig.post { tabConfig.scrollTo(0, state.getInt(STATE_CFG_SCROLL_Y, 0)) }
    }

    private fun queueConfigEditorRestore(state: Bundle) {
        val fieldId = state.getInt(STATE_CONFIG_FOCUSED_FIELD_ID, View.NO_ID)
        if (fieldId !in CONFIG_RESTORABLE_FOCUS_FIELD_IDS) return
        pendingConfigEditorRestore = ConfigEditorRestore(
            fieldId = fieldId,
            selectionStart = state.getInt(STATE_CONFIG_SELECTION_START),
            selectionEnd = state.getInt(STATE_CONFIG_SELECTION_END),
            imeVisible = state.getBoolean(STATE_CONFIG_IME_VISIBLE)
        )
    }

    private fun scheduleConfigEditorRestoreWhenReady() {
        val restore = pendingConfigEditorRestore ?: return
        if (!activityWindowHasFocus || configEditorRestorePosted) return
        if (!rootWindow.isAttachedToWindow) return
        configEditorRestorePosted = true
        rootWindow.post {
            configEditorRestorePosted = false
            if (pendingConfigEditorRestore !== restore || !activityWindowHasFocus ||
                isFinishing || isDestroyed || !rootWindow.isAttachedToWindow
            ) return@post
            val field = findViewById<EditText>(restore.fieldId)
            if (!field.isAttachedToWindow || !field.isShown || !field.isEnabled || !field.requestFocus()) return@post
            val length = field.text.length
            field.setSelection(restore.selectionStart.coerceIn(0, length), restore.selectionEnd.coerceIn(0, length))
            pendingConfigEditorRestore = null
            if (restore.imeVisible) {
                WindowCompat.getInsetsController(window, rootWindow).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        scheduleConfigEditorRestoreWhenReady()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        activityWindowHasFocus = hasFocus
        if (hasFocus) scheduleConfigEditorRestoreWhenReady()
    }

    private fun restorePendingSmsRecovery(state: Bundle?) {
        pendingRecoveryMode = state?.getString(STATE_RECOVERY_MODE)
            ?.let { runCatching { SmsProviderRecovery.HistoryMode.valueOf(it) }.getOrNull() }
        pendingRecoveryGatewayId = state?.getString(STATE_RECOVERY_GATEWAY_ID)
        pendingRecoveryControlBaseUrl = state?.getString(STATE_RECOVERY_CONTROL_BASE_URL)
        recoveryPermissionRequestInFlight = state?.getBoolean(STATE_RECOVERY_PERMISSION_IN_FLIGHT) == true
        val currentSession = CredentialStore.load(this)
        if (pendingRecoveryMode != null && (pendingRecoveryGatewayId != currentSession?.gatewayId ||
                pendingRecoveryControlBaseUrl != currentSession?.controlBaseUrl)) {
            clearPendingSmsRecovery()
            Toast.makeText(this, "配对账户已变化，短信补收确认已取消。", Toast.LENGTH_LONG).show()
        }
    }

    private fun clearPendingSmsRecovery() {
        pendingRecoveryMode = null
        pendingRecoveryGatewayId = null
        pendingRecoveryControlBaseUrl = null
        recoveryPermissionRequestInFlight = false
    }

    // ── Lifecycle ────────────────────────────────────────

    override fun onResume() {
        super.onResume()
        if (SmsProviderRecovery.status(this).configured) scanSmsRecovery()
        val filter = IntentFilter().apply {
            addAction(GatewayService.STATUS_ACTION)
            addAction(GatewayService.LOG_ACTION)
        }
        // NOT_EXPORTED: the service sends these with setPackage(), so nothing
        // outside the app has any business delivering them — exported, any
        // installed app could feed the UI fabricated status and log lines.
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        // Re-render from the service's buffer rather than consuming it: the
        // lines are already stamped with when each event happened, and
        // replacing the view means a recreated activity shows the full recent
        // history instead of whatever it happened to witness.
        val buffered = GatewayService.logSnapshot()
        if (buffered.isNotEmpty()) {
            tvLog.text = buffered.joinToString("\n", postfix = "\n")
            svLog.post { svLog.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        voiceRunning = GatewayService.voiceRuntimeActive
        if (callStartTime > 0) {
            mainHandler.removeCallbacks(callTimerRunnable)
            callTimerRunnable.run()
        }
        if (currentTab == "traffic") renderTraffic()
        if (currentTab == "server") meshNodesSection.render()
        if (currentTab in SETTINGS_PAGES || currentTab == "config") refreshSettings()
        mainHandler.removeCallbacks(netRunnable)
        netRunnable.run()
        refreshBackgroundStatus()
        refreshSimSummary()
        watchSimChanges()

        // Ask the service where it is.  Status is only pushed on change, so
        // opening the app onto an already-running gateway would otherwise show
        // a stale state until something happened.
        startService(Intent(this, GatewayService::class.java).apply {
            action = GatewayService.ACTION_STATUS
        })
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(callTimerRunnable)
        mainHandler.removeCallbacks(netRunnable)
        mainHandler.removeCallbacks(simChangeRunnable)
        unregisterReceiver(statusReceiver)
        simChangeListener?.let { listener ->
            runCatching { getSystemService(SubscriptionManager::class.java)?.removeOnSubscriptionsChangedListener(listener) }
        }
        simChangeListener = null
    }

    /**
     * Watches for cards being inserted or removed while Homura is open. A
     * tray with two cards reports them one after the other, so wait for the
     * list to settle before syncing.
     */
    private fun watchSimChanges() {
        if (simChangeListener != null) return
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                mainHandler.removeCallbacks(simChangeRunnable)
                mainHandler.postDelayed(simChangeRunnable, SIM_CHANGE_SETTLE_MILLIS)
            }
        }
        val registered = runCatching {
            getSystemService(SubscriptionManager::class.java)?.addOnSubscriptionsChangedListener(listener) != null
        }.getOrDefault(false)
        if (registered) simChangeListener = listener
    }

    // ── Status page ──────────────────────────────────────

    private fun refreshBackgroundStatus() {
        val status = readBackgroundStatus()
        refreshOverview(status)
        if (currentTab in SETTINGS_PAGES || currentTab == "config") refreshSettings(status)
    }

    private fun readBackgroundStatus(): BackgroundStatus? = runCatching { GatewayBackgroundRuntime.snapshot(this) }.getOrNull()

    /** The status card and the steps below it, from local state; cheap enough to run on every status refresh. */
    private fun refreshOverview(status: BackgroundStatus? = readBackgroundStatus()) {
        val smsGranted = listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS).all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        val paired = CredentialStore.load(this) != null
        val checklist = GatewaySetupChecklist.build(GatewaySetupChecklist.Input(
            paired = paired,
            smsPermissionsGranted = smsGranted,
            activeSimCount = setupActiveSimCount,
            detectedSimCount = setupDetectedSimCount,
            proposalPending = pendingMappingProposal != null,
            backgroundEnabled = status?.enabled == true,
            backgroundRunning = status?.running == true,
            notificationsEnabled = status?.notificationsEnabled == true,
            batteryExempt = status?.batteryExempt == true,
            voiceRunning = voiceRunning,
            callControlReady = callControlReady
        ))
        val connection = status?.let {
            listOfNotNull(localizedBackgroundConnection(it.connectionLabel), it.lastSyncAt?.let(::syncedAt)).joinToString(" · ")
        }.orEmpty()
        val trouble = GatewayHealth.troubleOf(status?.running == true, status?.issue)
        statusCard.show(GatewayHealth.of(GatewayHealth.Input(
            paired = paired,
            readable = status != null,
            backgroundEnabled = status?.enabled == true,
            backgroundRunning = status?.running == true,
            voiceRunning = voiceRunning,
            callControlReady = callControlReady,
            stepsLeft = checklist.left,
            connection = connection,
            trouble = trouble
        )))
        // While unpaired, or in trouble, the card itself says so; a second notice would repeat it.
        val issue = status?.issue?.takeIf { paired && trouble == GatewayHealth.Trouble.NONE && it.isNotBlank() }?.let(::localizedBackgroundIssue)
        setupCard.render(checklist.todo, listOfNotNull(issue, permissionNotice))
    }

    private fun syncedAt(time: Long): String {
        val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(time))
        val day = dayGroup(time)
        return if (day == "今天") "$clock 同步过" else "$day $clock 同步过"
    }

    private fun handleHealthAction(action: GatewayHealth.Action) {
        when (action) {
            GatewayHealth.Action.PAIR -> openPairing()
            GatewayHealth.Action.ENABLE_BACKGROUND -> setBackgroundEnabled(true)
            GatewayHealth.Action.RECONNECT -> {
                if (!GatewayBackgroundRuntime.allowedRecovery(this)) {
                    Toast.makeText(this, "请先在设置中重新启用后台运行", Toast.LENGTH_LONG).show()
                    return
                }
                appendLog("Reconnect requested")
                Toast.makeText(this, "正在重新连接…", Toast.LENGTH_SHORT).show()
                startService(Intent(this, GatewayService::class.java).apply { this.action = GatewayService.ACTION_RECONNECT })
            }
            GatewayHealth.Action.NONE -> Unit
        }
    }

    private fun handleSetupAction(action: GatewaySetupChecklist.Action) {
        when (action) {
            GatewaySetupChecklist.Action.OPEN_PAIRING -> openPairing()
            GatewaySetupChecklist.Action.OPEN_SIMS -> {
                requestSmsPermissions()
                switchTab("sims")
            }
            GatewaySetupChecklist.Action.ENABLE_BACKGROUND -> setBackgroundEnabled(true)
            GatewaySetupChecklist.Action.OPEN_BATTERY -> GatewayBackgroundRuntime.openBatterySettings(this)
            GatewaySetupChecklist.Action.OPEN_NOTIFICATIONS -> openNotificationPermission()
            GatewaySetupChecklist.Action.START_VOICE -> openGatewayDiagnostics()
            GatewaySetupChecklist.Action.NONE -> Unit
        }
    }

    // ── Live call ────────────────────────────────────────

    private fun updateCallState(state: String, info: String) {
        val previous = bridgeState
        bridgeState = state
        when (state) {
            "GSM_RINGING" -> callIncoming = true
            "GSM_DIALING" -> callIncoming = false
        }
        val inCall = state in CALL_STATES
        if (!inCall) {
            Motion.reveal(homeCallCard, false)
            callStartTime = 0L
            mainHandler.removeCallbacks(callTimerRunnable)
            // Mute and the monitor are per call; do not carry them into the next one.
            agentMuted = false
            monitoring = false
            updateCallButtons()
            if (previous in CALL_STATES) renderTraffic()
            return
        }
        Motion.reveal(homeCallCard, true)
        val number = GsmCallManager.currentNumber?.takeIf { it.isNotBlank() } ?: info
        callCardNumber.text = number.ifBlank { "未知号码" }
        val direction = if (callIncoming) "来电" else "去电"
        callCardState.text = when (state) {
            "GSM_RINGING" -> "来电 · 等待主手机接听"
            "GSM_DIALING" -> "正在呼叫"
            "BRIDGED" -> "正在通话 · $direction"
            else -> "正在结束"
        }
        callCardDetail.text = "WebRTC 语音 · 服务器通话控制"
        if (state == "BRIDGED") {
            callStartTime = if (serviceCallStart > 0) serviceCallStart else System.currentTimeMillis()
            mainHandler.removeCallbacks(callTimerRunnable)
            callTimerRunnable.run()
        } else {
            callCardTimer.text = ""
        }
        updateCallButtons()
    }

    private fun updateCallButtons() {
        val live = bridgeState == "BRIDGED"
        btnHomeMute.isEnabled = live
        btnHomeSnoop.isEnabled = live
        btnHomeMute.text = if (agentMuted) "取消静音" else "静音"
        btnHomeSnoop.text = if (monitoring) "停止监听" else "监听"
    }

    /** Cut the agent's audio to the caller.  The call stays up; this only
     *  silences what the agent is sending, for when it says something wrong. */
    private fun toggleAgentMute() {
        agentMuted = !agentMuted
        startService(Intent(this, GatewayService::class.java).apply {
            action = GatewayService.ACTION_MUTE_AGENT
            putExtra(GatewayService.EXTRA_MUTE_ON, agentMuted)
        })
        updateCallButtons()
        appendLog(if (agentMuted) "Agent muted to caller" else "Agent unmuted")
    }

    /** Listen in on the live call through the speaker.  The microphone is not
     *  touched — it stays muted, so the room is never audible to either side. */
    private fun toggleMonitor() {
        monitoring = !monitoring
        startService(Intent(this, GatewayService::class.java).apply {
            action = GatewayService.ACTION_MONITOR
            putExtra(GatewayService.EXTRA_MONITOR_ON, monitoring)
        })
        updateCallButtons()
        appendLog(if (monitoring) "Snoop on — both sides on the speaker" else "Snoop off")
    }

    private fun endCall() {
        if (GsmCallManager.activeCall != null) {
            callCardState.text = "正在结束"
            GsmCallManager.hangupCall()
        }
    }

    // ── Network ──────────────────────────────────────────

    /**
     * Signal strength in dBm, or null when the modem has no usable reading.
     *
     * SignalStrength.getCellSignalStrengths() is API 29 and minSdk here is 26,
     * so below Q the method does not exist and calling it throws
     * NoSuchMethodError, which is an Error that no catch around it contains.
     * The pre-Q reading is getGsmSignalStrength(), which reports ASU rather
     * than dBm: 0..31 maps linearly onto -113..-51 dBm, and 99 means unknown.
     */
    @Suppress("DEPRECATION")
    private fun signalDbm(ss: android.telephony.SignalStrength?): Int? {
        if (ss == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return ss.cellSignalStrengths.firstOrNull()?.dbm
        }
        val asu = ss.gsmSignalStrength
        return if (asu in 0..31) -113 + 2 * asu else null
    }

    @SuppressLint("MissingPermission")
    private fun refreshNetworkInfo() {
        try {
            val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
            val name = tm.networkOperatorName?.ifEmpty { "无服务" } ?: "无服务"
            val type = when (tm.dataNetworkType) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                TelephonyManager.NETWORK_TYPE_HSPAP,
                TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
                TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
                else -> null
            }
            val strength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) tm.signalStrength else null
            val dbm = signalDbm(strength)?.takeIf { it != Int.MAX_VALUE }
            mobileCard.show(strength?.level, name, listOfNotNull(type, dbm?.let { "$it dBm" }).joinToString(" · "))
        } catch (_: Exception) {
            mobileCard.show(null, "无法读取", "")
        }

        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo
            when {
                !wm.isWifiEnabled -> wifiCard.show(null, "已关闭", "")
                // networkId is NOT a connectivity test: without location
                // permission getConnectionInfo() comes back redacted with
                // networkId = -1 even on a healthy connection.  Connectivity
                // comes from NetworkCapabilities; link metrics are not
                // location-gated and are still readable here.
                !onWifi -> wifiCard.show(null, "未连接", "")
                else -> {
                    @Suppress("DEPRECATION")
                    val raw = info?.ssid?.trim('"').orEmpty()
                    val ssid = if (raw.isEmpty() || raw.contains("unknown", true)) "已连接" else raw
                    @Suppress("DEPRECATION")
                    val freq = info?.frequency ?: 0
                    @Suppress("DEPRECATION")
                    val rssi = info?.rssi ?: 0
                    val band = if (freq > 4000) "5 GHz" else "2.4 GHz"
                    @Suppress("DEPRECATION")
                    val level = android.net.wifi.WifiManager.calculateSignalLevel(rssi, 5)
                    wifiCard.show(level, ssid, "$band · $rssi dBm")
                }
            }
        } catch (_: Exception) {
            wifiCard.show(null, "无法读取", "")
        }
    }

    /**
     * Everything known about one of the two links.  What the framework can
     * answer is shown immediately; the cell list and the pings are appended
     * as they arrive, so the dialog is never blank while a ping runs.
     */
    private fun showLinkDetails(mobile: Boolean) {
        val details = DetailList(this).apply { rows(if (mobile) mobileDetailsFast() else wifiDetailsFast()) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (mobile) "移动网络" else "Wi-Fi")
            .setView(ScrollView(this).apply { addView(details) })
            .setPositiveButton("关闭", null)
            .show()

        fun add(change: DetailList.() -> Unit) = runOnUiThread { if (dialog.isShowing) details.change() }

        Thread({
            if (mobile) {
                // Cell identity is location data as far as Android is
                // concerned: the only way to read it is getAllCellInfo() with
                // an explicitly granted ACCESS_FINE_LOCATION.
                val cells = describeCells()
                add { cells.forEach { (title, rows) -> section(title); rows(rows) } }
            } else {
                val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val gw = connectivity.getLinkProperties(connectivity.activeNetwork)?.routes
                    ?.firstOrNull { it.isDefaultRoute && it.gateway?.isAnyLocalAddress == false }?.gateway?.hostAddress.orEmpty()
                // MAC addresses are privacy restricted; diagnostics must not open su.
                add { row("路由器地址", gw); section("连通性") }
                if (gw.isNotEmpty()) pingAvg(gw).let { add { row("路由器", it) } }
                val server = CredentialStore.load(this)?.controlBaseUrl
                    ?.let { runCatching { java.net.URI(it).host }.getOrNull() }.orEmpty()
                if (server.isNotEmpty()) pingAvg(server).let { add { row("服务器", "$it\n$server") } }
            }
        }, "link-details").start()
    }

    /** Mobile facts the framework answers instantly. */
    @SuppressLint("MissingPermission")
    private fun mobileDetailsFast(): List<Pair<String, String>> = buildList {
        try {
            val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
            add("运营商" to tm.networkOperatorName.orEmpty())
            add("MCC/MNC" to tm.networkOperator.orEmpty())
            add("国家/地区" to tm.networkCountryIso.orEmpty().uppercase())
            add("SIM 运营商" to tm.simOperatorName.orEmpty())
            add("SIM 状态" to simStateName(tm.simState))
            add("漫游" to if (tm.isNetworkRoaming) "是" else "否")
            add("数据网络" to networkTypeName(tm.dataNetworkType))
            add("语音网络" to networkTypeName(tm.voiceNetworkType))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tm.signalStrength?.cellSignalStrengths?.forEach { c ->
                    add("信号" to "${c.dbm} dBm · ${c.level}/4 · ${c.javaClass.simpleName.removePrefix("CellSignalStrength")}")
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                signalDbm(tm.signalStrength)?.let { add("信号" to "$it dBm") }
            }
        } catch (e: Exception) {
            add("读取失败" to e.message.orEmpty())
        }
    }

    /** WiFi facts the framework answers instantly. */
    private fun wifiDetailsFast(): List<Pair<String, String>> = buildList {
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            add("Wi-Fi" to if (wm.isWifiEnabled) "已打开" else "已关闭")
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo
            @Suppress("DEPRECATION")
            val ssidRaw = info?.ssid?.trim('"').orEmpty()
            add("名称" to if (ssidRaw.contains("unknown", true)) "" else ssidRaw)
            @Suppress("DEPRECATION")
            val bssid = info?.bssid.orEmpty()
            add("BSSID" to if (bssid.startsWith("02:00:00")) "" else bssid)
            add("加密" to wifiSecurityName(info))
            @Suppress("DEPRECATION")
            val freq = info?.frequency ?: 0
            @Suppress("DEPRECATION")
            add("链路速率" to "${info?.linkSpeed ?: -1} Mbps")
            add("频率" to "$freq MHz（${if (freq > 4000) "5 GHz" else "2.4 GHz"}）")
            @Suppress("DEPRECATION")
            add("信号" to "${info?.rssi ?: 0} dBm")
            // IP and DNS come from LinkProperties: no root, no permission, and
            // it reports what the network actually resolved with.
            val cm = getSystemService(ConnectivityManager::class.java)
            val lp = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
            val ip = lp?.linkAddresses?.firstOrNull { it.address.hostAddress?.contains('.') == true }
            add("本机地址" to ip?.address?.hostAddress.orEmpty())
            add("DNS" to lp?.dnsServers?.mapNotNull { it.hostAddress }?.joinToString("\n").orEmpty())
        } catch (e: Exception) {
            add("读取失败" to e.message.orEmpty())
        }
    }

    /**
     * Serving cell and neighbours.  Can take a moment — the radio is polled —
     * so it is called off the main thread.
     */
    @SuppressLint("MissingPermission")
    private fun describeCells(): List<Pair<String, List<Pair<String, String>>>> {
        fun nothing(why: String) = listOf("小区" to listOf("无法读取" to why))
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return nothing("需要位置权限（Magisk 模块会在开机时授予）")
        return try {
            val tm = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
            val cells = tm.allCellInfo
            if (cells.isNullOrEmpty()) return nothing("系统没有报告小区")
            cells.take(6).map { (if (it.isRegistered) "当前小区" else "相邻小区") to describeCell(it) }
        } catch (e: Exception) {
            nothing(e.message.orEmpty())
        }
    }

    /**
     * One cell as names and values, matching the rest of the
     * dialog.  Int.MAX_VALUE is the API's "unknown", not a real reading, so it
     * is shown as a dash rather than a nine-digit number.
     */
    @Suppress("DEPRECATION")
    private fun describeCell(info: android.telephony.CellInfo): List<Pair<String, String>> = buildList {
        fun row(name: String, value: String) { add(name to value) }
        fun num(x: Int) = if (x == Int.MAX_VALUE) "—" else x.toString()
        fun sig(s: android.telephony.CellSignalStrength) = "${s.dbm} dBm · ${s.level}/4"

        // Subject-less `when` so the CellInfoNr branch can carry an SDK guard.
        // The class is API 29, and an `is` test against a class the platform
        // does not have is itself the hazard.
        when {
            info is android.telephony.CellInfoLte -> {
                val id = info.cellIdentity
                row("类型", "LTE")
                row("小区 ID", num(id.ci))
                row("PCI", num(id.pci))
                row("TAC", num(id.tac))
                row("EARFCN", num(id.earfcn))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    row("MCC/MNC", "${id.mccString ?: "—"}/${id.mncString ?: "—"}")
                    id.operatorAlphaLong?.toString()?.takeIf { it.isNotBlank() }?.let { row("运营商", it) }
                } else {
                    row("MCC/MNC", "${num(id.mcc)}/${num(id.mnc)}")
                }
                row("信号", sig(info.cellSignalStrength))
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is android.telephony.CellInfoNr -> {
                val id = info.cellIdentity as? android.telephony.CellIdentityNr
                row("类型", "5G NR")
                row("NCI", id?.nci?.toString() ?: "—")
                row("PCI", num(id?.pci ?: Int.MAX_VALUE))
                row("TAC", num(id?.tac ?: Int.MAX_VALUE))
                row("NRARFCN", num(id?.nrarfcn ?: Int.MAX_VALUE))
                row("MCC/MNC", "${id?.mccString ?: "—"}/${id?.mncString ?: "—"}")
                row("信号", sig(info.cellSignalStrength))
            }
            info is android.telephony.CellInfoWcdma -> {
                val id = info.cellIdentity
                row("类型", "WCDMA")
                row("小区 ID", num(id.cid))
                row("LAC", num(id.lac))
                row("PSC", num(id.psc))
                row("UARFCN", num(id.uarfcn))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    row("MCC/MNC", "${id.mccString ?: "—"}/${id.mncString ?: "—"}")
                } else {
                    row("MCC/MNC", "${num(id.mcc)}/${num(id.mnc)}")
                }
                row("信号", sig(info.cellSignalStrength))
            }
            info is android.telephony.CellInfoGsm -> {
                val id = info.cellIdentity
                row("类型", "GSM")
                row("小区 ID", num(id.cid))
                row("LAC", num(id.lac))
                row("ARFCN", num(id.arfcn))
                row("BSIC", num(id.bsic))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    row("MCC/MNC", "${id.mccString ?: "—"}/${id.mncString ?: "—"}")
                } else {
                    row("MCC/MNC", "${num(id.mcc)}/${num(id.mnc)}")
                }
                row("信号", sig(info.cellSignalStrength))
            }
            else -> {
                row("类型", info.javaClass.simpleName.removePrefix("CellInfo"))
                // The CellInfo base class only grew getCellSignalStrength() in API 30.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) row("信号", sig(info.cellSignalStrength))
            }
        }
    }

    /**
     * The link's security type — the cipher in use, not the passphrase.
     * The stored key is deliberately not shown: it is the network's actual
     * credential and a diagnostics panel is the wrong place for it.
     */
    private fun wifiSecurityName(info: android.net.wifi.WifiInfo?): String {
        if (info == null) return "—"
        // getCurrentSecurityType() is API 31; a missing method raises
        // NoSuchMethodError, which no catch below would contain.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "—"
        return try {
            when (info.currentSecurityType) {
                android.net.wifi.WifiInfo.SECURITY_TYPE_OPEN -> "未加密"
                android.net.wifi.WifiInfo.SECURITY_TYPE_WEP -> "WEP"
                android.net.wifi.WifiInfo.SECURITY_TYPE_PSK -> "WPA/WPA2-PSK"
                android.net.wifi.WifiInfo.SECURITY_TYPE_EAP -> "WPA-EAP"
                android.net.wifi.WifiInfo.SECURITY_TYPE_SAE -> "WPA3-SAE"
                android.net.wifi.WifiInfo.SECURITY_TYPE_OWE -> "OWE（增强开放）"
                android.net.wifi.WifiInfo.SECURITY_TYPE_WAPI_PSK -> "WAPI-PSK"
                android.net.wifi.WifiInfo.SECURITY_TYPE_WAPI_CERT -> "WAPI-CERT"
                android.net.wifi.WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> "WPA3-Enterprise"
                android.net.wifi.WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> "WPA3-Enterprise 192-bit"
                android.net.wifi.WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2 -> "Passpoint R1/R2"
                android.net.wifi.WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> "Passpoint R3"
                else -> "未知"
            }
        } catch (_: Exception) {
            "—"
        }
    }

    /** Average round-trip to a host, or why it failed. */
    private fun pingAvg(host: String): String {
        val out = try {
            val process = ProcessBuilder("/system/bin/ping", "-c", "3", "-W", "2", "--", host)
                .redirectErrorStream(true).start()
            if (!process.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "超时"
            }
            process.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            return "无法测试"
        }
        val avg = Regex("= [0-9.]+/([0-9.]+)/").find(out)?.groupValues?.getOrNull(1)
        val loss = Regex("([0-9]+)% packet loss").find(out)?.groupValues?.getOrNull(1)
        return when {
            avg != null -> "平均 $avg ms" + (loss?.takeIf { it != "0" }?.let { "，丢包 $it%" } ?: "")
            loss == "100" -> "没有回应"
            else -> out.lines().firstOrNull { it.isNotBlank() } ?: "无法到达"
        }
    }

    private fun simStateName(state: Int): String = when (state) {
        TelephonyManager.SIM_STATE_READY -> "就绪"
        TelephonyManager.SIM_STATE_ABSENT -> "无卡"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "需要 PIN"
        TelephonyManager.SIM_STATE_PUK_REQUIRED -> "需要 PUK"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "网络锁定"
        TelephonyManager.SIM_STATE_NOT_READY -> "未就绪"
        else -> "未知（$state）"
    }

    private fun networkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT,
        TelephonyManager.NETWORK_TYPE_IDEN -> "2G"
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_EHRPD,
        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        else -> "未知"
    }

    @SuppressLint("MissingPermission")
    private fun refreshSimSummary() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            showSims("需要电话权限才能读取", alert = true)
            refreshOverview()
            return
        }
        val subscriptions = runCatching {
            getSystemService(SubscriptionManager::class.java)
                ?.activeSubscriptionInfoList
                .orEmpty()
                .sortedBy { it.simSlotIndex }
        }.getOrElse {
            showSims("读取失败，请检查系统权限", alert = true)
            return
        }
        if (subscriptions.isEmpty()) {
            showSims("没有检测到已启用的 SIM", alert = true)
            setupDetectedSimCount = 0
            setupActiveSimCount = 0
            refreshOverview()
            return
        }
        val labels = subscriptions.map { info ->
            val slot = if (info.simSlotIndex >= 0) "SIM ${info.simSlotIndex + 1}" else "SIM"
            val carrier = info.carrierName?.toString()?.trim().orEmpty()
            if (carrier.isBlank()) slot else "$slot $carrier"
        }
        setupDetectedSimCount = subscriptions.size
        val registry = runCatching { SimRegistry.snapshot(this) }.getOrNull()
        setupActiveSimCount = registry?.mappings?.count { it.identityState != SimRegistry.IdentityState.UNVERIFIED } ?: 0
        val bound = when {
            setupActiveSimCount >= subscriptions.size -> "已绑定"
            setupActiveSimCount == 0 -> "未绑定"
            else -> "已绑定 $setupActiveSimCount 张"
        }
        showSims("${labels.joinToString("，")} · $bound", alert = setupActiveSimCount < subscriptions.size)
        refreshOverview()
        registry?.let(::autoSyncSimsIfChanged)
    }

    /** Before pairing nothing depends on the cards yet, so nothing is marked as wrong. */
    private fun showSims(text: String, alert: Boolean = false) {
        val marked = alert && CredentialStore.load(this) != null
        listOf(homeSimTile, localSimTile, simEntry).forEach { it.summary(text, marked) }
    }

    /**
     * Sync and confirm the SIM list by itself once the cards in this phone
     * differ from the bound ones: inserting, removing or swapping a card then
     * needs no taps. Runs only while this screen is in front, and once per set
     * of cards, so a failure waits for the user instead of retrying in a loop.
     */
    private fun autoSyncSimsIfChanged(snapshot: SimRegistry.SimRegistrySnapshot) {
        if (controlBusy || CredentialStore.load(this) == null || !SimAutoSync.needsSync(snapshot)) return
        val key = "${snapshot.ownerGatewayId}|${SimAutoSync.configurationKey(snapshot)}"
        if (key == lastAutoSimSyncKey) return
        lastAutoSimSyncKey = key
        appendLog("检测到 SIM 卡变化，正在自动同步")
        proposeSimBindings(automatic = true)
    }

    // ── Records page ─────────────────────────────────────

    private fun setCallFilter(filter: String) {
        callFilter = filter
        renderTraffic()
    }

    /** Recent calls and messages, newest first. Drawn again only when something in it changed. */
    private fun renderTraffic() {
        val all = try { CallLogStore.getEntries(this) } catch (_: Exception) { emptyList() }
        val entries = when (callFilter) {
            "in" -> all.filter { it.type != CallLogStore.TYPE_SMS && it.direction == "IN" }
            "out" -> all.filter { it.type != CallLogStore.TYPE_SMS && it.direction != "IN" }
            "sms" -> all.filter { it.type == CallLogStore.TYPE_SMS }
            else -> all
        }.sortedByDescending { it.timestamp }.take(MAX_TRAFFIC_ROWS)
        // The day is part of it: "今天" becomes "昨天" at midnight.
        val next = Triple(callFilter, SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()), entries)
        val shown = renderedTraffic
        if (next == shown) return
        renderedTraffic = next
        trafficList.removeAllViews()
        if (entries.isEmpty()) {
            trafficList.addView(GatewayUi.tile(this, GatewayUi.Position.SINGLE, when (callFilter) {
                "in" -> "暂无来电"
                "out" -> "暂无去电"
                "sms" -> "暂无短信"
                else -> "暂无通话或短信"
            }, icon = if (callFilter == "sms") R.drawable.ic_ui_sms else R.drawable.nav_phone))
        }
        entries.groupBy { dayGroup(it.timestamp) }.forEach { (day, group) ->
            trafficList.addView(GatewayUi.groupHeader(this, day))
            group.forEachIndexed { index, entry -> trafficList.addView(trafficTile(entry, GatewayUi.position(index, group.size))) }
        }
        when {
            shown == null -> Unit
            shown.first != callFilter -> Motion.enter(trafficList, Motion.Enter.FADE)
            // Something has just come in on top.
            entries.isNotEmpty() && entries.first().timestamp > (shown.third.firstOrNull()?.timestamp ?: 0L) ->
                trafficList.getChildAt(1)?.let { Motion.rise(it, 16f) }
        }
    }

    private fun trafficTile(entry: CallLogEntry, position: GatewayUi.Position): View {
        val incoming = entry.direction == "IN"
        val sms = entry.type == CallLogStore.TYPE_SMS
        val missed = !sms && incoming && entry.durationSec <= 0
        val failed = sms && !incoming && entry.status == "failed"
        val title = entry.number.ifEmpty { if (sms) "短信 · 正文已清除" else "未知号码" }
        val summary = when {
            sms -> (if (failed) "发送失败 · " else if (incoming) "" else "发出 · ") +
                entry.text.replace('\n', ' ').trim().ifEmpty { "同步到服务器后已清除" }
            entry.durationSec > 0 -> (if (incoming) "来电" else "去电") + " · " + formatElapsed(entry.durationSec)
            else -> if (incoming) "未接来电" else "去电 · 未接通"
        }
        val icon = when {
            sms -> R.drawable.ic_ui_sms
            missed -> R.drawable.ic_call_missed
            incoming -> R.drawable.ic_call_received
            else -> R.drawable.ic_call_made
        }
        val time = GatewayUi.subtitle(this, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(entry.timestamp)))
        return GatewayUi.tile(this, position, title, summary = summary, icon = icon, trailing = time,
            onClick = if (sms) ({ showSmsDetails(entry) }) else null).apply {
            val texts = getChildAt(1) as LinearLayout
            (texts.getChildAt(1) as TextView).apply {
                maxLines = 2
                if (missed || failed) setTextColor(color(androidx.appcompat.R.attr.colorError))
            }
        }
    }

    private fun dayGroup(timestamp: Long): String {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US)
        val date = Date(timestamp)
        val today = day.format(Date())
        val yesterday = day.format(Date(System.currentTimeMillis() - 24 * 3600 * 1000L))
        return when (day.format(date)) {
            today -> "今天"
            yesterday -> "昨天"
            else -> SimpleDateFormat(if (day.format(date).take(4) == today.take(4)) "M 月 d 日" else "yyyy 年 M 月 d 日", Locale.CHINA).format(date)
        }
    }

    /**
     * Everything known about one message, on tapping its row.
     *
     * Read from the call-log entry rather than [SmsOutbox]: the outbox is
     * pruned as soon as a message is finally reported, so for exactly the
     * messages that succeeded it holds nothing.  The outbox is still consulted
     * for one that is mid-flight, and for rows written before the log carried
     * these fields.
     */
    private fun showSmsDetails(entry: CallLogEntry) {
        val outgoing = entry.direction != "IN"
        val live = entry.smsId.takeIf { it.isNotEmpty() }?.let { runCatching { SmsOutbox.get(this, it) }.getOrNull() }
        val parts = maxOf(entry.parts, live?.parts ?: 0)
        val status = entry.status.ifEmpty {
            when {
                live == null -> ""
                live.deliveredOk > 0 -> "delivered"
                live.sentOk > 0 -> "sent"
                live.dispatched -> "pending"
                else -> "queued"
            }
        }
        val error = entry.error.ifEmpty { live?.lastError.orEmpty() }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(entry.timestamp))
        val details = DetailList(this)
        details.passage(entry.text.ifEmpty { "（正文已清除）" })
        details.row(if (outgoing) "收件人" else "发件人", entry.number)
        details.row("时间", stamp)
        // Delivery status is the outbound half of the story; an inbound
        // message has already arrived by definition.
        if (outgoing) {
            details.row("状态", smsStatusName(status))
            if (error.isNotEmpty()) details.row("错误", error)
        }
        details.row("长度", "${entry.text.length} 字" + if (parts > 1) "，分 $parts 条发送" else "")
        details.row("编码", entry.encoding)
        details.row("短信中心", entry.smsc)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (outgoing) "发出的短信" else "收到的短信")
            .setView(ScrollView(this).apply { addView(details) })
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("SMS detail", details.plainText))
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun smsStatusName(status: String): String = when (status) {
        "" -> ""
        "delivered" -> "已送达"
        "sent" -> "已发出"
        "pending" -> "正在发送"
        "queued" -> "排队中"
        "failed" -> "发送失败"
        else -> "结果未知"
    }

    /**
     * Empty the records list — calls and messages together, since both are
     * rows in the same log.  Confirmed first: it is not recoverable, and the
     * log is the only record the gateway keeps of what it has handled.
     */
    private fun confirmClearRecents() {
        val count = try { CallLogStore.getEntries(this).size } catch (_: Exception) { 0 }
        if (count == 0) {
            Toast.makeText(this, "没有可清除的记录", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("清除最近记录？")
            .setMessage("将从列表移除全部 $count 条通话和短信记录，无法撤销。")
            .setPositiveButton("清除") { _, _ ->
                // Off the UI thread: clearing rewrites the stored blob, and
                // the list is rebuilt from disk straight afterwards.
                Thread {
                    try { CallLogStore.clear(this) } catch (_: Exception) {}
                    runOnUiThread {
                        renderTraffic()
                        Toast.makeText(this, "已清除最近记录", Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ── Settings page ────────────────────────────────────

    /** Bring every settings row up to date in place; input fields are left alone. */
    private fun refreshSettings(status: BackgroundStatus? = readBackgroundStatus()) {
        renderPairing()
        renderVoiceSettings()
        renderSmsSettings()
        renderBackgroundSettings(status)
        relayTile.summary(com.callagent.rtcmedia.RelaySettingsActivity.summary(this))
    }

    private fun renderPairing() {
        val session = CredentialStore.load(this)
        val slot = if (session == null) settingsFormSlot else serverFormSlot
        if (pairingForm.parent !== slot) {
            (pairingForm.parent as? ViewGroup)?.removeView(pairingForm)
            slot.addView(pairingForm)
        }
        pairedGroup.visibility = if (session == null) View.GONE else View.VISIBLE
        settingsFormSlot.visibility = if (session == null) View.VISIBLE else View.GONE
        if (session == null) {
            // Losing the pairing while the form was folding away must not take it off this page.
            Motion.place(pairingForm, true)
            serverEntry.summary("其他节点与 TURN 中继")
            return
        }
        val host = runCatching { java.net.URI(session.controlBaseUrl).host }.getOrNull() ?: session.controlBaseUrl
        val paused = !GatewayBackgroundRuntime.allowedRecovery(this)
        serverEntry.summary(if (paused) "$host · 同步已暂停" else host, alert = paused)
        pairedTile.title(session.controlBaseUrl)
        pairedTile.summary("网关 ${session.gatewayId.take(8)}… · ${if (paused) "同步已暂停，请启用后台运行" else "同步已启用"}", alert = paused)
        repairTile.title(if (pairingFormOpen) "收起重新配对" else "重新配对")
        Motion.reveal(pairingForm, pairingFormOpen)
    }

    private fun renderVoiceSettings() {
        voiceTile.opens(!voiceRunning)
        voiceTile.title(if (voiceRunning) "语音已启动" else "设备诊断并启动语音")
        voiceTile.summary(when {
            callControlReady -> "主手机可以经服务器接打电话。"
            voiceRunning -> "正在连接通话控制。若长时间未就绪，请查看运行日志。"
            else -> "需要 root/Magisk 和可用的通话音频。只收发短信可以跳过。"
        })
        voiceEntry.summary(when {
            callControlReady -> "已就绪"
            voiceRunning -> "正在连接"
            else -> "未启动"
        })
    }

    private fun renderSmsSettings() {
        val status = runCatching { SmsProviderRecovery.status(this) }.getOrNull()
        val configured = status?.configured == true
        recoveryTile.opens(!configured)
        recoveryTile.title(if (configured) "短信补收已启用" else "启用短信补收")
        recoveryTile.summary(when {
            status == null -> "暂时无法读取"
            status.state == SmsProviderRecovery.State.NOT_PAIRED -> "请先配对服务器"
            !status.configured -> "需要读取短信的权限，不需要 root"
            status.state == SmsProviderRecovery.State.PERMISSION_REQUIRED -> "需要允许读取短信。正常收发不受影响。"
            else -> "补入 ${status.importedRows} 条 · 核对过 ${status.matchedBroadcasts} 条"
        })
        smsEntry.summary(when {
            !configured -> "未启用"
            status?.state == SmsProviderRecovery.State.PERMISSION_REQUIRED -> "需要短信权限"
            else -> "已启用"
        }, alert = configured && status?.state == SmsProviderRecovery.State.PERMISSION_REQUIRED)
        scanTile.summary(when {
            recoveryBusy.get() -> "正在补收…"
            configured -> "读取系统收件箱中的新短信并上报"
            else -> "启用短信补收后可用"
        })
        scanTile.view.isEnabled = configured && !recoveryBusy.get()
        scanTile.view.alpha = if (scanTile.view.isEnabled) 1f else 0.5f
    }

    private fun renderBackgroundSettings(status: BackgroundStatus?) {
        backgroundSwitch.isChecked = status?.enabled == true
        val notifications = status?.notificationsEnabled == true
        val battery = status?.batteryExempt == true
        notificationTile.summary(if (notifications) "已允许" else "未允许，通知栏里看不到运行状态", alert = !notifications)
        batteryTile.summary(if (battery) "已豁免" else "未豁免，熄屏后系统可能暂停同步", alert = !battery)
        val problem = when {
            status == null -> "暂时无法读取"
            !status.enabled -> "后台运行已关闭"
            !battery -> "未豁免电池优化"
            !notifications -> "通知未允许"
            else -> null
        }
        backgroundEntry.summary(problem ?: "正常", alert = problem != null && CredentialStore.load(this) != null)
    }

    private fun setBackgroundEnabled(enabled: Boolean) {
        val changed = runCatching { GatewayBackgroundRuntime.setEnabled(this, enabled) }.getOrDefault(false)
        if (!changed) Toast.makeText(this, "后台运行设置未能保存", Toast.LENGTH_LONG).show()
        refreshBackgroundStatus()
        refreshSettings()
    }

    private fun openNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) GatewayBackgroundRuntime.requestNotificationPermission(this)
        else GatewayBackgroundRuntime.openNotificationSettings(this)
    }

    /** Call audio settings apply to a running voice runtime from its next call. */
    private fun applyCallAudioSettings() {
        if (!GatewayService.voiceRuntimeActive) return
        startService(Intent(this, GatewayService::class.java).apply { action = GatewayService.ACTION_APPLY_CONFIG })
    }

    private fun localizedBackgroundConnection(label: String): String = when (label.trim().lowercase(Locale.ROOT)) {
        "stopped in android task manager" -> "已被 Android 任务管理器停止"
        "stopped" -> "已停止"
        "not paired" -> "尚未配对"
        "starting" -> "正在启动"
        "paused" -> "已暂停"
        "retrying" -> "正在重试"
        "wss connected · https polling" -> "实时连接正常"
        "wss connecting · https polling" -> "正在建立实时连接"
        "https reauth pending" -> "正在重新登录"
        "https polling · wss retrying" -> "定时同步中，实时连接重试中"
        "https polling · wss connecting" -> "定时同步中，正在建立实时连接"
        "https polling · wake auth pending" -> "定时同步中，实时连接等待重新登录"
        "call control connecting · https polling" -> "定时同步中，正在连接通话控制"
        "unknown" -> "未知"
        else -> label.ifBlank { "未知" }
    }

    private fun localizedBackgroundIssue(issue: String): String = when {
        issue.startsWith("Android stopped the gateway from Task Manager", ignoreCase = true) ->
            "Android 任务管理器停止了网关。请在设置中重新启用后台运行后恢复。"
        issue.startsWith("Pair this device with the control server", ignoreCase = true) ->
            "尚未配对控制服务器。请先在“设置”中完成设备配对。"
        GatewayHealth.START_REFUSALS.any { issue.startsWith(it, ignoreCase = true) } ->
            "Android 暂未允许启动后台服务。请返回此应用后重试。"
        issue.startsWith("Pair this device again", ignoreCase = true) ->
            "配对会话已失效，请在设置中重新配对控制服务器。"
        issue.startsWith("Wake channel could not be opened", ignoreCase = true) ->
            "实时连接暂不可用，网关会继续定时同步。"
        issue.startsWith("Control sync failed", ignoreCase = true) ->
            "控制服务器同步暂时失败，网关会自动重试。"
        issue.startsWith("Android could not grant a temporary voice CPU lease", ignoreCase = true) ->
            "Android 未能授予临时通话处理权限，屏幕关闭时通话可能受系统限制。"
        else -> issue
    }

    // ── Pairing ──────────────────────────────────────────

    private fun autoStartGateway() {
        if (!GatewayBackgroundRuntime.allowedRecovery(this)) {
            appendLog("Auto-start paused after a system stop; enable background running again in settings")
            return
        }
        if (CredentialStore.load(this) != null && GatewayService.startControl(this)) {
            appendLog("Auto-starting paired HTTPS control gateway; voice waits for explicit diagnostics")
        }
    }

    private fun restoreControlUiState() {
        val session = CredentialStore.load(this)
        val prefs = getSharedPreferences("gateway", MODE_PRIVATE)
        if (session != null) {
            controlUrl.setText(session.controlBaseUrl)
            controlStatus.text = "$PAIRED_STATUS_PREFIX ${session.gatewayId.take(8)}… · ${backgroundSyncLabel()}"
        } else {
            prefs.getString("control_base_url", "").orEmpty().takeIf { it.isNotEmpty() }?.let { controlUrl.setText(it) }
            controlStatus.text = UNPAIRED_STATUS
        }
        controlDeviceName.setText(prefs.getString("control_device_name", Build.MODEL ?: "SIM 网关"))
        refreshSettings()
    }

    private fun setControlBusy(busy: Boolean, pairingStatus: String? = null, simMessage: String? = null) {
        controlBusy = busy
        controlPairButton.isEnabled = !busy
        simProposeTile.isEnabled = !busy
        simProposeTile.alpha = if (busy) 0.5f else 1f
        simConfirm.isEnabled = !busy
        pendingMappingProposal?.let { renderSimProposal(it, simProposalSubscriptions) }
        if (pairingStatus != null) controlStatus.text = pairingStatus
        if (simMessage != null) {
            simStatus.text = simMessage
            simStatus.visibility = View.VISIBLE
        }
        if (!busy) refreshSimSummary()
    }

    private fun backgroundSyncLabel(): String = if (GatewayBackgroundRuntime.allowedRecovery(this)) {
        "HTTPS 同步已启用"
    } else {
        "HTTPS 同步已暂停 · 请在设置中启用后台运行"
    }

    /**
     * A join link lists join codes for several server nodes; both phones scan
     * the same one. Unpaired, the first entry is the primary pairing (SIMs are then
     * confirmed as usual) and the rest become other nodes; paired, every
     * entry is added as another node.
     */
    private fun handleJoinLink(source: Intent?) {
        val link = source?.dataString
        if (!JoinLink.isJoinLink(link)) return
        // One-time secrets: never keep them in the intent for a recreate.
        source?.data = null
        val entries = JoinLink.parse(link!!)
        if (entries == null) {
            Toast.makeText(this, "这个加入链接无效或已过时，请在服务器上重新生成。", Toast.LENGTH_LONG).show()
            return
        }
        val paired = CredentialStore.load(this) != null
        val hosts = entries.joinToString("\n") { "• ${it.serverUrl}" }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (paired) "添加 ${entries.size} 个节点？" else "加入 ${entries.size} 个服务器？")
            .setMessage(if (paired) hosts else "先与第一个服务器配对（随后确认 SIM），其余作为其他节点：\n$hosts")
            .setNegativeButton("取消", null)
            .setPositiveButton("加入") { _, _ ->
                if (paired) {
                    meshNodesSection.addAll(entries)
                } else {
                    controlUrl.setText(entries.first().serverUrl)
                    controlPairingCode.setText(entries.first().pairingCode)
                    pairControlGateway { meshNodesSection.addAll(entries.drop(1)) }
                }
            }
            .show()
    }

    private fun pairControlGateway(onPaired: (() -> Unit)? = null) {
        val base = controlUrl.text.toString().trim()
        val code = controlPairingCode.text.toString().trim()
        val deviceName = controlDeviceName.text.toString().trim().ifEmpty { Build.MODEL ?: "SIM 网关" }
        if (base.isEmpty() || code.isEmpty()) {
            Toast.makeText(this, "请填写服务器地址（http:// 或 https://）和一次性配对码", Toast.LENGTH_LONG).show()
            return
        }
        val normalizedBase = base.trimEnd('/')
        setControlBusy(true, "正在配对…")
        Thread({
            try {
                val result = ControlApiClient(this, normalizedBase).pair(code, deviceName)
                val saved = getSharedPreferences("gateway", MODE_PRIVATE).edit()
                    .putString("control_base_url", normalizedBase)
                    .putString("control_device_name", deviceName)
                    .commit()
                if (!saved) throw IllegalStateException("无法保存服务器设置")
                runOnUiThread {
                    controlPairingCode.text?.clear()
                    val syncEnabled = GatewayBackgroundRuntime.allowedRecovery(this)
                    val syncStarted = syncEnabled && GatewayService.startControl(this)
                    if (syncStarted) startService(Intent(this, GatewayService::class.java).apply {
                        action = GatewayService.ACTION_APPLY_CONFIG
                    })
                    pairingFormOpen = false
                    setControlBusy(false, "$PAIRED_STATUS_PREFIX ${result.gatewayId.take(8)}… · ${backgroundSyncLabel()}")
                    val message = when {
                        syncStarted -> "已配对，正在同步本机 SIM。"
                        !syncEnabled -> "已配对，后台同步仍暂停。请在设置中启用后台运行。"
                        else -> "已配对，但后台服务未能启动。请查看后台状态后重试。"
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    appendLog(when {
                        syncStarted -> "网关已配对，后台同步已启用"
                        !syncEnabled -> "网关已配对；后台同步仍暂停，请在设置中启用"
                        else -> "网关已配对，但后台服务未能启动"
                    })
                    refreshBackgroundStatus()
                    refreshSettings()
                    switchTab("sims")
                    onPaired?.invoke()
                }
            } catch (e: Exception) {
                val detail = (e as? ControlApiException)?.code ?: "PAIRING_FAILED"
                runOnUiThread {
                    setControlBusy(false, "配对失败：$detail")
                    Toast.makeText(this, "配对失败：$detail", Toast.LENGTH_LONG).show()
                }
            }
        }, "gateway-pair").start()
    }

    // ── SIM binding ──────────────────────────────────────

    private fun proposeSimBindings(automatic: Boolean = false) {
        val session = CredentialStore.load(this)
        if (session == null) {
            Toast.makeText(this, "请先配对网关", Toast.LENGTH_LONG).show()
            return
        }
        if (controlBusy) return
        var operationId = UUID.randomUUID().toString()
        val controlBase = session.controlBaseUrl
        setControlBusy(true, simMessage = "正在读取本机 SIM…")
        Thread({
            try {
                // Subscription reads stay off the UI thread; SMS never queries the voice broker.
                val snapshot = SimRegistry.snapshot(this)
                val subscriptions = snapshot.subscriptions
                if (subscriptions.isEmpty()) {
                    throw ControlApiException("SIM_UNAVAILABLE", "本机没有已启用的 SIM")
                }
                val confirmedIds = snapshot.mappings
                    .filter { it.identityState != SimRegistry.IdentityState.UNVERIFIED }
                    .associate { it.subscriptionId to it.simId }
                fun rows(reuseReturningCards: Boolean) = JSONArray().apply {
                    subscriptions.sortedBy { it.slotIndex }.forEach { sub ->
                        val row = JSONObject().put("slot_index", sub.slotIndex)
                            .put("label", sub.displayName.ifBlank { "SIM ${sub.slotIndex + 1}" })
                            .put("carrier_name", sub.carrierName)
                            .put("phone_number", JSONObject.NULL)
                        // A card that comes back keeps its old id, so its messages
                        // stay in the same conversations; a new card gets a new id.
                        val reuse = if (reuseReturningCards) sub.knownSimId else confirmedIds[sub.subscriptionId]
                        if (reuse != null) row.put("existing_sim_id", reuse).put("same_sim_verified", true)
                        put(row)
                    }
                }
                val api = ControlApiClient(this, controlBase)
                val proposal = try {
                    api.proposeSimBindings(operationId, rows(reuseReturningCards = true))
                } catch (e: ControlApiException) {
                    // The server may no longer hold an old id (another server, or
                    // its rows were cleared): fall back to fresh ids for those.
                    val returning = subscriptions.any { it.knownSimId != null && it.knownSimId != confirmedIds[it.subscriptionId] }
                    if (!returning || e.code !in setOf("SIM_MAPPING_CHANGED", "INVALID_SIM_MAPPINGS")) throw e
                    appendLog("服务器不再保留这张卡的旧 SIM 身份，改为分配新身份")
                    api.proposeSimBindings(UUID.randomUUID().toString().also { operationId = it }, rows(reuseReturningCards = false))
                }
                val encoded = JSONObject().put("mapping_revision", proposal.mappingRevision)
                    .put("mappings", JSONArray().apply {
                        proposal.mappings.forEach { m ->
                            put(JSONObject().put("sim_id", m.simId).put("slot_index", m.slotIndex)
                                .put("state", m.state).put("mapping_revision", m.mappingRevision))
                        }
                    }).put("selected", JSONObject()).toString()
                GatewayDatabase.get(this).saveSimProposal(operationId, encoded)
                runOnUiThread {
                    pendingMappingProposal = proposal
                    simProposalSubscriptions = subscriptions
                    selectedSimBindings.clear()
                    // Each row came from one card in this phone; when every row has
                    // exactly that one card in its slot, confirm it in the same step.
                    val matched = SimAutoSync.autoSelections(proposal.mappings, subscriptions)
                    if (matched != null) {
                        selectedSimBindings.putAll(matched)
                        persistSimProposalSelections(proposal)
                        confirmSimBindings()
                    } else {
                        renderSimProposal(proposal, subscriptions)
                        setControlBusy(false, simMessage = "服务器已分配 SIM 身份。请为每一行选择对应卡槽的本机 SIM，然后确认。")
                    }
                }
            } catch (e: Exception) {
                val detail = (e as? ControlApiException)?.code ?: "SIM_PROPOSAL_FAILED"
                runOnUiThread {
                    setControlBusy(false, simMessage = "SIM 同步失败：$detail")
                    if (automatic) appendLog("SIM 自动同步失败：$detail；可在“设置 → SIM 卡”里重试")
                }
            }
        }, "gateway-sim-propose").start()
    }

    private fun restorePendingSimProposal() {
        val session = CredentialStore.load(this) ?: return
        Thread({ restorePendingSimProposalInBackground(session) }, "gateway-sim-restore").start()
    }

    private fun restorePendingSimProposalInBackground(expectedSession: CredentialStore.Session) {
        val snapshot = runCatching { SimRegistry.snapshot(this) }.getOrNull() ?: return
        val saved = runCatching { GatewayDatabase.get(this).pendingSimProposal(snapshot.mappingRevision) }.getOrNull() ?: return
        try {
            val json = JSONObject(saved.second)
            val revision = json.getLong("mapping_revision")
            val mappingsJson = json.getJSONArray("mappings")
            val mappings = (0 until mappingsJson.length()).map { i ->
                val m = mappingsJson.getJSONObject(i)
                ServerMapping(m.getString("sim_id"), m.getInt("slot_index"), m.getString("state"), m.getLong("mapping_revision"))
            }
            val proposal = MappingProposal(saved.first, revision, mappings)
            val selected = json.optJSONObject("selected") ?: JSONObject()
            val restoredSelections = mutableMapOf<String, SimRegistry.SimSubscription>()
            selected.keys().forEach { simId ->
                val subId = selected.optInt(simId, Int.MIN_VALUE)
                snapshot.subscriptions.firstOrNull { it.subscriptionId == subId }?.let { restoredSelections[simId] = it }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || controlBusy || pendingMappingProposal != null) return@runOnUiThread
                val currentSession = CredentialStore.load(this) ?: return@runOnUiThread
                if (currentSession.gatewayId != expectedSession.gatewayId ||
                    currentSession.controlBaseUrl != expectedSession.controlBaseUrl) return@runOnUiThread
                pendingMappingProposal = proposal
                simProposalSubscriptions = snapshot.subscriptions
                selectedSimBindings.clear()
                selectedSimBindings.putAll(restoredSelections)
                renderSimProposal(proposal, snapshot.subscriptions)
                refreshOverview()
            }
        } catch (_: Exception) {
            GatewayDatabase.get(this).clearSimProposal(saved.first)
        }
    }

    private fun persistSimProposalSelections(proposal: MappingProposal) {
        val mappings = JSONArray().apply {
            proposal.mappings.forEach { m ->
                put(JSONObject().put("sim_id", m.simId).put("slot_index", m.slotIndex)
                    .put("state", m.state).put("mapping_revision", m.mappingRevision))
            }
        }
        val selected = JSONObject().apply { selectedSimBindings.forEach { (simId, sub) -> put(simId, sub.subscriptionId) } }
        GatewayDatabase.get(this).saveSimProposal(proposal.operationId,
            JSONObject().put("mapping_revision", proposal.mappingRevision)
                .put("mappings", mappings).put("selected", selected).toString())
    }

    private fun renderSimProposal(proposal: MappingProposal, subscriptions: List<SimRegistry.SimSubscription>) {
        simBindings.removeAllViews()
        simConfirm.visibility = View.VISIBLE
        val used = selectedSimBindings.values.map { it.subscriptionId }.toMutableSet()
        proposal.mappings.forEachIndexed { index, mapping ->
            val position = GatewayUi.position(index, proposal.mappings.size)
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(8))
                background = GatewayUi.tileBackground(this@MainActivity, position)
                layoutParams = GatewayUi.tileParams(this@MainActivity, position)
            }
            tile.addView(GatewayUi.title(this, "服务器 SIM ${mapping.slotIndex + 1}"))
            tile.addView(GatewayUi.subtitle(this, "${mapping.simId} · ${mapping.state}", lines = 2))
            val group = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.VERTICAL }
            val options = subscriptions.filter { it.slotIndex == mapping.slotIndex }.sortedBy { it.slotIndex }
            if (options.isEmpty()) {
                tile.addView(GatewayUi.subtitle(this, "卡槽 ${mapping.slotIndex + 1} 没有已启用的本机 SIM",
                    colorAttr = androidx.appcompat.R.attr.colorError))
            }
            options.forEach { sub ->
                val chosen = selectedSimBindings[mapping.simId]?.subscriptionId == sub.subscriptionId
                val radio = MaterialRadioButton(this).apply {
                    id = View.generateViewId()
                    minimumHeight = dp(48)
                    text = buildString {
                        append("本机 SIM ${sub.slotIndex + 1}")
                        if (sub.carrierName.isNotBlank()) append(" · ${sub.carrierName}")
                        if (sub.displayName.isNotBlank() && sub.displayName != sub.carrierName) append(" · ${sub.displayName}")
                        if (!sub.phoneNumber.isNullOrBlank()) append(" · ${sub.phoneNumber}")
                    }
                    isEnabled = !controlBusy && (sub.subscriptionId !in used || chosen)
                }
                group.addView(radio)
                if (chosen) radio.isChecked = true
                radio.setOnClickListener {
                    selectedSimBindings[mapping.simId] = sub
                    persistSimProposalSelections(proposal)
                    renderSimProposal(proposal, subscriptions)
                }
            }
            tile.addView(group)
            simBindings.addView(tile)
        }
        val selected = proposal.mappings.mapNotNull { mapping ->
            selectedSimBindings[mapping.simId]?.takeIf { it.slotIndex == mapping.slotIndex }
        }
        simConfirm.isEnabled = !controlBusy && proposal.mappings.isNotEmpty() &&
            selected.size == proposal.mappings.size && selected.map { it.subscriptionId }.distinct().size == selected.size
    }

    private fun confirmSimBindings() {
        val proposal = pendingMappingProposal ?: return
        val chosenBySimId = linkedMapOf<String, SimRegistry.SimSubscription>()
        proposal.mappings.forEach { mapping ->
            val selected = selectedSimBindings[mapping.simId]
            if (selected == null || selected.slotIndex != mapping.slotIndex) {
                Toast.makeText(this, "请为每一行选择对应卡槽的本机 SIM", Toast.LENGTH_LONG).show()
                return
            }
            chosenBySimId[mapping.simId] = selected
        }
        if (chosenBySimId.values.map { it.subscriptionId }.distinct().size != chosenBySimId.size) {
            Toast.makeText(this, "每一行必须选择不同的本机 SIM", Toast.LENGTH_LONG).show()
            return
        }
        val controlBase = CredentialStore.load(this)?.controlBaseUrl ?: run {
            Toast.makeText(this, "请先配对网关", Toast.LENGTH_LONG).show()
            return
        }
        val confirmations = JSONArray()
        proposal.mappings.forEach { mapping ->
            confirmations.put(JSONObject().put("sim_id", mapping.simId).put("confirmed", true).put("slot_index", mapping.slotIndex))
        }
        setControlBusy(true, simMessage = "正在向服务器确认 SIM 绑定…")
        Thread({
            try {
                val initialSnapshot = SimRegistry.snapshot(this)
                if (chosenBySimId.values.any { chosen ->
                        initialSnapshot.subscriptions.none {
                            it.subscriptionId == chosen.subscriptionId && it.slotIndex == chosen.slotIndex
                        }
                    }) {
                    throw ControlApiException("SIM_SUBSCRIPTION_CHANGED", "SIM subscriptions changed. Refresh and select again.")
                }
                val results = ControlApiClient(this, controlBase).confirmSimBindings(proposal.operationId, confirmations)
                val proposedById = proposal.mappings.associateBy { it.simId }
                if (results.size != proposal.mappings.size ||
                    results.map { it.simId }.toSet() != proposedById.keys ||
                    results.any { it.mappingRevision != proposal.mappingRevision || proposedById[it.simId]?.slotIndex != it.slotIndex }) {
                    throw ControlApiException("MAPPING_REVISION_MISMATCH", "服务器映射版本不一致")
                }
                if (results.any { it.state != "active" }) {
                    throw ControlApiException("MAPPING_NOT_ACTIVE", "服务器未激活全部 SIM 映射")
                }
                val byId = results.associateBy { it.simId }
                val currentSnapshot = SimRegistry.snapshot(this)
                if (currentSnapshot.localRevisionBarrier != initialSnapshot.localRevisionBarrier) {
                    throw ControlApiException("SIM_SUBSCRIPTION_CHANGED", "SIM 身份在确认过程中发生变化，请重新核对")
                }
                val local = proposal.mappings.map { serverMapping ->
                    if (byId[serverMapping.simId]?.state != "active") {
                        throw ControlApiException("MAPPING_NOT_ACTIVE", "服务器未激活所选 SIM")
                    }
                    val sub = chosenBySimId[serverMapping.simId]
                        ?: throw ControlApiException("LOCAL_CONFIRMATION_MISSING", "服务器激活了未选择的本地 SIM")
                    if (sub.slotIndex != serverMapping.slotIndex || currentSnapshot.subscriptions.none {
                            it.subscriptionId == sub.subscriptionId && it.slotIndex == serverMapping.slotIndex
                        }) {
                        throw ControlApiException("SIM_SUBSCRIPTION_CHANGED", "SIM 插槽或订阅已变化，请重新核对")
                    }
                    SimRegistry.SimBindingConfirmation(serverMapping.simId, sub.subscriptionId)
                }
                SimRegistry.confirmMappings(this, local, proposal.mappingRevision)
                GatewayDatabase.get(this).clearSimProposal(proposal.operationId)
                runOnUiThread {
                    pendingMappingProposal = null
                    simProposalSubscriptions = emptyList()
                    selectedSimBindings.clear()
                    simBindings.removeAllViews()
                    simConfirm.visibility = View.GONE
                    val syncEnabled = GatewayBackgroundRuntime.allowedRecovery(this)
                    val syncStarted = syncEnabled && GatewayService.startControl(this)
                    val status = when {
                        syncStarted -> "SIM 映射已确认；HTTPS 同步可使用已激活的 SIM。"
                        !syncEnabled -> "SIM 映射已确认；后台同步已暂停，请在设置中启用后台运行。"
                        else -> "SIM 映射已确认；后台服务未能启动，请查看后台状态后重试。"
                    }
                    setControlBusy(false, simMessage = status)
                    refreshBackgroundStatus()
                }
            } catch (e: Exception) {
                // Name the cause, never just "failed": the local SIM check and the network fail differently.
                val detail = when (e) {
                    is ControlApiException -> e.code
                    is SimRegistry.SimMappingException -> "${e.code.name}（${e.message}）"
                    else -> "SIM_CONFIRM_FAILED（${e.javaClass.simpleName}）"
                }
                runOnUiThread {
                    setControlBusy(false, simMessage = "SIM 确认失败：$detail")
                    appendLog("SIM 确认失败：$detail")
                }
            }
        }, "gateway-sim-confirm").start()
    }

    // ── SMS recovery and backup ──────────────────────────

    private fun smsBackupTile(position: GatewayUi.Position, viewId: Int): View =
        GatewayUi.tile(this, position, "短信备份与归档",
            summary = "导出加密备份，或导入别处的短信归档",
            icon = R.drawable.ic_ui_archive, trailing = GatewayUi.chevron(this),
            onClick = { startActivity(Intent(this, com.callagent.gateway.backup.GatewaySmsBackupActivity::class.java)) }
        ).apply {
            id = viewId
            contentDescription = "短信备份与归档"
        }

    private fun offerSmsRecovery() {
        clearPendingSmsRecovery()
        val session = CredentialStore.load(this)
        if (session == null) {
            Toast.makeText(this, "请先配对中转服务器", Toast.LENGTH_LONG).show(); return
        }
        pendingRecoveryGatewayId = session.gatewayId
        pendingRecoveryControlBaseUrl = session.controlBaseUrl
        MaterialAlertDialogBuilder(this).setTitle("短信补收范围")
            .setMessage("补收需要读取系统短信权限，无需 root。默认只保护启用之后的短信；导入现有收件箱会将其中所有短信上传给当前配对的账户。")
            .setPositiveButton("只保护今后的短信") { _, _ ->
                pendingRecoveryMode = SmsProviderRecovery.HistoryMode.SINCE_ENABLE
                requestRecoveryPermissionOrConfigure()
            }.setNeutralButton("预览现有收件箱") { _, _ ->
                pendingRecoveryMode = SmsProviderRecovery.HistoryMode.FULL_CURRENT_INBOX
                requestRecoveryPermissionOrConfigure()
            }.setNegativeButton("取消") { _, _ -> clearPendingSmsRecovery() }
            .setOnCancelListener { clearPendingSmsRecovery() }
            .show()
    }

    private fun requestRecoveryPermissionOrConfigure() {
        val expectedGatewayId = pendingRecoveryGatewayId ?: return
        val expectedControlBaseUrl = pendingRecoveryControlBaseUrl ?: return
        val currentSession = CredentialStore.load(this)
        if (currentSession?.gatewayId != expectedGatewayId || currentSession.controlBaseUrl != expectedControlBaseUrl) {
            clearPendingSmsRecovery()
            Toast.makeText(this, "配对账户已变化，请重新选择补收范围", Toast.LENGTH_LONG).show(); return
        }
        if (SmsProviderRecovery.permissionState(this) != SmsProviderRecovery.PermissionState.AVAILABLE) {
            recoveryPermissionRequestInFlight = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_SMS), REQ_SMS_RECOVERY)
            return
        }
        val mode = pendingRecoveryMode ?: return
        if (mode == SmsProviderRecovery.HistoryMode.FULL_CURRENT_INBOX) {
            Thread({
                val preview = SmsProviderRecovery.preview(this, mode)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (preview.state != SmsProviderRecovery.State.READY) {
                        clearPendingSmsRecovery()
                        Toast.makeText(this, "无法读取系统收件箱，请检查权限", Toast.LENGTH_LONG).show(); return@runOnUiThread
                    }
                    MaterialAlertDialogBuilder(this).setTitle("确认导入现有短信")
                        .setMessage("预览首页有 ${preview.firstPageRows} 条${if (preview.moreRows) "，还有更多" else ""}。继续会分批上传当前系统收件箱，包含过去的私人短信。")
                        .setPositiveButton("导入到当前账户") { _, _ ->
                            clearPendingSmsRecovery()
                            configureSmsRecovery(mode, expectedGatewayId, expectedControlBaseUrl)
                        }
                        .setNegativeButton("取消") { _, _ -> clearPendingSmsRecovery() }
                        .setOnCancelListener { clearPendingSmsRecovery() }
                        .show()
                }
            }, "sms-recovery-preview").start()
        } else {
            clearPendingSmsRecovery()
            configureSmsRecovery(mode, expectedGatewayId, expectedControlBaseUrl)
        }
    }

    private fun configureSmsRecovery(mode: SmsProviderRecovery.HistoryMode, expectedGatewayId: String, expectedControlBaseUrl: String?) {
        Thread({
            val result = SmsProviderRecovery.configure(this, mode, expectedGatewayId = expectedGatewayId,
                expectedControlBaseUrl = expectedControlBaseUrl)
            runOnUiThread {
                renderSmsSettings()
                if (result.configured) scanSmsRecovery()
                else {
                    appendLog("WARN: SMS recovery not enabled: ${result.state}${result.detail?.let { " ($it)" }.orEmpty()}")
                    Toast.makeText(this, smsRecoveryFailureText(result), Toast.LENGTH_LONG).show()
                }
            }
        }, "sms-recovery-configure").start()
    }

    private fun smsRecoveryFailureText(result: SmsProviderRecovery.Status): String = when (result.state) {
        SmsProviderRecovery.State.NOT_PAIRED -> "短信补收未启用：请先配对中转服务器"
        SmsProviderRecovery.State.PERMISSION_REQUIRED ->
            "短信补收未启用：系统拒绝读取短信。请在应用信息里允许“短信”权限；部分系统还需在权限管理中允许“读取短信”"
        SmsProviderRecovery.State.STALE_SCOPE ->
            "短信补收未启用：本机保存的配对与网关数据不一致。请重启网关服务后再试，仍不行请重新配对"
        SmsProviderRecovery.State.PROVIDER_UNAVAILABLE ->
            "短信补收未启用：无法读取系统短信库（${result.detail ?: "未知错误"}），详情见运行日志"
        else -> "短信补收未启用（${result.state}），详情见运行日志"
    }

    private fun scanSmsRecovery() {
        if (!recoveryBusy.compareAndSet(false, true)) return
        renderSmsSettings()
        Thread({
            try {
                // Bounded work per UI attempt; later service rounds resume the checkpoint.
                for (page in 0 until 4) {
                    val result = SmsProviderRecovery.scan(this)
                    if (result.state != SmsProviderRecovery.State.MORE_PAGES) break
                }
                if (GatewayBackgroundRuntime.allowedRecovery(this)) GatewayService.startControl(this)
            } finally {
                recoveryBusy.set(false)
                runOnUiThread { if (!isDestroyed) renderSmsSettings() }
            }
        }, "sms-recovery-scan").start()
    }

    // ── Voice diagnostics ────────────────────────────────

    private fun openGatewayDiagnostics() {
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
        }
        content.addView(body("检查这台手机的权限、录音能力和系统环境，不会拨打电话。通过后再确认一次，才会启动语音。", selectable = false))
        content.addView(results)
        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.configuration.screenHeightDp.coerceAtMost(760) * 0.55f * resources.displayMetrics.density).toInt())
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("语音本机诊断")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .setPositiveButton("运行诊断", null)
            .create()
        dialog.setOnShowListener {
            val action = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            var checkComplete = false
            var readyToStart = false
            var checking = false
            action.setOnClickListener {
                if (checking) return@setOnClickListener
                if (checkComplete && readyToStart) {
                    if (GsmCallManager.activeCall != null || bridgeState in CALL_STATES) {
                        Toast.makeText(this, "通话进行中，结束后再启动语音", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    if (startGateway()) {
                        dialog.dismiss()
                        refreshBackgroundStatus()
                    }
                    return@setOnClickListener
                }
                val telecom = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                if (telecom.defaultDialerPackage != packageName) {
                    requestDefaultDialerRole()
                    Toast.makeText(this, "语音需要默认电话角色；设置后再次运行诊断", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                // READ_CALL_LOG is restricted for ordinary installations until
                // the phone role is held; request that role before voice permissions.
                if (requestVoicePermissions()) {
                    Toast.makeText(this, "授权后再次点击运行诊断；短信模式无需这些语音权限", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                results.removeAllViews()
                checking = true
                checkComplete = false
                readyToStart = false
                action.isEnabled = false
                action.text = "正在检查…"
                runGatewayChecks(results) { ready ->
                    if (!dialog.isShowing) return@runGatewayChecks
                    checking = false
                    checkComplete = true
                    readyToStart = ready
                    action.isEnabled = true
                    action.text = if (ready) "确认启动语音" else "重新运行诊断"
                }
            }
        }
        dialog.show()
    }

    private fun runGatewayChecks(container: LinearLayout, onDone: (Boolean) -> Unit) {
        val greenColor = color(androidx.appcompat.R.attr.colorPrimary)
        val redColor = color(androidx.appcompat.R.attr.colorError)
        val grayColor = color(MaterialR.attr.colorOnSurfaceVariant)

        fun addSectionHeader(title: String) {
            container.addView(MaterialTextView(this).apply {
                text = title
                setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleSmall)
                setTextColor(greenColor)
                setPadding(0, dp(10), 0, dp(2))
            })
        }

        fun addResultRow(label: String, passed: Boolean, detail: String = "") {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            row.addView(MaterialTextView(this).apply {
                text = if (passed) "✓" else "✗"
                textSize = 14f
                setTextColor(if (passed) greenColor else redColor)
            }, LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(MaterialTextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(if (passed) greenColor else redColor)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (detail.isNotEmpty()) {
                row.addView(MaterialTextView(this).apply {
                    text = detail
                    textSize = 11f
                    setTextColor(grayColor)
                })
            }
            container.addView(row)
        }

        Thread {
            data class CheckResult(val label: String, val passed: Boolean, val detail: String = "")
            fun granted(permission: String) =
                ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
            val hasRecordAudio = granted(Manifest.permission.RECORD_AUDIO)
            val hasCaptureOutput = granted("android.permission.CAPTURE_AUDIO_OUTPUT")
            val results = listOf(
                CheckResult("录音权限", hasRecordAudio),
                CheckResult("系统通话音频采集", hasCaptureOutput, if (hasCaptureOutput) "" else "需要 Magisk 模块"),
                CheckResult("接听电话权限", granted(Manifest.permission.ANSWER_PHONE_CALLS)),
                CheckResult("拨打电话权限", granted(Manifest.permission.CALL_PHONE)),
                CheckResult("电话状态读取权限", granted(Manifest.permission.READ_PHONE_STATE)),
            )
            val telecomMgr = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val isDefaultDialer = packageName == telecomMgr.defaultDialerPackage

            data class SourceTest(val source: Int, val name: String, val rate: Int)
            val sources = listOf(
                SourceTest(MediaRecorder.AudioSource.VOICE_DOWNLINK, "VOICE_DOWNLINK", 8000),
                SourceTest(MediaRecorder.AudioSource.VOICE_UPLINK, "VOICE_UPLINK", 8000),
                SourceTest(MediaRecorder.AudioSource.VOICE_CALL, "VOICE_CALL", 8000),
                SourceTest(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION", 8000),
                SourceTest(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", 8000),
                SourceTest(MediaRecorder.AudioSource.MIC, "MIC", 8000)
            )
            val sourceResults = sources.map { src ->
                var ok = false
                var detail = ""
                try {
                    val minBuf = AudioRecord.getMinBufferSize(src.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    if (minBuf > 0) {
                        @SuppressLint("MissingPermission")
                        val rec = AudioRecord(src.source, src.rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, minBuf.coerceAtLeast(4096))
                        if (rec.state == AudioRecord.STATE_INITIALIZED) {
                            try {
                                rec.startRecording()
                                val buf = ByteArray(320)
                                val read = rec.read(buf, 0, buf.size)
                                ok = read > 0
                                if (!ok) detail = "read=$read"
                                rec.stop()
                            } catch (e: Exception) {
                                detail = e.message?.take(30) ?: "启动失败"
                            }
                        } else {
                            detail = "初始化失败"
                        }
                        rec.release()
                    } else {
                        detail = "缓冲区无效"
                    }
                } catch (e: Exception) {
                    detail = e.message?.take(30) ?: "error"
                }
                CheckResult(src.name, ok, detail)
            }
            val aecAvail = AcousticEchoCanceler.isAvailable()
            val nsAvail = NoiseSuppressor.isAvailable()

            val propResults = listOf(
                "voice.record.conc.disabled" to "同时录音",
                "voice.playback.conc.disabled" to "同时播放",
                "voice.voip.conc.disabled" to "同时网络通话"
            ).map { (prop, label) ->
                val value = try {
                    @Suppress("PrivateApi")
                    val cls = Class.forName("android.os.SystemProperties")
                    cls.getMethod("get", String::class.java, String::class.java).invoke(null, prop, "") as String
                } catch (_: Exception) { "" }
                CheckResult(label, value == "false", value.ifEmpty { "未设置" })
            }

            val hasRoot = try {
                // Modern Magisk doesn't place su at fixed paths — try executing it.
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                val exitCode = proc.waitFor()
                proc.destroy()
                exitCode == 0
            } catch (_: Exception) {
                try {
                    java.io.File("/system/bin/su").exists() || java.io.File("/system/xbin/su").exists() ||
                        java.io.File("/sbin/su").exists()
                } catch (_: Exception) { false }
            }

            val hasUsableSource = sourceResults.any { it.passed }
            val hasDownlink = sourceResults.firstOrNull { it.label == "VOICE_DOWNLINK" }?.passed == true

            runOnUiThread {
                addSectionHeader("权限")
                results.forEach { addResultRow(it.label, it.passed, it.detail) }
                addResultRow("默认拨号器", isDefaultDialer, if (isDefaultDialer) "" else "接管通话需要")
                addSectionHeader("音频采集源（仅本机短时探测）")
                sourceResults.forEach { addResultRow(it.label, it.passed, it.detail) }
                addSectionHeader("音频处理")
                addResultRow("回声消除", aecAvail)
                addResultRow("降噪", nsAvail)
                addSectionHeader("系统属性")
                propResults.forEach { addResultRow(it.label, it.passed, it.detail) }
                addSectionHeader("系统环境")
                addResultRow("Magisk root", hasRoot, if (hasRoot) "" else "需要 Magisk")

                val gatewayReady = hasRecordAudio && isDefaultDialer && hasUsableSource && hasCaptureOutput
                container.addView(MaterialTextView(this).apply {
                    text = if (gatewayReady) {
                        val src = if (hasDownlink) "VOICE_DOWNLINK" else sourceResults.firstOrNull { it.passed }?.label ?: "?"
                        "✓ 本机检查通过（采集源：$src），可启动语音服务；尚未验证完整通话链路"
                    } else {
                        val missing = mutableListOf<String>()
                        if (!hasRecordAudio) missing.add("录音权限")
                        if (!hasCaptureOutput) missing.add("系统通话音频采集权限")
                        if (!isDefaultDialer) missing.add("默认拨号器角色")
                        if (!hasUsableSource) missing.add("可用音频采集源")
                        "✗ 暂不能启动语音服务：缺少 ${missing.joinToString("、")}"
                    }
                    setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleSmall)
                    setTextColor(if (gatewayReady) greenColor else redColor)
                    setPadding(0, dp(12), 0, dp(4))
                })
                onDone(gatewayReady)
            }
        }.start()
    }

    private fun startGateway(): Boolean {
        if (CredentialStore.load(this) == null) {
            Toast.makeText(this, "请先配对中转服务器", Toast.LENGTH_LONG).show()
            openPairing()
            return false
        }
        // The service checks the server's call control capability off the
        // main thread before it starts call control.
        val started = GatewayService.start(this)
        if (started) {
            voiceRunning = true
            appendLog("User confirmed voice start after device diagnostics")
            Toast.makeText(this, "正在启动语音服务", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Android 未能启动语音服务，请查看后台状态和运行日志", Toast.LENGTH_LONG).show()
        }
        return started
    }

    // ── Logs ─────────────────────────────────────────────

    private fun appendLog(msg: String) {
        appendLogRaw("${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  $msg")
    }

    /** Append a line that already carries its own timestamp. */
    private fun appendLogRaw(line: String) {
        runOnUiThread {
            // Follow the newest line, unless the user is reading older ones.
            val atEnd = !svLog.canScrollVertically(1)
            tvLog.append("$line\n")
            if (currentTab == "logs" && atEnd) svLog.post { svLog.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun clearLog() {
        tvLog.text = ""
        GatewayService.clearLogBuffer()
        Toast.makeText(this, "日志已清除", Toast.LENGTH_SHORT).show()
    }

    private fun copyLog() {
        val logText = tvLog.text.toString()
        if (logText.isEmpty()) {
            Toast.makeText(this, "日志为空", Toast.LENGTH_SHORT).show()
            return
        }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("homura log", logText))
        Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
    }

    // ── Permissions ──────────────────────────────────────

    private fun requestSmsPermissions() {
        requestMissingPermissions(listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS
        ), REQ_SMS_PERMS)
    }

    /** Called only from the visible, explicitly selected voice diagnostic. */
    private fun requestVoicePermissions(): Boolean {
        return requestMissingPermissions(GatewayBackgroundRuntime.VOICE_PERMISSIONS, REQ_VOICE_PERMS)
    }

    private fun requestMissingPermissions(permissions: List<String>, requestCode: Int): Boolean {
        val needed = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) return false
        ActivityCompat.requestPermissions(this, needed.toTypedArray(), requestCode)
        return true
    }

    private fun requestDefaultDialerRole() {
        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        if (packageName == tm.defaultDialerPackage) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(Context.ROLE_SERVICE) as RoleManager
            if (rm.isRoleAvailable(RoleManager.ROLE_DIALER) && !rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
                @Suppress("DEPRECATION")
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQ_DEFAULT_DIALER)
            }
        } else {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
                putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            }, REQ_DEFAULT_DIALER)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DEFAULT_DIALER) {
            appendLog(if (resultCode == RESULT_OK) "Set as default phone app"
                else "WARN: Not set as default phone app — GSM call handling disabled")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == GatewayBackgroundRuntime.NOTIFICATION_PERMISSION_REQUEST_CODE) {
            refreshBackgroundStatus()
        } else if (requestCode == REQ_SMS_RECOVERY) {
            recoveryPermissionRequestInFlight = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestRecoveryPermissionOrConfigure()
            else {
                clearPendingSmsRecovery()
                renderSmsSettings()
            }
        } else if (requestCode == REQ_SMS_PERMS || requestCode == REQ_VOICE_PERMS) {
            val denied = permissions.zip(grantResults.toTypedArray())
                .filter { it.second != PackageManager.PERMISSION_GRANTED }
                .map { it.first.substringAfterLast('.') }
            permissionNotice = if (denied.isNotEmpty()) {
                appendLog("WARN: Denied permissions: ${denied.joinToString()}")
                val affected = denied.mapNotNull { permission ->
                    when (permission) {
                        "SEND_SMS" -> "发送短信"
                        "RECEIVE_SMS" -> "接收短信"
                        "RECORD_AUDIO" -> "通话音频"
                        "READ_PHONE_STATE" -> "SIM 与通话状态读取"
                        "CALL_PHONE" -> "外拨电话"
                        "ANSWER_PHONE_CALLS" -> "接听电话"
                        "READ_CALL_LOG" -> "通话记录"
                        "READ_PHONE_NUMBERS" -> "读取本机号码"
                        "POST_NOTIFICATIONS" -> "后台运行通知"
                        else -> null
                    }
                }
                "已拒绝：${affected.joinToString("、")}。相关功能会受限；可到系统设置的应用权限中更改。"
            } else null
            refreshSimSummary()
            refreshBackgroundStatus()
        }
    }

    // ── View helpers ─────────────────────────────────────

    private fun switchTile(position: GatewayUi.Position, title: String, summary: String, icon: Int,
                           switch: MaterialSwitch, onToggle: () -> Unit): View =
        GatewayUi.tile(this, position, title, summary = summary, icon = icon, trailing = switch, onClick = onToggle).apply {
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Switch::class.java.name
                    info.isCheckable = true
                    info.isChecked = switch.isChecked
                }
            }
        }

    private fun title(text: String): TextView = MaterialTextView(this).apply {
        this.text = text
        setTextAppearance(MaterialR.style.TextAppearance_Material3_HeadlineLarge)
        setTextColor(color(MaterialR.attr.colorOnSurface))
        setPadding(dp(4), dp(20), dp(8), dp(12))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    /** Body text; [selectable] must be false inside clickable rows, where selection would swallow the tap. */
    private fun body(text: String, selectable: Boolean = true): TextView = MaterialTextView(this).apply {
        this.text = text
        setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
        setTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
        setPadding(dp(4), dp(4), dp(4), dp(8))
        setTextIsSelectable(selectable)
    }

    /** A short explanation below a group. */
    private fun note(text: String): TextView = body(text).apply {
        setTextAppearance(MaterialR.style.TextAppearance_Material3_BodySmall)
        setTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
        setPadding(dp(16), dp(8), dp(16), dp(4))
    }

    private fun inputField(hint: String, inputTypeValue: Int): TextInputLayout = TextInputLayout(this).apply {
        this.hint = hint
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        setBoxCornerRadii(dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
        layoutParams = fullWidthParams(top = 4, bottom = 8)
        addView(TextInputEditText(this@MainActivity).apply {
            inputType = inputTypeValue
            textSize = 16f
            minHeight = dp(56)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun button(text: String): MaterialButton = MaterialButton(this).apply {
        this.text = text
        isAllCaps = false
        minHeight = dp(48)
        cornerRadius = dp(24)
        layoutParams = fullWidthParams(top = 6, bottom = 6)
    }

    private fun fullWidthParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun stepText(step: Int) = if (step > 0) "+$step" else step.toString()

    private fun formatElapsed(elapsed: Long): String = if (elapsed >= 3600) {
        String.format(Locale.US, "%d:%02d:%02d", elapsed / 3600, (elapsed % 3600) / 60, elapsed % 60)
    } else {
        String.format(Locale.US, "%02d:%02d", elapsed / 60, elapsed % 60)
    }

    private fun color(attr: Int): Int = GatewayUi.color(this, attr)

    private fun dp(value: Int): Int = GatewayUi.dp(this, value)

    companion object {
        /** The set of cards last synced by itself; kept for the process so a failed sync is not retried on every resume. */
        @Volatile
        private var lastAutoSimSyncKey: String? = null
        private const val SIM_CHANGE_SETTLE_MILLIS = 1_500L
        private const val PAIRED_STATUS_PREFIX = "已配对网关"
        private const val UNPAIRED_STATUS = "未配对"
        private val CALL_STATES = setOf("GSM_RINGING", "GSM_DIALING", "BRIDGED", "TEARING_DOWN")
        private const val MAX_TRAFFIC_ROWS = 50
        /** Lines of text stay readable on a wide window. */
        private const val MAX_CONTENT_DP = 640
        private val TABS = setOf("home", "traffic", "config")
        /** Pages below the settings home, each with its own scroll view. */
        private val SETTINGS_PAGES = setOf("server", "sims", "voice", "sms", "background")
        /** Where the pairing form can stand. */
        private val FORM_TABS = setOf("config", "server")
        private const val STATE_CURRENT_TAB = "ui.current_tab"
        private const val STATE_LOGS_RETURN_TAB = "ui.logs_return_tab"
        private const val STATE_CALL_FILTER = "ui.call_filter"
        private const val STATE_CONTROL_URL = "ui.control_url"
        private const val STATE_CONTROL_DEVICE_NAME = "ui.control_device_name"
        private const val STATE_PAIRING_FORM_OPEN = "ui.pairing_form_open"
        private const val STATE_CFG_SCROLL_Y = "ui.cfg_scroll_y"
        private const val STATE_PAGE_SCROLL_Y = "ui.page_scroll_y"
        private const val STATE_CONFIG_FOCUSED_FIELD_ID = "ui.config_focused_field_id"
        private const val STATE_CONFIG_SELECTION_START = "ui.config_selection_start"
        private const val STATE_CONFIG_SELECTION_END = "ui.config_selection_end"
        private const val STATE_CONFIG_IME_VISIBLE = "ui.config_ime_visible"
        private const val STATE_RECOVERY_MODE = "ui.recovery_mode"
        private const val STATE_RECOVERY_GATEWAY_ID = "ui.recovery_gateway_id"
        private const val STATE_RECOVERY_CONTROL_BASE_URL = "ui.recovery_control_base_url"
        private const val STATE_RECOVERY_PERMISSION_IN_FLIGHT = "ui.recovery_permission_in_flight"
        private const val REQ_SMS_PERMS = 100
        private const val REQ_DEFAULT_DIALER = 101
        private const val REQ_VOICE_PERMS = 102
        private const val REQ_SMS_RECOVERY = 103
        private val CONFIG_RESTORABLE_FOCUS_FIELD_IDS = setOf(R.id.etControlUrl, R.id.etControlDeviceName)
    }
}
