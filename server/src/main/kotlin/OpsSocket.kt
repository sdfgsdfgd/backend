package net.sdfgsdfg

import net.sdfgsdfg.data.model.activityKey
import net.sdfgsdfg.data.model.resolves
import net.sdfgsdfg.data.model.runLifecycleLabel
import net.sdfgsdfg.data.model.ServerPyCiDto
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import net.sdfgsdfg.data.model.IssueMutationRequestDto
import net.sdfgsdfg.data.model.OpsAgentDto
import net.sdfgsdfg.data.model.OpsSessionStateDto
import net.sdfgsdfg.data.model.OpsArcanaModeDto
import net.sdfgsdfg.data.model.OpsSessionEventKindDto
import net.sdfgsdfg.data.model.OpsViewerDto
import net.sdfgsdfg.data.model.TODO_MODEL
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.sdfgsdfg.data.model.IssueSummaryDto
import net.sdfgsdfg.data.model.OpsIssuePatchDto
import net.sdfgsdfg.data.model.OpsRunEventDto
import net.sdfgsdfg.data.model.OpsSessionActionDto
import net.sdfgsdfg.data.model.OpsSessionCommandDto
import net.sdfgsdfg.data.model.OpsSessionEventDto
import net.sdfgsdfg.data.model.OpsStatusDto
import net.sdfgsdfg.data.model.OpsSocketMessageDto
import net.sdfgsdfg.data.model.OpsSummaryDto
import net.sdfgsdfg.data.model.OpsWorkspaceActionDto
import net.sdfgsdfg.data.model.OpsWorkspaceCommandDto
import net.sdfgsdfg.data.model.OpsWorkspaceEventDto
import net.sdfgsdfg.data.model.OpsWorkspaceEventKindDto
import net.sdfgsdfg.data.model.OpsWorkspaceEventStatusDto
import net.sdfgsdfg.data.model.RepoIssuePatchDto
import net.sdfgsdfg.data.model.TestRunSummaryDto
import net.sdfgsdfg.data.model.canRunSessions
import net.sdfgsdfg.data.model.isFreshForIssuePatch
import net.sdfgsdfg.data.model.worstStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

private const val opsSocketRefreshMs = 45_000L
private const val opsSocketBroadcastDebounceMs = 120L
private const val opsSocketSendTimeoutMs = 3_000L
private const val issuePatchEventLimit = 6
private val opsSessionStartActions = setOf(OpsSessionActionDto.CREATE_SESSION, OpsSessionActionDto.RESUME_SESSION)

