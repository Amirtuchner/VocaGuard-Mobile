package io.vocaguard

import android.appwidget.AppWidgetManager
import io.vocaguard.R
import androidx.compose.ui.res.stringResource
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.adaptive.navigationsuite.ExperimentalMaterial3AdaptiveNavigationSuiteApi
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import io.vocaguard.billing.BillingManager
import io.vocaguard.billing.SubscriptionStatus
import io.vocaguard.data.CommunityScamSyncWorker
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.FamilyGuardSettings
import io.vocaguard.service.PhoneMonitorService
import io.vocaguard.ui.CrashReporter
import io.vocaguard.ui.HistoryTab
import io.vocaguard.ui.HomeTab
import io.vocaguard.ui.OnboardingScreen
import io.vocaguard.ui.ForwardingCheckDialogs
import io.vocaguard.ui.PaywallScreen
import io.vocaguard.ui.SettingsViewModel
import io.vocaguard.ui.UninstallDialog
import io.vocaguard.ui.PermissionsManager
import io.vocaguard.ui.SeniorHomeScreen
import io.vocaguard.ui.SettingsTab
import io.vocaguard.ui.theme.VocaGuardTheme
import io.vocaguard.service.VocaGuardFcmService
import io.vocaguard.service.VocaGuardSipManager
import io.vocaguard.widget.VocaGuardWidget

