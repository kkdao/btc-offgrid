package com.github.jvsena42.mandacaru.presentation.ui.screens.main

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.domain.floresta.FlorestaDaemon
import com.github.jvsena42.mandacaru.presentation.service.FlorestaService
import com.github.jvsena42.mandacaru.presentation.service.PaymentWatchService
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalHint
import com.github.jvsena42.mandacaru.presentation.ui.components.isOpenTab
import com.github.jvsena42.mandacaru.presentation.ui.screens.blockchain.ScreenBlockchain
import com.github.jvsena42.mandacaru.presentation.ui.screens.logs.ScreenDeveloperLogs
import com.github.jvsena42.mandacaru.presentation.ui.screens.node.ScreenNode
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ScreenRadio
import com.github.jvsena42.mandacaru.presentation.ui.screens.settings.ScreenSettings
import com.github.jvsena42.mandacaru.presentation.ui.screens.settings.tor.TorSettingsViewModel
import com.github.jvsena42.mandacaru.presentation.ui.screens.splash.SplashScreen
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.ScreenTransaction
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import com.github.jvsena42.mandacaru.presentation.utils.RestartRequests
import com.github.jvsena42.mandacaru.presentation.utils.rememberAdaptiveLayout
import com.github.jvsena42.mandacaru.presentation.utils.rememberNotificationPermissionState
import com.github.jvsena42.mandacaru.presentation.utils.restartApplication
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.compose.KoinAndroidContext
import org.koin.androidx.compose.koinViewModel

class MainActivity : ComponentActivity() {

    private var serviceStartRequested = false
    private val daemon: FlorestaDaemon by inject()
    private val offgridSettings: OffgridSettings by inject()
    private val restarts: RestartRequests by inject()
    private val paymentWatch: PaymentWatch by inject()