@OptIn(FlowPreview::class)
/** Runtime-local fanout and transient run state; separate instances must never cross-contaminate. */
internal class OpsSocketHub(
    private val sessionHandler: OpsSessionCommandHandler = OpsSessionService(),
) : AutoCloseable {
    private class Client(
        val session: DefaultWebSocketServerSession,
        val principal: OpsSocketPrincipal,
        val scope: CoroutineScope,
        val sendLock: Mutex = Mutex(),
        val sessionJobs: ConcurrentHashMap<String, Job> = ConcurrentHashMap(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clients = CopyOnWriteArraySet<Client>()
    private val loopLock = Mutex()
    private val summaryBroadcastRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val issuePatchBroadcastRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val serverPyCi = ServerPyCi()
    private val activeRuns = ConcurrentHashMap<String, OpsRunEventDto>()
    private val workspaceJobs = ConcurrentHashMap<String, Job>()
    private val sessionStartLocks = ConcurrentHashMap<String, Mutex>()
    private val closed = AtomicBoolean()
    private var loopJob: Job? = null
    private var summaryProvider: (() -> OpsSummaryDto)? = null
    private var workspaceHandler: OpsWorkspaceCommandHandler? = null

    init {
        scope.launch(Dispatchers.IO) {
            var previous: ServerPyCiDto? = null
            while (isActive) {
                runCatching { serverPyCi.snapshot() }.onSuccess { next ->
                    if (previous != next) broadcastSummary()
                    previous = next
                }.onFailure { println("[ops] server_py CI snapshot: ${it.message}") }
                delay(2_000)
            }
        }
        scope.launch {
            summaryBroadcastRequests
                .debounce(opsSocketBroadcastDebounceMs)
                .collect {
                    if (clients.isNotEmpty()) broadcastSummaryNow()
                }
        }
        scope.launch {
            issuePatchBroadcastRequests
                .debounce(opsSocketBroadcastDebounceMs)
                .collect {
                    if (clients.isNotEmpty()) broadcastIssuePatchNow()
                }
        }
    }

    val clientCount: Int
        get() = clients.size

    fun configure(provider: () -> OpsSummaryDto, workspace: OpsWorkspaceCommandHandler? = null) {
        summaryProvider = provider
        workspaceHandler = workspace
    }

    suspend fun serve(session: DefaultWebSocketServerSession, principal: OpsSocketPrincipal) {
        val client = Client(session, principal, CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default))
        clients += client
        ensureLoop()
        try {
            sendSummary(client)
            for (frame in session.incoming) {
                val raw = (frame as? Frame.Text)?.readText()?.trim()?.takeIf { it.isNotBlank() } ?: continue
                val decoded = runCatching { json.decodeFromString<OpsSocketMessageDto>(raw) }.getOrNull()
                when (val type = decoded?.type) {
                    "ping" -> client.send(OpsSocketMessageDto("pong", decoded.clientTimestamp, System.currentTimeMillis()))
                    "refresh" -> sendSummary(client)
                    "workspace_command" -> decoded.workspaceCommand?.let { dispatchWorkspace(client, it) }
                        ?: client.send(OpsSocketMessageDto("error", message = "Workspace command is missing"))
                    "session_command" -> decoded.sessionCommand?.let { dispatchSession(client, it) }
                        ?: client.send(OpsSocketMessageDto("error", message = "Session command is missing"))
                    null -> client.send(OpsSocketMessageDto("error", message = "Invalid ops socket message"))
                    else -> client.send(OpsSocketMessageDto("error", message = "Unknown ops socket message: $type"))
                }
            }
        } finally {
            disconnect(client)
            stopLoopIfIdle()
        }
    }

    fun broadcastSummary() {
        if (clients.isNotEmpty()) summaryBroadcastRequests.tryEmit(Unit)
    }

    private val ticketLock = Mutex()
    private val activeTickets = ConcurrentHashMap<String, TicketRun>()

    private fun ownsFleet() = File("/run/backend-fleet/primary").isFile

    fun startIssueDispatch() {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    if (ownsFleet()) {
                        for (repo in IssueRepository.all()) {
                            if (!ownsFleet()) break
                            val now = System.currentTimeMillis()
                            val tickets = localArcanaIssues(repo.root).items
                            for (ticket in tickets) {
                                if (ticket.status == "wip" && ticket.runId != null && ticket.runResult == null &&
                                    ticket.runId !in activeTickets.keys && now - (ticket.updatedAtMs ?: now) > 420_000) {
                                    mutateArcanaIssue(IssueMutationRequestDto("finish", repo.id, ticket.id, "blocked",
                                        "The run was interrupted. Return to TODO to retry.", requestId = ticket.runId))
                                    broadcastIssuePatch()
                                }
                            }
                            val enabled = repo.enabledSince ?: continue
                            val viewer = repo.operator ?: continue
                            val pending = tickets.firstOrNull { it.status == "todo" && it.runId == null &&
                                (it.todoSinceMs ?: 0L) > enabled } ?: continue
                            if (activeTickets.isEmpty()) {
                                runTicket(OpsViewerDto(userId = viewer), IssueMutationRequestDto(
                                    "run", repo.id, pending.id, expectedMs = pending.updatedAtMs,
                                ), automatic = true)
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    println("[issues] Dispatch deferred: ${error.message?.take(150)}")
                }
                delay(15_000)
            }
        }
    }

    suspend fun runTicket(operator: OpsViewerDto, request: IssueMutationRequestDto, automatic: Boolean = false) {
        check(ownsFleet()) { "Issue runs require the elected primary" }
        val service = sessionHandler as? OpsSessionService ?: error("Session service unavailable")
        val model = request.model ?: TODO_MODEL
        require(model == TODO_MODEL || model == "latest-instant" || model == "deepseek-flash:off")
        val run = ticketLock.withLock {
            check(activeTickets.values.none { it.repo.id == request.repo }) { "Arcana is already working on this repository." }
            val repo = IssueRepository.all().single { it.id == request.repo }
            require(repo.root.resolve(".git").exists()) { "Open the repository in X to prepare this checkout" }
            val ticket = localArcanaIssues(repo.root).items.single { it.id == request.id }
            require(ticket.status == "todo" && ticket.updatedAtMs == request.expectedMs) { "Ticket changed. Refresh the board." }
            if (automatic) {
                require(repo.operator == operator.userId && (ticket.todoSinceMs ?: 0) > (repo.enabledSince ?: Long.MAX_VALUE))
            }
            val run = TicketRun(repo, ticket.id, UUID.randomUUID().toString(),
                "${ticket.id} · ${ticket.title}\n${ticket.description}\n${ticket.notes}".take(6000))
            mutateArcanaIssue(request.copy(op = "claim", requestId = run.id, model = model))
            activeTickets[run.id] = run
            run
        }
        broadcastIssuePatch()
        scope.launch(Dispatchers.IO) {
            val viewer = operator.userId
            val principal = OpsSocketPrincipal(operator, null)
            val command = OpsSessionCommandDto(
                requestId = "ticket-${run.id}", action = OpsSessionActionDto.CREATE_SESSION,
                workspaceId = stableWorkspaceId(viewer, run.repo.repositoryId), agent = OpsAgentDto.ARCANA,
                text = run.prompt, model = model, noPace = false, arcanaMode = OpsArcanaModeDto.ISSUES,
                auto = true, indexSync = false, sandbox = false,
            )
            val done = CompletableDeferred<Unit>()
            var status = "blocked"
            var result = "Arcana exited without a reviewable result."
            try {
                check(ownsFleet())
                service.start(principal, command, { event ->
                    broadcastViewer(viewer, event.message())
                    val fields = event.structured?.payload
                    if (event.structured?.type == "agent_response" && fields != null) {
                        val text = fields["text"]?.jsonPrimitive?.contentOrNull
                        if (!text.isNullOrBlank()) {
                            status = if (fields["ticket_status"]?.jsonPrimitive?.contentOrNull == "review") "review" else "blocked"
                            result = text
                        }
                    }
                    if (event.kind == OpsSessionEventKindDto.ERROR || event.exitCode != null ||
                        event.state == OpsSessionStateDto.STOPPED || event.state == OpsSessionStateDto.INTERRUPTED) {
                        if (event.exitCode != 0 || event.kind == OpsSessionEventKindDto.ERROR) {
                            status = "blocked"
                            result = event.cause?.detail ?: event.text ?: "Stopped before completion"
                        }
                        done.complete(Unit)
                    }
                    broadcastViewer(viewer, event.message())
                }, resume = false, ticket = run)
                withTimeout(360_000) {
                    while (!done.isCompleted) {
                        check(ownsFleet()) { "Primary role changed" }
                        withTimeoutOrNull(1000) { done.await() }
                    }
                }
            } catch (error: Exception) {
                withContext(NonCancellable) {
                    service.handle(principal, command.copy(action = OpsSessionActionDto.STOP, runtimeId = run.id)) {}
                }
                status = "blocked"
                result = if (error is TimeoutCancellationException) "Six-minute run budget reached" else error.message ?: "Run interrupted"
            } finally {
                try {
                    if (ownsFleet()) {
                        mutateArcanaIssue(request.copy(op = "finish", requestId = run.id, status = status, body = result))
                        broadcastIssuePatch()
                    }
                } finally {
                    activeTickets.remove(run.id)
                }
            }
        }
    }

    fun broadcastIssuePatch() {
        if (clients.isNotEmpty()) issuePatchBroadcastRequests.tryEmit(Unit)
    }

    fun broadcastRunStarted(repoId: String, run: TestRunSummaryDto) {
        val event = OpsRunEventDto(repoId, run)
        activeRuns[event.activityKey] = event
        broadcast(OpsSocketMessageDto("run_started", serverTimestamp = System.currentTimeMillis(), runEvent = event))
    }

    fun withActiveRuns(summary: OpsSummaryDto): OpsSummaryDto {
        val active = activeRuns.values.toList()
        val ci = serverPyCi.snapshot()
        val resolved = mutableListOf<OpsRunEventDto>()
        val repos = summary.repos.map { repo ->
            val finalRuns = repo.history + repo.runs + listOfNotNull(repo.latestRun)
            val pending = active.filter { event ->
                if (event.repoId != repo.id) return@filter false
                val workflow = event.run.url?.takeIf { event.repoId == "server_py" && it.contains("/actions/runs/") }
                val complete = if (workflow != null) {
                    ci.running.none { it.url == workflow } && (
                        loadWorkflowSelfTestResult(workflow) != null || finalRuns.any { it.url == workflow && it.resolves(event.run) }
                    )
                } else finalRuns.any { run -> run.resolves(event.run) }
                if (complete) resolved += event
                !complete
            }
            val visible = if (repo.id == "server_py") repo.copy(serverPyCi = ci.copy(
                running = (ci.running + pending.map { it.run }).distinctBy { it.url ?: it.label },
            )) else repo
            if (pending.isEmpty()) visible else visible.copy(
                status = (listOf(repo.status) + pending.map { it.run.status }).worstStatus(),
                history = (pending.map { it.run } + repo.history).distinctBy { it.historyKey() },
            )
        }
        resolved.forEach { activeRuns.remove(it.activityKey, it) }
        return summary.copy(repos = repos)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        clients.forEach { disconnect(it, closeSession = true) }
        scope.cancel()
        clients.clear()
        activeRuns.clear()
        workspaceJobs.clear()
        sessionStartLocks.clear()
        (sessionHandler as? AutoCloseable)?.close()
        summaryProvider = null
        workspaceHandler = null
        loopJob = null
    }

    private fun broadcast(message: OpsSocketMessageDto) {
        if (clients.isNotEmpty()) scope.launch { broadcastNow(message) }
    }

    private suspend fun ensureLoop() {
        loopLock.withLock {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch {
                while (isActive) {
                    delay(opsSocketRefreshMs)
                    if (clients.isEmpty()) break
                    broadcastSummaryNow()
                }
            }
        }
    }

    private suspend fun stopLoopIfIdle() {
        loopLock.withLock {
            if (clients.isNotEmpty()) return
            loopJob?.cancel()
            loopJob = null
        }
    }

    private suspend fun broadcastSummaryNow() {
        val summary = currentSummary() ?: return
        broadcastNow(summary.summaryMessage())
    }

    private suspend fun broadcastIssuePatchNow() {
        val summary = currentSummary() ?: return
        broadcastNow(summary.issuePatchMessage())
    }

    private suspend fun broadcastNow(message: OpsSocketMessageDto) {
        clients.forEach { client ->
            runCatching { client.send(message) }.onFailure { disconnect(client) }
        }
        stopLoopIfIdle()
    }

    private suspend fun sendSummary(client: Client) {
        currentSummary()?.let {
            runCatching { client.send(it.summaryMessage()) }.onFailure { disconnect(client) }
        }
    }

    private suspend fun dispatchWorkspace(client: Client, command: OpsWorkspaceCommandDto) {
        if (!client.principal.viewer.canRunSessions()) {
            client.send(command.errorEvent("Workspace access requires the owner session").message())
            return
        }
        val handler = workspaceHandler ?: run {
            client.send(command.errorEvent("Workspace service is unavailable").message())
            return
        }
        val key = "${client.principal.viewer.userId}:${if (command.action == OpsWorkspaceActionDto.SELECT_REPOSITORY) "sync" else "list"}"
        workspaceJobs.remove(key)?.cancel()
        val job = scope.launch {
            handler.handle(client.principal, command) { event ->
                runCatching { client.send(event.message()) }
            }
        }
        workspaceJobs[key] = job
        job.invokeOnCompletion { workspaceJobs.remove(key, job) }
    }

    private suspend fun dispatchSession(client: Client, command: OpsSessionCommandDto) {
        if (!client.principal.viewer.canRunSessions()) {
            client.send(command.errorEvent("Session access requires the owner session").message())
            return
        }
        val viewerId = client.principal.viewer.userId
        val job = client.scope.launch(start = CoroutineStart.LAZY) {
            val handle: suspend () -> Unit = {
                sessionHandler.handle(client.principal, command) { event ->
                    if (event.replay || event.sequence == null) client.send(event.message())
                    else broadcastViewer(viewerId, event.message())
                }
            }
            if (command.action in opsSessionStartActions) {
                sessionStartLocks.computeIfAbsent(viewerId) { Mutex() }.withLock { handle() }
            } else {
                handle()
            }
        }
        if (client.sessionJobs.putIfAbsent(command.requestId, job) == null) {
            job.invokeOnCompletion { client.sessionJobs.remove(command.requestId, job) }
            job.start()
        } else {
            job.cancel()
        }
    }

    private suspend fun broadcastViewer(viewerId: String, message: OpsSocketMessageDto) {
        clients.filter { it.principal.viewer.userId == viewerId && it.principal.viewer.canRunSessions() }.forEach { client ->
            runCatching { client.send(message) }.onFailure { disconnect(client) }
        }
    }

    private suspend fun currentSummary() = withContext(Dispatchers.IO) { summaryProvider?.invoke() }

    private fun disconnect(client: Client, closeSession: Boolean = false) {
        clients -= client
        client.scope.cancel()
        client.sessionJobs.clear()
        if (closeSession) client.session.cancel()
    }

    private suspend fun Client.send(message: OpsSocketMessageDto) {
        val visible = when {
            message.summary != null -> message.copy(summary = message.summary!!.forViewer(principal.viewer))
            message.issuePatch != null && !principal.viewer.canRunSessions() -> message.copy(issuePatch =
                message.issuePatch!!.copy(issueBoards = emptyList(), repos = message.issuePatch!!.repos.map {
                    it.copy(issues = it.issues.withoutRunDetails())
                }))
            else -> message
        }
        try {
            withTimeout(opsSocketSendTimeoutMs) {
                sendLock.withLock { session.send(json.encodeToString(visible)) }
            }
        } catch (failure: Throwable) {
            session.call.application.attributes.getOrNull(NetworkRecovery.Key)
                ?.failed(session.call, failure, transportTimeout = failure is TimeoutCancellationException)
            disconnect(this, closeSession = true)
            throw failure
        }
    }
}

private fun OpsWorkspaceCommandDto.errorEvent(message: String) = OpsWorkspaceEventDto(
    requestId = requestId,
    kind = if (action == OpsWorkspaceActionDto.LIST_REPOSITORIES) OpsWorkspaceEventKindDto.REPOSITORIES else OpsWorkspaceEventKindDto.SYNC,
    status = OpsWorkspaceEventStatusDto.ERROR,
    message = message,
    repositoryId = repositoryId,
)

private fun OpsSessionCommandDto.errorEvent(message: String) = OpsSessionEventDto(
    requestId = requestId,
    kind = net.sdfgsdfg.data.model.OpsSessionEventKindDto.ERROR,
    runtimeId = runtimeId,
    sessionId = sessionId,
    workspaceId = workspaceId,
    agent = agent,
    channel = net.sdfgsdfg.data.model.OpsSessionChannelDto.SYSTEM,
    text = message,
)

private fun OpsWorkspaceEventDto.message() =
    OpsSocketMessageDto("workspace_event", serverTimestamp = System.currentTimeMillis(), workspaceEvent = this)

private fun OpsSessionEventDto.message() =
    OpsSocketMessageDto("session_event", serverTimestamp = System.currentTimeMillis(), sessionEvent = this)

private fun OpsSummaryDto.summaryMessage() =
    OpsSocketMessageDto("summary", serverTimestamp = System.currentTimeMillis(), summary = this)

private fun OpsSummaryDto.issuePatchMessage() =
    OpsSocketMessageDto("issue_patch", serverTimestamp = System.currentTimeMillis(), issuePatch = issuePatch())

internal fun OpsSummaryDto.issuePatch() = OpsIssuePatchDto(
    generatedAtMs = generatedAtMs,
    issueBoards = issueBoards,
    repos = repos.map { RepoIssuePatchDto(it.id, it.issues.issuePatch(generatedAtMs)) },
)

private fun IssueSummaryDto.issuePatch(nowMs: Long) = copy(
    items = items.map { if (it.isFreshForIssuePatch(nowMs)) it else it.copy(description = "", notes = "") },
    events = events.sortedByDescending { it.tsMs ?: 0L }.take(issuePatchEventLimit),
)

private fun TestRunSummaryDto.historyKey() = "${label.runLifecycleLabel()}:${timestampMs ?: url ?: detail ?: status.name}"