class MainActivity : ComponentActivity() {
    companion object {
        /** True while VocaGuard's main screen is on screen. Onboarding waits on this
         *  before dialing the forwarding code: Android silently drops activity starts
         *  (ACTION_CALL included) made while the app is in the background. */
        val isInForeground = kotlinx.coroutines.flow.MutableStateFlow(false)
        /** Open on the History tab (missed-call notification). */
        const val EXTRA_OPEN_HISTORY = "open_history"
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onPause() {
        super.onPause()
        isInForeground.value = false
    }


    private lateinit var permissionsManager: PermissionsManager

    // Reactive tab index — hoisted so onNewIntent can drive it from outside setContent.
    private val selectedTab = mutableStateOf(0)

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* result reflected via checkAllPermissions() on next recomposition */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        CrashReporter.init(this)

        permissionsManager = PermissionsManager(this)

        // No persistent foreground service here anymore: the call-protection service is
        // now a shortService (capped at ~3 min), started on demand when an incoming-call
        // FCM push arrives — not kept running while the app is merely open.

        BillingManager.getInstance(this)   // initialise early so status is ready by first frame
        CommunityScamSyncWorker.schedule(this)
        VocaGuardFcmService.refreshToken()
        applyIntentTab(intent)

        setContent {
            val detectionSettings = remember { DetectionSettings.getInstance(this) }
            val familySettings   = remember { FamilyGuardSettings.getInstance(this) }

            // Senior mode is reactive so toggling it in Settings rebuilds the theme immediately.
            val seniorMode = remember { mutableStateOf(familySettings.seniorModeEnabled) }

            // Theme preference is read reactively via the SettingsViewModel so a toggle in
            // Settings takes effect immediately without restarting the activity.
            val themePreference = remember { mutableStateOf(detectionSettings.themePreference) }
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themePreference.value) {
                DetectionSettings.THEME_DARK  -> true
                DetectionSettings.THEME_LIGHT -> false
                else -> systemDark
            }

            VocaGuardTheme(darkTheme = darkTheme, seniorMode = seniorMode.value) {
              // Right-to-left for the translated RTL languages (Hebrew, Arabic).
              val rtl = LocaleHelper.uiLanguage(detectionSettings.locale) in setOf("iw", "ar")
              CompositionLocalProvider(LocalLayoutDirection provides
                    if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
              // One Surface under every screen: text without an explicit colour follows the
              // theme (onBackground) in light AND dark mode. Without it, screens that aren't
              // inside a Scaffold (setup, paywall offer) drew black text on dark navy (2026-12-17).
              Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                var onboardingDone by remember { mutableStateOf(detectionSettings.onboardingComplete) }
                val billing = BillingManager.getInstance(this@MainActivity)
                val billingStatus by billing.status.collectAsState()
                val snackbarHostState = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()

                LaunchedEffect(Unit) {
                    billing.billingError.collect { msg ->
                        scope.launch { snackbarHostState.showSnackbar(msg) }
                    }
                }

                when {
                    !onboardingDone -> OnboardingScreen(
                        permissionsManager = permissionsManager,
                        seniorMode = seniorMode.value,
                        onSeniorModeChange = {
                            familySettings.seniorModeEnabled = it
                            seniorMode.value = it
                        },
                        onFinish = {
                            detectionSettings.onboardingComplete = true
                            detectionSettings.installTimestamp = System.currentTimeMillis()
                            TenjinEvents.send(this@MainActivity, TenjinEvents.ONBOARDING_COMPLETE)
                            onboardingDone = true
                        }
                    )
                    billingStatus == SubscriptionStatus.Expired -> Scaffold(
                        snackbarHost = { SnackbarHost(snackbarHostState) { data ->
                            Snackbar(snackbarData = data)
                        }}
                    ) { _ ->
                        val priceLine by billing.priceLine.collectAsState()
                        // "Not now": the same forwarding-off → delete → uninstall flow as
                        // Settings, which this screen otherwise blocks.
                        val leaveVm: SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
                        val leaveStatus by leaveVm.deleteDataStatus.collectAsState()
                        val leaveBusy by leaveVm.accountBusy.collectAsState()
                        var showLeave by remember { mutableStateOf(false) }
                        PaywallScreen(
                            onSubscribeClick = { billing.startSubscriptionFlow(this@MainActivity) },
                            onRestoreClick   = { billing.restore(this@MainActivity) },
                            priceLine        = priceLine,
                            onRedeemCode     = { code -> billing.redeemReviewerCode(code) },
                            onLeaveClick     = { showLeave = true },
                            leaveStatus      = leaveStatus,
                            leaveBusy        = leaveBusy,
                        )
                        if (showLeave) UninstallDialog(leaveVm, onDismiss = { showLeave = false },
                                                       leavingFromPaywall = true)
                        ForwardingCheckDialogs(leaveVm)
                    }
                    subscribeOfferDays.value != null && billingStatus != SubscriptionStatus.Expired -> {
                        val priceLine by billing.priceLine.collectAsState()
                        // Subscribed from the offer → back to the app.
                        LaunchedEffect(Unit) {
                            billing.purchased.collect { subscribeOfferDays.value = null }
                        }
                        PaywallScreen(
                            onSubscribeClick = { billing.startSubscriptionFlow(this@MainActivity) },
                            onRestoreClick   = { billing.restore(this@MainActivity) },
                            priceLine        = priceLine,
                            onRedeemCode     = { code -> billing.redeemReviewerCode(code) },
                            onLeaveClick     = { subscribeOfferDays.value = null },
                            leaveLabel       = stringResource(R.string.paywall_not_now),
                            trialDaysLeft    = subscribeOfferDays.value,
                        )
                    }
                    else -> MainScreen(
                        permissionsManager  = permissionsManager,
                        selectedTab         = selectedTab,
                        seniorMode          = seniorMode,
                        themePreference     = themePreference
                    )
                }
              } // Surface
              } // CompositionLocalProvider
            }
        }
    }

    private var forwardingDialog: android.app.AlertDialog? = null

    /** The server moved this user to a new protection number and the silent re-forward
     *  failed ([io.vocaguard.service.DidSyncWorker]). Until the handset forwards to the
     *  new number, calls aren't protected — ask for one tap to dial the code. */
    private fun maybePromptForwardingUpdate() {
        if (forwardingDialog?.isShowing == true) return
        if (!io.vocaguard.service.DidSyncWorker.isForwardingUpdatePending(this)) return
        val code = io.vocaguard.service.ServerDetectionManager.getActivationCode(this)
        if (code.isEmpty()) { io.vocaguard.service.DidSyncWorker.clearForwardingUpdatePending(this); return }
        forwardingDialog = android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.fwd_update_title))
            .setMessage(getString(R.string.fwd_update_body))
            .setCancelable(false)
            .setPositiveButton(getString(R.string.fwd_update_button)) { _, _ ->
                val tel = android.net.Uri.fromParts("tel", code, null)
                try {
                    startActivity(Intent(Intent.ACTION_CALL, tel))
                } catch (e: SecurityException) {
                    startActivity(Intent(Intent.ACTION_DIAL, tel))
                }
                io.vocaguard.service.DidSyncWorker.clearForwardingUpdatePending(this)
            }
            .setNegativeButton(getString(R.string.common_later), null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyIntentTab(intent)
    }

    /**
     * Routes the intent to the correct tab.
     * - Scam-alert notification extra → History tab (index 1)
     */
    private fun applyIntentTab(intent: Intent?) {
        if (intent?.getStringExtra("scam_type") != null ||
            intent?.getBooleanExtra(EXTRA_OPEN_HISTORY, false) == true) {
            selectedTab.value = 1  // History tab
        }
        // "3 days left in your trial" notification → the subscription offer.
        val days = intent?.getIntExtra(io.vocaguard.service.TrialEndLeave.EXTRA_SUBSCRIBE_OFFER, -1) ?: -1
        if (days > 0) subscribeOfferDays.value = days
    }

    /** Days left, while the "subscribe before your trial ends" offer is open. */
    private val subscribeOfferDays = mutableStateOf<Int?>(null)

    override fun onResume() {
        super.onResume()
        isInForeground.value = true
        // Back in the app: the "tap to finish setup" notification has done its job.
        VocaGuardFcmService.cancelSetupNotification(this)
        BillingManager.getInstance(this).refresh()
        // During setup the permissions step asks, with an explanation first. Popping
        // the system dialogs over the Terms screen on first launch, unexplained, was
        // the first thing a new user saw (2026-12-07 setup review).
        val missing = PermissionsManager.REQUIRED_PERMISSIONS.filter { perm ->
            checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (missing.isNotEmpty() && DetectionSettings.getInstance(this).onboardingComplete) {
            requestPermissionsLauncher.launch(missing)
        }

        VocaGuardSipManager.ensureRegistered()
        maybePromptForwardingUpdate()

        val manager = AppWidgetManager.getInstance(this)
        val ids = manager.getAppWidgetIds(ComponentName(this, VocaGuardWidget::class.java))
        ids.forEach { id -> VocaGuardWidget.updateWidget(this, manager, id) }
    }
}

