package net.sdfgsdfg.dashboard

import net.sdfgsdfg.data.model.activityKey
import net.sdfgsdfg.data.model.resolves
import net.sdfgsdfg.data.model.ServerPyCiDto
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import net.sdfgsdfg.data.model.OpsIssuePatchDto
import net.sdfgsdfg.data.model.OpsRunEventDto
import net.sdfgsdfg.data.model.OpsSessionCommandDto
import net.sdfgsdfg.data.model.OpsSocketMessageDto
import net.sdfgsdfg.data.model.OpsStatusDto
import net.sdfgsdfg.data.model.OpsSummaryDto
import net.sdfgsdfg.data.model.OpsViewerDto
import net.sdfgsdfg.data.model.OpsWorkspaceEventDto
import net.sdfgsdfg.data.model.canRunSessions
import net.sdfgsdfg.dashboard.tools.issueFrameTrace
import kotlin.coroutines.resume

private fun OpsSummaryDto.issueTraceShape() =
    "repos=${repos.joinToString { "${it.id}:${it.issues.active}/${it.issues.items.size}" }}"

class DashboardWindowKeyRouter {
    internal var app: (KeyEvent) -> Boolean = { false }
    // null falls back to dashboard shortcuts; false lets the native input handle the event.
    internal var x: (KeyEvent) -> Boolean? = { null }

    fun dispatch(event: KeyEvent): Boolean = app(event)
}