    /** The tab a notification asked for, until the main screen has shown it. */
    private val tabAsked = MutableStateFlow<Destinations?>(null)

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == FlorestaService.ACTION_EXIT_APP) {
                Log.d(TAG, "Exit broadcast received, finishing activity")
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        // Register exit broadcast receiver
        val filter = IntentFilter(FlorestaService.ACTION_EXIT_APP)
        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Deliberately not gated on POST_NOTIFICATIONS: the service is what syncs the
        // chain, and a dataSync foreground service starts fine without it — only its
        // notification is withheld. Gating here left the node dead for the whole session
        // whenever the user declined.
        // A "sender only" phone sends by radio and runs no node of its own.
        lifecycleScope.launch {
            if (!offgridSettings.isSenderOnly()) startServiceIfNeeded()
        }

        // Started with the app open: Android starts no such service from the background.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                paymentWatch.state.map { it.isBusy }.distinctUntilChanged().collect { isBusy ->
                    if (isBusy) PaymentWatchService.start(this@MainActivity)
                }
            }
        }

        lifecycleScope.launch {
            restarts.isAsked.first { it }
            stopNodeAndRestart()
        }

        val isColdStart = savedInstanceState == null
        // Not after a rotation: the same intent would pull the person back to that tab.
        if (isColdStart) tabAsked.value = Destinations.asked(intent?.getStringExtra(Destinations.EXTRA_OPEN_TAB))
        // The app is dark at every hour, so the system bars always carry light icons.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            MandacaruTheme {
                KoinAndroidContext {
                    MandacaruRoot(
                        showSplashOnStart = isColdStart,
                        restartApplication = { stopNodeAndRestart() },
                        nodeOff = offgridSettings.nodeOff,
                        tabAsked = tabAsked,
                    )
                }
            }
        }
    }

    /** The app was already open when a notification was tapped. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Destinations.asked(intent.getStringExtra(Destinations.EXTRA_OPEN_TAB))?.let { tabAsked.value = it }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(exitReceiver)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.e(TAG, "Error unregistering receiver", e)
        }
    }

    private fun startServiceIfNeeded() {
        if (!serviceStartRequested) {
            serviceStartRequested = true
            try {
                Log.d(TAG, "Starting FlorestaService")
                startForegroundService(Intent(this, FlorestaService::class.java))
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.e(TAG, "Error starting service", e)
            }
        }
    }

    /**
     * Restarting kills the process, so the node is stopped first: killed mid-write, its chain
     * database comes back corrupted and the next start has to reindex it.
     *
     * The stop runs outside this activity's scope, so a rotation or theme change while it is in
     * progress can't cancel the restart, and the request is remembered for the whole process.
     */
    private fun stopNodeAndRestart() {
        if (!restartRequested.compareAndSet(false, true)) return
        val appContext = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            restarts.restart(
                stopNode = {
                    runCatching { daemon.stopForExit() }
                        .onFailure { e -> Log.e(TAG, "Error stopping the node before restart", e) }
                },
                reopen = appContext::restartApplication,
            )
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private val restartRequested = AtomicBoolean(false)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MandacaruRoot(
    showSplashOnStart: Boolean,
    restartApplication: () -> Unit,
    nodeOff: StateFlow<Boolean?>,
    tabAsked: MutableStateFlow<Destinations?>,
    mainViewModel: MainViewModel = koinViewModel(),
) {
    val isNodeOff by nodeOff.collectAsState()
    val askedTab by tabAsked.collectAsState()
    var showSplash by remember { mutableStateOf(showSplashOnStart) }
    val isSettingsBadgeVisible by mainViewModel.isSettingsBadgeVisible.collectAsState()
    val needsDescriptor by mainViewModel.needsDescriptor.collectAsState()
    LaunchedEffect(Unit) {
        if (showSplash) {
            delay(SPLASH_DURATION_MS)
            showSplash = false
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics { testTagsAsResourceId = true }
    ) {
        NavDisplay(
            backStack = mainViewModel.backStack,
            onBack = { if (mainViewModel.backStack.size > 1) mainViewModel.navigateBack() },
            entryProvider = { route ->
                when (route) {
                    AppRoute.Home -> NavEntry(route) {
                        MainScreen(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background),
                            restartApplication = restartApplication,
                            isSettingsBadgeVisible = isSettingsBadgeVisible,
                            needsDescriptor = needsDescriptor,
                            isNodeOff = isNodeOff,
                            tabAsked = askedTab,
                            onTabShown = { tabAsked.value = null },
                            onOpenLogs = { mainViewModel.navigateTo(AppRoute.DeveloperLogs) },
                        )
                    }

                    AppRoute.DeveloperLogs -> NavEntry(route) {
                        ScreenDeveloperLogs(
                            onBack = { mainViewModel.navigateBack() },
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background),
                        )
                    }
                }
            },
        )
        AnimatedVisibility(
            visible = showSplash,
            enter = EnterTransition.None,
            exit = fadeOut(animationSpec = tween(durationMillis = SPLASH_FADE_OUT_MS)),
        ) {
            SplashScreen()
        }
    }
}

private const val SPLASH_DURATION_MS = 4000L
private const val SPLASH_FADE_OUT_MS = 350

@Composable
private fun EnableNotificationsSnackbar(
    needsSettings: Boolean,
    wasDenied: Boolean,
    onEnable: () -> Unit,
    onDismiss: () -> Unit,
) {
    Snackbar(
        modifier = Modifier.padding(horizontal = 12.dp),
        action = {
            TextButton(onClick = onEnable) {
                Text(
                    text = stringResource(
                        if (needsSettings) {
                            R.string.notification_permission_settings
                        } else {
                            R.string.notification_permission_enable
                        }
                    ),
                    color = MaterialTheme.colorScheme.inversePrimary,
                )
            }
        },
        dismissAction = {
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.dismiss),
                )
            }
        },
    ) {
        // The tag rides the message rather than the Snackbar root: the root emits no
        // semantics of its own, so a tag there never surfaces in `android layout`.
        Text(
            text = stringResource(
                if (wasDenied) {
                    R.string.notification_permission_denied_warning
                } else {
                    R.string.notification_permission_message
                }
            ),
            modifier = Modifier.testTag("snackbar_enable_notifications"),
        )
    }
}

@Composable
private fun NodeOffPage() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalColors.Screen)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        TerminalHint(stringResource(R.string.node_off_page), modifier = Modifier.testTag("node_off_page"))
    }
}