// ── Main composable ─────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3AdaptiveNavigationSuiteApi::class)
@Composable
fun MainScreen(
    permissionsManager: PermissionsManager,
    selectedTab: MutableState<Int>,
    seniorMode: MutableState<Boolean>,
    themePreference: MutableState<String>,
) {
    var selectedTabValue by selectedTab
    val context = LocalContext.current

    // ── Senior Mode: TTS voice guidance when switching tabs ──────────────────
    val tts = remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        var instance: TextToSpeech? = null
        instance = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) tts.value = instance
        }
        onDispose {
            instance?.stop()
            instance?.shutdown()
            tts.value = null
        }
    }
    val tabLabels = listOf(
        stringResource(R.string.nav_home),
        stringResource(R.string.nav_call_history),
        stringResource(R.string.nav_settings),
    )
    LaunchedEffect(selectedTabValue) {
        if (seniorMode.value) {
            val label = tabLabels.getOrElse(selectedTabValue) { "" }
            if (label.isNotEmpty()) {
                tts.value?.speak(label, TextToSpeech.QUEUE_FLUSH, null, null)
            }
        }
    }

    // NavigationSuiteScaffold auto-switches between NavigationBar (phones),
    // NavigationRail (medium tablets), and NavigationDrawer (large tablets).
    NavigationSuiteScaffold(
        navigationSuiteItems = {
            item(
                selected = selectedTabValue == 0,
                onClick  = { selectedTabValue = 0 },
                icon     = { Icon(Icons.Default.Home, contentDescription = stringResource(R.string.nav_home)) },
                label    = { Text(stringResource(R.string.nav_home)) }
            )
            item(
                selected = selectedTabValue == 1,
                onClick  = { selectedTabValue = 1 },
                icon     = { Icon(Icons.Default.History, contentDescription = stringResource(R.string.nav_history)) },
                label    = { Text(stringResource(R.string.nav_history)) }
            )
            item(
                selected = selectedTabValue == 2,
                onClick  = { selectedTabValue = 2 },
                icon     = { Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.nav_settings)) },
                label    = { Text(stringResource(R.string.nav_settings)) }
            )
        }
    ) {
        when (selectedTabValue) {
            0 -> HomeTab(permissionsManager)
            1 -> HistoryTab()
            2 -> SettingsTab(
                permissionsManager  = permissionsManager,
                onSeniorModeChanged = { seniorMode.value = it },
                onThemeChanged      = { themePreference.value = it }
            )
        }
    }
}