@Composable
fun DashboardApp(
    windowKeys: DashboardWindowKeyRouter? = null,
    textPointerIcon: PointerIcon = PointerIcon.Text,
    // CMP-10297 workaround: raw WheelEvent deltas from wasmJsMain.
    externalScrollDeltas: ReceiveChannel<Float>? = null,
    onNativeWheelRegionChanged: ((Boolean) -> Unit)? = null,
) {
    var selectedTab by remember { mutableStateOf(readDashboardPref("ops.tab")?.let(DashboardTab::fromStoredName) ?: DashboardTab.Home) }
    var loadState by remember { mutableStateOf<OpsLoadState>(OpsLoadState.Loading) }
    var socketState by remember { mutableStateOf(OpsSocketState()) }
    var socketConnection by remember { mutableStateOf<OpsSocketConnection?>(null) }
    var workspaceEvent by remember { mutableStateOf<OpsWorkspaceEventDto?>(null) }
    val socketInbox = remember { Channel<OpsSocketMessageDto>(Channel.UNLIMITED) }
    val sessionLedger = remember { XSessionLedger() }
    var viewer by remember { mutableStateOf(OpsViewerDto()) }
    var viewerResolved by remember { mutableStateOf(false) }
    var activeRunEvents by remember { mutableStateOf(emptyList<OpsRunEventDto>()) }
    var issueEditorActive by remember { mutableStateOf(false) }
    var xDestination by remember { mutableStateOf<XDestination?>(null) }
    var freshXSignal by remember { mutableStateOf(0) }
    var lastAppliedSummary by remember { mutableStateOf<OpsSummaryDto?>(null) }
    val keyRouter = remember(windowKeys) { windowKeys ?: DashboardWindowKeyRouter() }
    val fallbackFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val mounted = remember { booleanArrayOf(true) }
    var viewerRequest by remember { mutableIntStateOf(0) }
    val issueEditorActiveState = rememberUpdatedState(issueEditorActive)
    val canRunSessions = viewerResolved && viewer.canRunSessions()
    val availableTabs = remember(canRunSessions) {
        DashboardTab.entries.filter { it != DashboardTab.Arcana || canRunSessions }
    }
    val visibleTab = selectedTab.takeIf { it in availableTabs } ?: DashboardTab.Home
    val tabMotion = rememberLiquidTabMotionState(visibleTab)
    val listStates = remember { DashboardTab.entries.associateWith { LazyListState() } }

    fun refreshViewer() {
        viewerRequest++
    }

    fun applySummary(summary: OpsSummaryDto, source: String = "summary") {
        val previous = lastAppliedSummary
        if (
            previous != null &&
            previous.repos == summary.repos && previous.issueBoards == summary.issueBoards &&
            previous.fleet == summary.fleet && loadState is OpsLoadState.Ready &&
            summary.generatedAtMs - previous.generatedAtMs in -1_000L..1_000L
        ) {
            issueFrameTrace("summary-skip") { "source=$source generatedAt=${summary.generatedAtMs} ${summary.issueTraceShape()}" }
            return
        }
        activeRunEvents = activeRunEvents.filterNot { event ->
            summary.repos.firstOrNull { it.id == event.repoId }?.let { repo ->
                (repo.history + repo.runs + listOfNotNull(repo.latestRun)).any { it.resolves(event.run) }
            } == true
        }
        lastAppliedSummary = summary
        loadState = OpsLoadState.Ready(summary)
        issueFrameTrace("summary-apply") { "source=$source generatedAt=${summary.generatedAtMs} ${summary.issueTraceShape()}" }
    }

    fun applyIssuePatch(patch: OpsIssuePatchDto, source: String = "issue-patch") {
        val previous = lastAppliedSummary ?: return
        val issuesByRepo = patch.repos.associateBy { it.id }
        issueFrameTrace("patch-apply") { "source=$source generatedAt=${patch.generatedAtMs} repos=${patch.repos.joinToString { "${it.id}:${it.issues.active}/${it.issues.items.size}" }}" }
        applySummary(
            previous.copy(
                generatedAtMs = patch.generatedAtMs,
                issueBoards = patch.issueBoards,
                repos = previous.repos.map { repo ->
                    issuesByRepo[repo.id]?.let { repo.copy(issues = it.issues.mergeIssuePatch(repo.issues, patch.generatedAtMs)) } ?: repo
                },
            ),
            source = "$source->merge",
        )
    }

    LaunchedEffect(windowKeys, visibleTab) {
        if (visibleTab != DashboardTab.Arcana) {
            focusManager.clearFocus()
            if (windowKeys == null) runCatching { fallbackFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(viewerRequest) {
        val request = viewerRequest
        var retryDelay = 1_000L
        while (isActive) {
            val resolved = suspendCancellableCoroutine<OpsViewerDto?> { continuation ->
                loadOpsViewer(
                    onLoaded = { if (continuation.isActive) continuation.resume(it) },
                    onFailed = { message ->
                        if (continuation.isActive) {
                            issueFrameTrace("viewer-load-failed") { message.ifBlank { "Failed to load ops viewer" } }
                            continuation.resume(null)
                        }
                    },
                )
            }
            if (request != viewerRequest) return@LaunchedEffect
            if (resolved != null) {
                viewer = resolved
                viewerResolved = true
                return@LaunchedEffect
            }
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(15_000L)
        }
    }
    // One ordered coroutine owns all socket-driven Compose state. JVM transport can feed this
    // directly without queuing every stream fragment behind unrelated AWT work.
    LaunchedEffect(socketInbox) {
        for (message in socketInbox) {
            message.workspaceEvent?.let { workspaceEvent = it }
            message.sessionEvent?.let(sessionLedger::append)
            message.runEvent?.let { event ->
                activeRunEvents = (activeRunEvents.filterNot { it.activityKey == event.activityKey } + event).takeLast(20)
                if (event.repoId == "server_py") lastAppliedSummary?.let { current ->
                    applySummary(current.copy(repos = current.repos.map { repo ->
                        if (repo.id != event.repoId) repo else {
                            val ci = repo.serverPyCi ?: ServerPyCiDto()
                            repo.copy(serverPyCi = ci.copy(running = (listOf(event.run) + ci.running).distinctBy { it.url ?: it.label }))
                        }
                    }), "run-start")
                }
            }
            val summary = message.summary
            val issuePatch = message.issuePatch
            when {
                summary != null -> applySummary(summary, "socket-summary")
                issuePatch != null -> applyIssuePatch(issuePatch, "socket-issue-patch")
            }
        }
    }
    DisposableEffect(socketInbox) {
        mounted[0] = true
        val connection = connectOpsSocket(
            onMessage = { if (mounted[0]) socketInbox.trySend(it) },
            onState = { if (mounted[0]) socketState = it },
        )
        socketConnection = connection
        onDispose {
            mounted[0] = false
            socketConnection = null
            connection.close()
        }
    }
    LaunchedEffect(socketState.status) {
        if (socketState.status == OpsSocketStatus.CONNECTED) refreshViewer()
        if (socketState.status != OpsSocketStatus.DISCONNECTED) return@LaunchedEffect
        while (true) {
            loadOpsSummary(
                onLoaded = { if (mounted[0]) applySummary(it, "poll-summary") },
                onFailed = { if (mounted[0]) loadState = OpsLoadState.Failed(it.ifBlank { "Failed to load ops summary" }, lastAppliedSummary?.fleet) },
            )
            delay(OPS_SUMMARY_REFRESH_MS)
        }
    }
    LaunchedEffect(viewerResolved, canRunSessions) {
        if (viewerResolved && !canRunSessions && selectedTab == DashboardTab.Arcana) {
            selectedTab = DashboardTab.Home
            writeDashboardPref("ops.tab", DashboardTab.Home.name)
            tabMotion.forceSnap(DashboardTab.Home)
        }
    }
    LaunchedEffect(visibleTab, tabMotion.ready) {
        if (visibleTab != DashboardTab.Issues) issueEditorActive = false
        if (tabMotion.ready) {
            launch { tabMotion.moveTo(visibleTab) }
            launch { tabMotion.setXExpanded(visibleTab == DashboardTab.Arcana) }
        }
    }
    val windowKeyHandler = rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        if (event.type == KeyEventType.KeyDown && canRunSessions && event.key == Key.X && event.isCtrlPressed && !event.isShiftPressed && !event.isAltPressed && !event.isMetaPressed) {
            selectedTab = DashboardTab.Arcana
            writeDashboardPref("ops.tab", selectedTab.name)
            freshXSignal++
            return@rememberUpdatedState true
        }
        if (issueEditorActive) return@rememberUpdatedState false
        if (visibleTab == DashboardTab.Arcana) keyRouter.x(event)?.let { return@rememberUpdatedState it }

        val tabKey = event.key == Key.Tab || event.type == KeyEventType.Unknown && event.utf16CodePoint == '\t'.code
        val shift = when {
            tabKey && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed -> if (event.isShiftPressed) -1 else 1
            visibleTab != DashboardTab.Arcana && event.key == Key.DirectionLeft -> -1
            visibleTab != DashboardTab.Arcana && event.key == Key.DirectionRight -> 1
            else -> 0
        }
        if (shift != 0) {
            if (event.type == KeyEventType.KeyDown) {
                selectedTab = selectedTab.shift(shift, availableTabs)
                writeDashboardPref("ops.tab", selectedTab.name)
            }
            true
        } else {
            false
        }
    }
    DisposableEffect(keyRouter) {
        val route: (KeyEvent) -> Boolean = { windowKeyHandler.value(it) }
        keyRouter.app = route
        onDispose {
            if (keyRouter.app === route) keyRouter.app = { false }
        }
    }
    val surfaceModifier = if (windowKeys == null) {
        Modifier.fillMaxSize()
            .onPreviewKeyEvent { windowKeyHandler.value(it) }
            .focusRequester(fallbackFocusRequester)
            .focusable()
    } else {
        Modifier.fillMaxSize()
    }

    CompositionLocalProvider(
        LocalNativeWheelRegionChanged provides onNativeWheelRegionChanged,
        LocalDashboardTextPointerIcon provides textPointerIcon,
    ) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = cyan,
                secondary = green,
                surface = panel,
                background = background,
            ),
        ) {
            Surface(
                modifier = surfaceModifier,
                color = Color.Transparent,
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val pageBottomGutter = maxHeight * 0.28f
                    val pageWidth = maxWidth
                    val pageHeight = maxHeight
                    Crossfade(
                        targetState = visibleTab == DashboardTab.Arcana,
                        animationSpec = tween(760),
                        label = "dashboard-background-crossfade",
                    ) { xSelected ->
                        if (xSelected) XBackdrop() else OpsWallpaper()
                    }
                    val listState = listStates.getValue(visibleTab)
                    //region CMP-10297 scroll workaround
                    // TODO(CMP-10297): remove externalScrollDeltas, scrollBy, and the
                    // wasmJsMain wheel bridge when Compose/Wasm preserves Chrome/macOS
                    // precision-trackpad fling deltas internally.
                    // https://youtrack.jetbrains.com/issue/CMP-10297
                    LaunchedEffect(externalScrollDeltas, listState, visibleTab) {
                        if (visibleTab == DashboardTab.Arcana) return@LaunchedEffect
                        val deltas = externalScrollDeltas ?: return@LaunchedEffect
                        while (true) {
                            var pending = deltas.receiveCatching().getOrNull() ?: break
                            while (true) {
                                pending += deltas.tryReceive().getOrNull() ?: break
                            }
                            if (pending != 0f && !issueEditorActiveState.value) listState.scrollBy(pending)
                            withFrameNanos { }
                        }
                    }
                    //endregion
                    val ciSummary = (loadState as? OpsLoadState.Ready)?.summary
                    val ciHistoryState = rememberCiHistoryState(ciSummary, activeRunEvents, atPageBottom = !listStates.getValue(DashboardTab.Ci).canScrollForward)
                    Crossfade(
                        targetState = visibleTab,
                        modifier = Modifier.fillMaxSize(),
                        label = "dashboard-tab-crossfade",
                    ) { tab ->
                        if (tab == DashboardTab.Arcana) {
                            ArcanaSessionsTab(
                                windowKeys = keyRouter,
                                freshXSignal = freshXSignal,
                                modelChecks = ciSummary?.repos?.firstOrNull { it.id == "server_py" }?.selfTest?.cases.orEmpty(),
                                destination = xDestination,
                                onDestinationOpened = { xDestination = null },
                                onTracked = { patch ->
                                    applyIssuePatch(patch)
                                    selectedTab = DashboardTab.Issues
                                    writeDashboardPref("ops.tab", selectedTab.name)
                                },
                                viewer = viewer,
                                socketState = socketState,
                                workspaceEvent = workspaceEvent,
                                sessionLedger = sessionLedger,
                                reconnect = { socketConnection?.retry() },
                                sendWorkspaceCommand = { command ->
                                    socketConnection?.send(
                                        OpsSocketMessageDto("workspace_command", workspaceCommand = command),
                                    ) == true
                                },
                                sendSessionCommand = { command: OpsSessionCommandDto ->
                                    socketConnection?.send(
                                        OpsSocketMessageDto("session_command", sessionCommand = command),
                                    ) == true
                                },
                                header = { audio, context ->
                                    Header(
                                        selectedTab = visibleTab,
                                        tabs = availableTabs,
                                        onTabSelected = { selectedTab = it; writeDashboardPref("ops.tab", it.name) },
                                        socketState = socketState,
                                        viewer = viewer,
                                        onViewerChanged = ::refreshViewer,
                                        tabMotion = tabMotion,
                                        xContext = context,
                                        xAudio = audio,
                                    )
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            LazyColumn(
                                state = listStates.getValue(tab),
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                contentPadding = PaddingValues(bottom = pageBottomGutter),
                            ) {
                                item {
                                    Header(
                                        selectedTab = visibleTab,
                                        tabs = availableTabs,
                                        onTabSelected = { selectedTab = it; writeDashboardPref("ops.tab", it.name) },
                                        socketState = socketState,
                                        viewer = viewer,
                                        onViewerChanged = ::refreshViewer,
                                        tabMotion = tabMotion,
                                    )
                                    if (loadState is OpsLoadState.Loading) {
                                        TopLoadTrace()
                                    }
                                }
                                item(key = "tab-content-top") {
                                    Spacer(Modifier.height(14.dp))
                                }
                                item(key = "tab-content") {
                                    when (tab) {
                                        DashboardTab.Home -> HomeTab(loadState, pageWidth, lastPongAtMs = socketState.lastPongAtMs)
                                        DashboardTab.Ci -> CiTab(loadState, pageWidth)
                                        DashboardTab.Issues -> Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp),
                                        ) {
                                            Issues(
                                                loadState = loadState,
                                                pageWidth = pageWidth,
                                                pageHeight = pageHeight,
                                                canWriteIssues = viewer.issueWrite,
                                                openX = {
                                                    xDestination = it
                                                    selectedTab = DashboardTab.Arcana
                                                    writeDashboardPref("ops.tab", selectedTab.name)
                                                },
                                                onIssuePatch = { applyIssuePatch(it, "issues-mutation") },
                                                onEditorActiveChanged = { issueEditorActive = it && visibleTab == DashboardTab.Issues },
                                            )
                                        }
                                        DashboardTab.Arcana -> Unit
                                    }
                                }
                                if (tab == DashboardTab.Ci && ciSummary != null && ciHistoryState != null) {
                                    ciHistoryItems(ciHistoryState, ciSummary.generatedAtMs)
                                }
                                item(key = "tab-content-bottom") {
                                    Spacer(Modifier.height(14.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