@Composable
private fun MainScreen(
    restartApplication: () -> Unit,
    modifier: Modifier = Modifier,
    isSettingsBadgeVisible: Boolean = false,
    needsDescriptor: Boolean = false,
    isNodeOff: Boolean? = false,
    tabAsked: Destinations? = null,
    onTabShown: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    torViewModel: TorSettingsViewModel = koinViewModel(),
) {
    // A phone that runs no node has nothing to show on Node and Blockchain, so it opens on
    // Transactions, the tab it is used for, and shows only the tabs it can use.
    val isSenderOnly = isNodeOff == true
    val pages = remember(isSenderOnly) {
        if (isSenderOnly) Destinations.entries - setOf(Destinations.NODE, Destinations.BLOCKCHAIN) else Destinations.entries
    }
    val pagerState = key(isSenderOnly) {
        rememberPagerState(
            initialPage = pages.indexOf(if (isSenderOnly) Destinations.TRANSACTION else Destinations.NODE),
            pageCount = { pages.size }
        )
    }
    // A notification asked for a tab. Waits until the phone's role is read, since that decides
    // which tabs there are, then shows it once. A tab this phone doesn't have is let go.
    val currentOnTabShown by rememberUpdatedState(onTabShown)
    var isSentListAsked by remember { mutableStateOf(false) }
    LaunchedEffect(tabAsked, isNodeOff) {
        if (tabAsked == null || isNodeOff == null) return@LaunchedEffect
        val index = pages.indexOf(tabAsked)
        if (index >= 0) pagerState.scrollToPage(index)
        // The sent notice is about the list at the foot of the Radio tab.
        if (index >= 0 && tabAsked == Destinations.RADIO) isSentListAsked = true
        currentOnTabShown()
    }
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Rendered as plain state rather than through showSnackbar: the host's suspending call
    // can only be retracted by cancelling its coroutine, so a permission granted while it
    // was displayed left the prompt stranded on screen.
    val notificationPermission = rememberNotificationPermissionState()
    var notificationPromptDismissed by rememberSaveable { mutableStateOf(false) }
    val showNotificationPrompt = !notificationPermission.isGranted && !notificationPromptDismissed
    // The root snackbars sit above the bottom bar, over the pages' last items.
    var snackbarAreaHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current

    val useRail = rememberAdaptiveLayout().useRail
    val onSelectDestination: (Int) -> Unit = { index ->
        coroutineScope.launch {
            pagerState.animateScrollToPage(index)
        }
    }

    var focusDescriptors by remember { mutableStateOf(false) }
    // The exit's shortcut on the Node tab: the Radio tab, scrolled to the list of what it sent.
    val onOpenSentList = {
        coroutineScope.launch {
            // Without the sideways glide, which would run against the scroll down to the list.
            pagerState.scrollToPage(pages.indexOf(Destinations.RADIO))
            isSentListAsked = true
        }
        Unit
    }
    val settingsIndex = pages.indexOf(Destinations.SETTINGS)
    val onAddDescriptor: () -> Unit = remember(settingsIndex) {
        {
            focusDescriptors = true
            onSelectDestination(settingsIndex)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            if (isNodeOff == true) {
                Text(
                    stringResource(R.string.node_off_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("node_off_banner"),
                )
            }
        },
        snackbarHost = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.onSizeChanged {
                    snackbarAreaHeight = with(density) { it.height.toDp() }
                },
            ) {
                AnimatedVisibility(
                    visible = showNotificationPrompt,
                    enter = fadeIn(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    EnableNotificationsSnackbar(
                        needsSettings = notificationPermission.needsSettings,
                        wasDenied = notificationPermission.wasDenied,
                        onEnable = { notificationPermission.request() },
                        onDismiss = { notificationPromptDismissed = true },
                    )
                }
                SnackbarHost(hostState = snackbarHostState)
            }
        },
        bottomBar = {
            if (!useRail) {
                AppNavigationBar(
                    pages = pages,
                    selectedIndex = pagerState.currentPage,
                    onSelect = onSelectDestination,
                    isSettingsBadgeVisible = isSettingsBadgeVisible,
                )
            }
        }
    ) { innerPadding ->
        val bottomBarPadding = innerPadding.calculateBottomPadding() + snackbarAreaHeight
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            if (useRail) {
                AppNavigationRail(
                    pages = pages,
                    selectedIndex = pagerState.currentPage,
                    onSelect = onSelectDestination,
                    isSettingsBadgeVisible = isSettingsBadgeVisible,
                )
            }
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1
            ) { page ->
                when (pages[page]) {
                    // Both prompts anchor to the bottom of their own Scaffold, so they
                    // would sit on top of each other; the descriptor one waits its turn.
                    // A phone that runs no node would only show node warnings on these two tabs,
                    // and neither page is built before the app knows which kind of phone this is.
                    Destinations.NODE -> when (isNodeOff) {
                        null -> Unit
                        true -> NodeOffPage()
                        false -> ScreenNode(
                            restartApplication = restartApplication,
                            bottomContentPadding = bottomBarPadding,
                            needsDescriptor = needsDescriptor && !showNotificationPrompt,
                            onAddDescriptor = onAddDescriptor,
                            onOpenSentList = onOpenSentList,
                        )
                    }
                    Destinations.BLOCKCHAIN -> when (isNodeOff) {
                        null -> Unit
                        true -> NodeOffPage()
                        false -> ScreenBlockchain(bottomContentPadding = bottomBarPadding)
                    }
                    Destinations.TRANSACTION -> ScreenTransaction(
                        bottomContentPadding = bottomBarPadding,
                        needsDescriptor = needsDescriptor,
                        onAddDescriptor = onAddDescriptor,
                        isOpenTab = pagerState.isOpenTab(page),
                    )
                    Destinations.RADIO -> ScreenRadio(
                        restartApplication = restartApplication,
                        bottomContentPadding = bottomBarPadding,
                        isSentListAsked = isSentListAsked,
                        isOpenTab = pagerState.isOpenTab(page),
                        onSentListShown = { isSentListAsked = false },
                    )
                    Destinations.SETTINGS -> ScreenSettings(
                        bottomContentPadding = bottomBarPadding,
                        onOpenLogs = onOpenLogs,
                        focusDescriptors = focusDescriptors,
                        onFocusHandled = { focusDescriptors = false },
                        torViewModel = torViewModel,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppNavigationBar(
    pages: List<Destinations>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    isSettingsBadgeVisible: Boolean,
) {
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .shadow(
                elevation = 8.dp,
                shape = RoundedCornerShape(16.dp)
            )
    ) {
        pages.forEachIndexed { index, destination ->
            val selected = selectedIndex == index
            NavigationBarItem(
                modifier = Modifier.testTag("nav_${destination.route.lowercase()}"),
                selected = selected,
                onClick = { onSelect(index) },
                label = { DestinationLabel(destination, selected) },
                icon = { DestinationIcon(destination, showBadge(destination, isSettingsBadgeVisible)) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
    }
}

@Composable
private fun AppNavigationRail(
    pages: List<Destinations>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    isSettingsBadgeVisible: Boolean,
) {
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxHeight(),
    ) {
        Spacer(modifier = Modifier.weight(1f))
        pages.forEachIndexed { index, destination ->
            val selected = selectedIndex == index
            NavigationRailItem(
                modifier = Modifier.testTag("nav_${destination.route.lowercase()}"),
                selected = selected,
                onClick = { onSelect(index) },
                label = { DestinationLabel(destination, selected) },
                icon = { DestinationIcon(destination, showBadge(destination, isSettingsBadgeVisible)) },
                colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
        Spacer(modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DestinationLabel(destination: Destinations, selected: Boolean) {
    Text(
        destination.label,
        style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
    )
}

@Composable
private fun DestinationIcon(destination: Destinations, showBadge: Boolean = false) {
    if (showBadge) {
        BadgedBox(badge = { Badge() }) {
            Icon(
                painter = painterResource(destination.icon),
                contentDescription = destination.label
            )
        }
    } else {
        Icon(
            painter = painterResource(destination.icon),
            contentDescription = destination.label
        )
    }
}

private fun showBadge(destination: Destinations, isSettingsBadgeVisible: Boolean): Boolean =
    destination == Destinations.SETTINGS && isSettingsBadgeVisible

@PreviewLightDark
@Composable
private fun Preview() {
    MandacaruTheme {
        Surface {
            MainScreen(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                restartApplication = {}
            )
        }
    }
}

@Preview(name = "Tablet", widthDp = 840, heightDp = 1280)
@Preview(name = "Tablet landscape", widthDp = 1280, heightDp = 840)
@Composable
private fun TabletPreview() {
    MandacaruTheme {
        Surface {
            MainScreen(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                restartApplication = {}
            )
        }
    }
}
