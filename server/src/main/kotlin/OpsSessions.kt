package net.sdfgsdfg

import com.google.protobuf.ByteString
import net.sdfgsdfg.data.model.ArcanaAttachment
import rpc.BotOuterClass.Attachment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import net.sdfgsdfg.data.model.GENERAL_REPOSITORY_ID
import net.sdfgsdfg.data.model.OpsAgentDto
import net.sdfgsdfg.data.model.OpsArcanaModeDto
import net.sdfgsdfg.data.model.ArcanaModelOption
import net.sdfgsdfg.data.model.ArcanaTransport
import net.sdfgsdfg.data.model.OpsPacingProfileDto
import net.sdfgsdfg.data.model.OpsSessionActionDto
import net.sdfgsdfg.data.model.OpsSessionCauseDto
import net.sdfgsdfg.data.model.OpsSessionChannelDto
import net.sdfgsdfg.data.model.OpsSessionCommandDto
import net.sdfgsdfg.data.model.OpsSessionEventDto
import net.sdfgsdfg.data.model.OpsSessionEventKindDto
import net.sdfgsdfg.data.model.OpsSessionStateDto
import net.sdfgsdfg.data.model.OpsSessionSummaryDto
import net.sdfgsdfg.data.model.OpsStructuredEventDto
import net.sdfgsdfg.data.model.isActiveRuntime
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.ArrayDeque
import java.util.Base64
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.security.MessageDigest

private fun availableModel(wire: String?): ArcanaModelOption {
    val model = requireNotNull(ArcanaModelOption.fromWire(wire)) { "Unsupported Arcana model" }
    if (model.apiEffort == null) {
        val passed = latestServerPySelfTest()?.cases.orEmpty().filter { it.ok }.map { it.name }
        require(model in ArcanaModelOption.available(passed)[model.family].orEmpty()) {
            "${model.label} is unavailable on the current ChatGPT picker. Choose a verified model."
        }
    }
    return model
}

private const val sessionReplayLimit = 4_000
private const val sessionInputLimit = 100_000
private const val terminalRuntimeReplayGraceMs = 15 * 60_000L
private const val arcanaEventPrefix = "@@ARCANA_EVENT_V1@@"
private const val modelFileEnv = "ARCANA_MODEL_FILE"

// Keep content identities in idempotency receipts, never the payloads.
private fun OpsSessionCommandDto.receipt() = if (attachments.isEmpty()) this
    else copy(attachments = attachments.map { it.copy(data = stableWorkspaceHash(it.data, 64)) })

internal fun interface OpsSessionCommandHandler {
    suspend fun handle(
        principal: OpsSocketPrincipal,
        command: OpsSessionCommandDto,
        emit: suspend (OpsSessionEventDto) -> Unit,
    )
}

internal class OpsSessionService(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    adapters: Map<OpsAgentDto, OpsAgentAdapter>? = null,
    private val pacing: suspend () -> OpsPacingProfileDto = { error("Provider pacing is unavailable") },
    private val terminalReplayGraceMs: Long = terminalRuntimeReplayGraceMs,
    private val receipts: OpsRuntimeReceipts = OpsRuntimeReceipts(),
) : OpsSessionCommandHandler, AutoCloseable {
    private inner class Runtime(
        val id: String,
        val viewerId: String,
        val workspaceId: String,
        val workspace: File,
        val repositoryId: Long?,
        val workspaceName: String,
        val agent: OpsAgentDto,
        nativeSessionId: String?,
        val title: String,
        val request: OpsSessionCommandDto,
        val emit: suspend (OpsSessionEventDto) -> Unit,
    ) {
        private val eventLock = Mutex()
        private val commandLock = Mutex()
        private val replayExpiryScheduled = AtomicBoolean()
        private val ledger = ArrayDeque<OpsSessionEventDto>()
        private var sequence = 0L
        @Volatile var sessionId: String? = nativeSessionId
        @Volatile var state = OpsSessionStateDto.STARTING
        @Volatile var updatedAtMs = System.currentTimeMillis()
        @Volatile var process: OpsAgentProcess? = null
        @Volatile var changesKnown = false
        @Volatile var hasChanges = false
        @Volatile private var stopTrigger: String? = null
        @Volatile private var endCause: OpsSessionCauseDto? = null
        @Volatile private var checkpointRound: Int? = null
        private var lastOperation: OpsSessionCauseDto? = null
        private var nextModel = request.model?.takeIf { agent == OpsAgentDto.ARCANA }
            ?.let { ArcanaModelOption.fromWire(it)?.wire }
        private val processReady = CompletableDeferred<OpsAgentProcess>()
        val requestId get() = request.requestId
        val uploads = ConcurrentHashMap<String, List<Attachment>>()

        // Keep GPT bytes inside the owner session. Only a single-use reference crosses /api/ask.
        fun media(files: List<ArcanaAttachment>): JsonObject? {
            if (files.isEmpty()) return null
            val model = ArcanaModelOption.fromWire(nextModel)
            require(agent == OpsAgentDto.ARCANA && model?.supportsAttachments == true && !requestId.startsWith("ticket-")) {
                "Attachments require ChatGPT or DeepSeek Flash"
            }
            require(files.size <= ArcanaModelOption.MAX_ATTACHMENTS &&
                files.sumOf { it.data.length.toLong() } <= ArcanaModelOption.MAX_ATTACHMENT_BYTES * 4 / 3 + 24) {
                "Attach up to six files totaling 6 MiB"
            }
            val parts = files.map { (name, encoded) ->
                require(name.matches(Regex("""[\p{L}\p{N}_ .()-]{1,160}\.(png|jpg|pdf|docx?|pptx?|xlsx?|txt|csv|md|json)"""))) {
                    "Unsupported attachment name"
                }
                val data = Base64.getDecoder().decode(encoded)
                require(data.isNotEmpty()) { "Empty attachment" }
                Attachment.newBuilder().setName(name).setData(ByteString.copyFrom(data)).build()
            }
            require(parts.sumOf { it.data.size() } <= ArcanaModelOption.MAX_ATTACHMENT_BYTES) { "Files exceed 6 MiB" }
            return buildJsonObject {
                if (model.family.transport == ArcanaTransport.RPC) {
                    require(uploads.size < 2) { "Wait for the previous upload to finish" }
                    val ticket = "$id/${UUID.randomUUID()}"
                    uploads[ticket] = parts
                    put("image_ticket", ticket)
                } else put("attachments", JsonArray(files.map { file ->
                    buildJsonObject { put("name", file.name); put("data", file.data) }
                }))
            }
        }

        fun attach(process: OpsAgentProcess) {
            this.process = process
            processReady.complete(process)
        }

        fun attachFailure(error: Throwable) {
            processReady.completeExceptionally(error)
        }

        private suspend fun target() = withTimeout(30_000) { processReady.await() }

        suspend fun lifecycle(
            next: OpsSessionStateDto,
            nativeSessionId: String? = null,
            text: String? = null,
            exitCode: Int? = null,
        ) {
            if (exitCode != null) uploads.clear()
            record(OpsSessionEventKindDto.LIFECYCLE, OpsSessionChannelDto.SYSTEM, text, exitCode) {
                if (!nativeSessionId.isNullOrBlank() && (agent != OpsAgentDto.ARCANA || sessionId == null)) sessionId = nativeSessionId
                if (exitCode != null && (endCause != null || exitCode != 0 || stopTrigger != null)) {
                    val cause = endCause ?: OpsSessionCauseDto("process", "exit")
                    endCause = completeCause(cause.copy(exitCode = cause.exitCode ?: exitCode))
                }
                if (!(endCause != null && (next.isActiveRuntime || next == OpsSessionStateDto.EXITED)) &&
                    state !in setOf(OpsSessionStateDto.INTERRUPTED, OpsSessionStateDto.STOPPED) &&
                    (state != OpsSessionStateDto.CONCLUDED || next == OpsSessionStateDto.FAILED)) state = next
            }
            scheduleReplayExpiry()
        }

        suspend fun stream(channel: OpsSessionChannelDto, text: String) {
            if (text.isEmpty()) return
            record(OpsSessionEventKindDto.STREAM, channel, text)
        }

        suspend fun structured(event: OpsStructuredEventDto) {
            record(OpsSessionEventKindDto.STRUCTURED, OpsSessionChannelDto.SYSTEM, null, structured = event) {
                if (event.type == "session_state") {
                    event.payload.text("session_id")?.let { sessionId = it }
                    event.payload.boolean("changes_known")?.let { changesKnown = it }
                    event.payload.boolean("has_changes")?.let { hasChanges = it }
                    event.payload["checkpoint_round"]?.jsonPrimitive?.longOrNull?.toInt()?.let { checkpointRound = it }
                    val next = arcanaSessionState(event.payload.text("status"), active = true)
                    if (!(endCause != null && next.isActiveRuntime)) state = next
                    event.payload.sessionCause()?.let { endCause = completeCause(it) }
                }
                if (event.startsOperation()) {
                    val fields = event.payload["fields"] as? JsonObject
                    lastOperation = OpsSessionCauseDto(
                        "arcana", "last_operation", phase = event.phase,
                        round = fields?.get("round")?.jsonPrimitive?.longOrNull?.toInt() ?: event.round,
                    )
                }
            }
            scheduleReplayExpiry()
        }

        suspend fun fail(text: String) {
            uploads.clear()
            record(OpsSessionEventKindDto.ERROR, OpsSessionChannelDto.STDERR, text) {
                state = OpsSessionStateDto.FAILED
                endCause = OpsSessionCauseDto("backend", "launch_failed", phase = "startup", detail = text)
            }
            scheduleReplayExpiry()
        }

        private val acceptedInputs = LinkedHashMap<String, String>()
        suspend fun input(text: String, inputId: String, files: List<ArcanaAttachment>) = commandLock.withLock {
            require(!requestId.startsWith("ticket-")) { "Ticket runs use the saved issue as input" }
            val digest = stableWorkspaceHash(text) + files.joinToString("") { stableWorkspaceHash(it.name + ":" + it.data) }
            val prior = acceptedInputs[inputId]
            if (prior != null) {
                require(prior == digest) { "Input id reused with different content" }
            } else {
                val process = target()
                if (files.isEmpty()) process.input(text)
                else {
                    require(text.isNotBlank()) { "Attachments need a message" }
                    val attached = requireNotNull(media(files))
                    try {
                        process.input(text, attached)
                    } catch (e: Throwable) {
                        attached.text("image_ticket")?.let(uploads::remove)
                        throw e
                    }
                }
                acceptedInputs[inputId] = digest
                if (acceptedInputs.size > 256) acceptedInputs.remove(acceptedInputs.keys.first())
                stream(OpsSessionChannelDto.STDIN, text)
            }
            record(OpsSessionEventKindDto.STRUCTURED, OpsSessionChannelDto.SYSTEM, null,
                structured = OpsStructuredEventDto(type = "input_accepted", phase = "session", payload = buildJsonObject {}),
                eventRequestId = inputId,
            )
        }

        suspend fun selectModel(model: String?, commandRequestId: String) = commandLock.withLock {
            val current = ArcanaModelOption.fromWire(nextModel)?.takeIf { state.isActiveRuntime }
                ?: error("No live Arcana model selection is available")
            val option = availableModel(model)
            require(option.family.transport == current.family.transport) { "Select a model on the current transport" }
            target().selectModel(option.wire)
            record(OpsSessionEventKindDto.STRUCTURED, OpsSessionChannelDto.SYSTEM, null,
                structured = OpsStructuredEventDto(type = "model", phase = "session", payload = buildJsonObject {}),
                eventRequestId = commandRequestId,
            ) { nextModel = option.wire }
        }

        suspend fun interrupt() = commandLock.withLock {
            val process = target()
            stopTrigger = "user_interrupt"
            process.interrupt()
        }

        suspend fun stop() = commandLock.withLock {
            val process = target()
            stopTrigger = "user_stop"
            process.stop()
        }

        suspend fun shutdown() {
            if (stopTrigger == null) stopTrigger = "backend_shutdown"
            process?.stop()
        }

        private fun completeCause(cause: OpsSessionCauseDto): OpsSessionCauseDto = receipts.withDeploy(
            cause.copy(
                trigger = cause.trigger ?: stopTrigger.takeIf { cause.source == "process" },
                phase = cause.phase ?: lastOperation?.phase,
                round = cause.round ?: lastOperation?.round,
            ), System.currentTimeMillis(),
        )

        suspend fun replay(after: Long, target: suspend (OpsSessionEventDto) -> Unit) = eventLock.withLock {
            val first = ledger.firstOrNull()?.sequence ?: sequence + 1
            if (after < first - 1) {
                target(
                    OpsSessionEventDto(
                        kind = OpsSessionEventKindDto.ERROR,
                        runtimeId = id,
                        sessionId = sessionId,
                        workspaceId = workspaceId,
                        agent = agent,
                        state = state,
                        channel = OpsSessionChannelDto.SYSTEM,
                        text = "Replay starts at sequence $first; older output expired",
                        timestampMs = System.currentTimeMillis(),
                        replay = true,
                    ),
                )
            }
            ledger.filter { (it.sequence ?: 0) > after }.forEach { target(it.copy(replay = true)) }
        }

        fun summary() = OpsSessionSummaryDto(
            sessionId = sessionId ?: id,
            agent = agent,
            title = title,
            updatedAtMs = updatedAtMs,
            workspaceId = workspaceId,
            repositoryId = repositoryId,
            workspaceName = workspaceName,
            runtimeId = id,
            state = state,
            detail = if (state.isActiveRuntime) "live" else "retained",
            changesKnown = changesKnown,
            hasChanges = hasChanges,
            cause = endCause,
            checkpointRound = checkpointRound,
        )

        private fun scheduleReplayExpiry() {
            if (state.isActiveRuntime || !replayExpiryScheduled.compareAndSet(false, true)) return
            scope.launch {
                delay(terminalReplayGraceMs.coerceAtLeast(0L))
                if (!state.isActiveRuntime) {
                    runtimes.remove(id, this@Runtime)
                } else {
                    replayExpiryScheduled.set(false)
                }
            }
        }

        private suspend fun record(
            kind: OpsSessionEventKindDto,
            channel: OpsSessionChannelDto,
            text: String?,
            exitCode: Int? = null,
            structured: OpsStructuredEventDto? = null,
            eventRequestId: String = requestId,
            update: () -> Unit = {},
        ) = eventLock.withLock {
            update()
            updatedAtMs = System.currentTimeMillis()
            val cause = when (kind) {
                OpsSessionEventKindDto.STRUCTURED -> when (structured?.type) {
                    "telemetry" -> (structured.payload["fields"] as? JsonObject)?.sessionCause()?.let(::completeCause)
                    "session_state" -> endCause
                    else -> null
                }
                OpsSessionEventKindDto.LIFECYCLE, OpsSessionEventKindDto.ERROR -> endCause
                else -> null
            }
            val event = OpsSessionEventDto(
                requestId = eventRequestId,
                kind = kind,
                runtimeId = id,
                sessionId = sessionId,
                workspaceId = workspaceId,
                agent = agent,
                sequence = ++sequence,
                timestampMs = updatedAtMs,
                state = state,
                channel = channel,
                text = text,
                structured = structured,
                exitCode = exitCode,
                cause = cause,
                checkpointRound = checkpointRound,
                resumable = sessionId != null && !requestId.startsWith("ticket-"),
                model = nextModel,
            )
            if (kind in setOf(OpsSessionEventKindDto.LIFECYCLE, OpsSessionEventKindDto.ERROR) ||
                structured?.type == "session_state" || structured?.startsOperation() == true) {
                receipts.save(viewerId, workspace, event.copy(cause = if (state.isActiveRuntime) lastOperation else cause ?: endCause))
            }
            ledger.addLast(event)
            while (ledger.size > sessionReplayLimit) ledger.removeFirst()
            emit(event)
        }
    }

    private val closed = AtomicBoolean()
    private val runtimes = ConcurrentHashMap<String, Runtime>()
    fun takeAttachments(ticket: String) = runtimes[ticket.substringBefore('/')]?.uploads?.remove(ticket)
    private val adapters = adapters ?: mapOf(
        OpsAgentDto.ARCANA to ArcanaAgentAdapter(scope),
        OpsAgentDto.CODEX to CodexAgentAdapter(scope),
    )

    override suspend fun handle(
        principal: OpsSocketPrincipal,
        command: OpsSessionCommandDto,
        emit: suspend (OpsSessionEventDto) -> Unit,
    ) {
        runCatching {
            when (command.action) {
                OpsSessionActionDto.LIST_SESSIONS -> if (command.workspaceId == null) listActive(principal, command, emit) else list(principal, command, emit)
                OpsSessionActionDto.CREATE_SESSION -> start(principal, command, emit, resume = false)
                OpsSessionActionDto.RESUME_SESSION -> start(principal, command, emit, resume = true)
                OpsSessionActionDto.ATTACH_SESSION -> attach(principal, command, emit)
                OpsSessionActionDto.INPUT -> {
                    val text = command.text ?: error("Session input is missing")
                    require(text.length <= sessionInputLimit) { "Session input exceeds $sessionInputLimit characters" }
                    runtime(principal, command).input(text, command.requestId, command.attachments)
                }
                OpsSessionActionDto.SELECT_MODEL -> runtime(principal, command)
                    .selectModel(command.model, command.requestId)
                OpsSessionActionDto.INTERRUPT -> runtime(principal, command).interrupt()
                OpsSessionActionDto.STOP -> runtime(principal, command).stop()
                OpsSessionActionDto.PACING_PROFILE -> emit(
                    OpsSessionEventDto(
                        requestId = command.requestId,
                        kind = OpsSessionEventKindDto.PACING_PROFILE,
                        agent = OpsAgentDto.ARCANA,
                        pacing = pacing(),
                    ),
                )
            }
        }.onFailure { error -> emit(command.error(error.safeSessionMessage())) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            runBlocking {
                withTimeout(40_000) {
                    runtimes.values.map { launch { runCatching { it.shutdown() } } }.joinAll()
                }
            }
        }
        scope.cancel()
        runtimes.clear()
    }

    private suspend fun attach(principal: OpsSocketPrincipal, command: OpsSessionCommandDto, emit: suspend (OpsSessionEventDto) -> Unit) {
        val owner = principal.viewer.userId
        val after = command.afterSequence ?: 0
        val live = command.runtimeId?.let(runtimes::get)?.takeIf { it.viewerId == owner }
        if (live != null) {
            live.replay(after, emit)
            return
        }
        val (saved, root) = receipts.find(command.runtimeId, owner) ?: run {
            emit(command.error("Session runtime is not available").copy(
                state = OpsSessionStateDto.INTERRUPTED, cause = OpsSessionCauseDto("backend", "runtime_lost"),
            ))
            return
        }
        if (saved.cause == null) {
            // A normally completed session belongs to native history after replay expires.
            emit(command.error("Session runtime is not available"))
            return
        }
        val checkpoint = saved.agent?.takeIf { saved.resumable }?.let { agent ->
            runCatching { adapter(agent).list(root).firstOrNull { it.sessionId == saved.sessionId } }.getOrNull()
        }
        emit(saved.copy(
            requestId = command.requestId,
            kind = OpsSessionEventKindDto.LIFECYCLE,
            sequence = maxOf(after, saved.sequence ?: 0).coerceAtMost(Long.MAX_VALUE - 1) + 1,
            cause = saved.cause.withCheckpoint(checkpoint?.cause.takeIf { checkpoint?.runtimeId == saved.runtimeId }),
            resumable = checkpoint != null,
            checkpointRound = checkpoint?.checkpointRound,
        ))
    }

    private suspend fun list(
        principal: OpsSocketPrincipal,
        command: OpsSessionCommandDto,
        emit: suspend (OpsSessionEventDto) -> Unit,
    ) {
        val (selected, agent) = workspace(principal, command)
        val root = File(selected.getPath()).canonicalFile
        val lastRuns = receipts.history(principal.viewer.userId, root).filter { it.agent == agent && it.sessionId != null }
            .distinctBy { it.sessionId }.associateBy { it.sessionId }
        val persisted = adapter(agent).list(root).map { session ->
            val summary = session.dto(agent, selected)
            val saved = lastRuns[summary.sessionId]
            if (saved?.cause == null || (session.runtimeId != null && session.runtimeId != saved.runtimeId) ||
                (session.runtimeId == null && (saved.timestampMs ?: 0) / 1000 < summary.updatedAtMs / 1000)) summary else summary.copy(
                state = saved.state ?: summary.state,
                cause = saved.cause.withCheckpoint(summary.cause),
                checkpointRound = summary.checkpointRound ?: saved.checkpointRound,
            )
        }
        val live = runtimes.values
            .filter {
                it.viewerId == principal.viewer.userId && it.workspaceId == command.workspaceId &&
                    it.agent == agent && it.state.isActiveRuntime
            }
            .map(Runtime::summary)
        emit(
            OpsSessionEventDto(
                requestId = command.requestId,
                kind = OpsSessionEventKindDto.SESSIONS,
                workspaceId = command.workspaceId,
                agent = agent,
                sessions = (live + persisted)
                    .distinctBy(OpsSessionSummaryDto::sessionId)
                    .sortedByDescending(OpsSessionSummaryDto::updatedAtMs),
            ),
        )
    }

    private suspend fun listActive(
        principal: OpsSocketPrincipal,
        command: OpsSessionCommandDto,
        emit: suspend (OpsSessionEventDto) -> Unit,
    ) = emit(
        OpsSessionEventDto(
            requestId = command.requestId,
            kind = OpsSessionEventKindDto.SESSIONS,
            sessions = runtimes.values
                .filter { it.viewerId == principal.viewer.userId && it.state.isActiveRuntime }
                .map(Runtime::summary)
                .sortedByDescending(OpsSessionSummaryDto::updatedAtMs),
        ),
    )

    internal suspend fun start(
        principal: OpsSocketPrincipal,
        command: OpsSessionCommandDto,
        emit: suspend (OpsSessionEventDto) -> Unit,
        resume: Boolean,
        ticket: TicketRun? = null,
    ) {
        check(!closed.get()) { "Session service is closed" }
        runtimes.values.firstOrNull { it.viewerId == principal.viewer.userId && it.requestId == command.requestId }?.let { existing ->
            require(existing.request == command.receipt()) { "Session request id was reused with different content" }
            existing.replay(0, emit)
            return
        }
        val (selected, agent) = ticket?.let {
            WorkspaceTracker.WorkspaceInfo("issues", it.repo.name, command.workspaceId!!, it.repo.repositoryId,
                it.directory.absolutePath) to OpsAgentDto.ARCANA
        } ?: workspace(principal, command)
        if (agent == OpsAgentDto.ARCANA) command.model?.let(::availableModel)
        val general = agent == OpsAgentDto.ARCANA && (selected.repositoryId == GENERAL_REPOSITORY_ID ||
            command.arcanaMode == OpsArcanaModeDto.GENERAL)
        val workspace = if (general) generalWorkspace(principal.viewer.userId).apply { mkdirs() } else File(selected.getPath()).canonicalFile
        val initialInput = command.text.orEmpty()
        require(command.attachments.isEmpty() || initialInput.isNotBlank()) { "Attachments need a message" }
        if (!resume) require(initialInput.isNotBlank()) { "Describe the first turn before creating a session" }
        val nativeSessionId = command.sessionId?.takeIf(String::isNotBlank)
        val resumedSession = if (resume) {
            require(nativeSessionId != null) { "Session id is missing" }
            adapter(agent).list(workspace).firstOrNull { it.sessionId == nativeSessionId }
                ?: error("Session is not available in this workspace")
        } else null
        val runtime = Runtime(
            id = ticket?.id ?: UUID.randomUUID().toString(),
            viewerId = principal.viewer.userId,
            workspaceId = command.workspaceId!!,
            workspace = workspace,
            repositoryId = selected.repositoryId,
            workspaceName = selected.name,
            agent = agent,
            nativeSessionId = nativeSessionId,
            title = initialInput.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank {
                resumedSession?.title ?: "Resume ${agent.name.lowercase()}"
            },
            request = command.receipt(),
            emit = emit,
        )
        val media = runtime.media(command.attachments)
        runtimes[runtime.id] = runtime
        runtime.lifecycle(OpsSessionStateDto.STARTING, text = if (resume) "Resuming ${agent.name.lowercase()} session…" else "Creating ${agent.name.lowercase()} session…")
        scope.launch {
            runCatching {
                adapter(agent).launch(
                    OpsAgentLaunch(
                        workspace, nativeSessionId, initialInput, command.model, command.noPace,
                        command.paceMinSeconds, command.paceMaxSeconds,
                        command.auto == true, command.indexSync == true,
                        if (general) OpsArcanaModeDto.GENERAL else command.arcanaMode ?: OpsArcanaModeDto.WORKSPACE,
                        command.sandbox != false, runtime.id, ticket,
                        if (general) generalWorkspace(principal.viewer.userId) else null,
                        media,
                    ),
                    runtime::stream,
                    runtime::structured,
                    runtime::lifecycle,
                )
            }.onSuccess { process ->
                runtime.attach(process)
           }.onFailure { error ->
                runtime.attachFailure(error)
               runtime.fail(error.safeSessionMessage())
            }
        }
    }

    private fun runtime(principal: OpsSocketPrincipal, command: OpsSessionCommandDto): Runtime {
        val id = command.runtimeId ?: error("Runtime id is missing")
        return runtimes[id]?.takeIf { it.viewerId == principal.viewer.userId }
            ?: error("Session runtime is not available")
    }

    private fun workspace(principal: OpsSocketPrincipal, command: OpsSessionCommandDto): Pair<WorkspaceTracker.WorkspaceInfo, OpsAgentDto> {
        val viewer = principal.viewer.userId
        if (command.workspaceId == stableWorkspaceId(viewer, GENERAL_REPOSITORY_ID)) {
            require(command.agent == OpsAgentDto.ARCANA) { "General requires Arcana" }
            val root = generalWorkspace(viewer).apply { mkdirs() }
            return WorkspaceTracker.WorkspaceInfo("local", "General", command.workspaceId!!,
                GENERAL_REPOSITORY_ID, root.canonicalPath) to OpsAgentDto.ARCANA
        }
        val selected = WorkspaceTracker.getCurrentWorkspace(principal.viewer.userId)
            ?: error("Select and synchronize a repository first")
        require(command.workspaceId == selected.workspaceId) { "Workspace selection is stale" }
        val path = File(selected.getPath()).canonicalFile
        require(path.isDirectory) { "Workspace repository is missing" }
        return selected to (command.agent ?: error("Session agent is missing"))
    }

    private fun adapter(agent: OpsAgentDto) = adapters[agent] ?: error("${agent.name.lowercase()} adapter is unavailable")
}

internal data class OpsNativeSession(
    val sessionId: String,
    val title: String,
    val updatedAtMs: Long,
    val detail: String? = null,
    val state: OpsSessionStateDto = OpsSessionStateDto.ONGOING,
    val changesKnown: Boolean = false,
    val hasChanges: Boolean = false,
    val cause: OpsSessionCauseDto? = null,
    val checkpointRound: Int? = null,
    val runtimeId: String? = null,
) {
    fun dto(agent: OpsAgentDto, workspace: WorkspaceTracker.WorkspaceInfo) = OpsSessionSummaryDto(
        sessionId, agent, title, updatedAtMs, state = state, detail = detail,
        workspaceId = workspace.workspaceId, repositoryId = workspace.repositoryId, workspaceName = workspace.name,
        changesKnown = changesKnown, hasChanges = hasChanges,
        cause = cause, checkpointRound = checkpointRound,
    )
}

internal data class OpsAgentLaunch(
    val workspace: File,
    val resumeSessionId: String?,
    val initialInput: String,
    val model: String?,
    val noPace: Boolean?,
    val paceMinSeconds: Double?,
    val paceMaxSeconds: Double?,
    val auto: Boolean,
    val indexSync: Boolean,
    val mode: OpsArcanaModeDto,
    val sandbox: Boolean = true,
    val runtimeId: String? = null,
    val ticket: TicketRun? = null,
    val generalHome: File? = null,
    val media: JsonObject? = null,
)

internal interface OpsAgentProcess {
    suspend fun input(text: String)
    suspend fun input(text: String, media: JsonObject): Unit = error("This agent cannot accept attachments")
    suspend fun selectModel(model: String): Unit = error("No live Arcana model selection is available")
    suspend fun interrupt()
    suspend fun stop()
}

internal interface OpsAgentAdapter {
    suspend fun list(workspace: File): List<OpsNativeSession>

    suspend fun launch(
        request: OpsAgentLaunch,
        output: suspend (OpsSessionChannelDto, String) -> Unit,
        structured: suspend (OpsStructuredEventDto) -> Unit,
        lifecycle: suspend (OpsSessionStateDto, String?, String?, Int?) -> Unit,
    ): OpsAgentProcess
}

private class ArcanaAgentAdapter(private val scope: CoroutineScope) : OpsAgentAdapter {
    private val json = Json { ignoreUnknownKeys = true }
    private val home = arcanaRepo
    private val entry get() = File(home, "arcana")

    override suspend fun list(workspace: File): List<OpsNativeSession> = withContext(Dispatchers.IO) {
        check(entry.canExecute()) { "Arcana is not installed at ${home.path}" }
        val process = ProcessBuilder(entry.absolutePath, "--path", workspace.path, "--list-sessions")
            .directory(home)
            .start()
        val stdout = process.inputStream.bufferedReader().readText()
        val stderr = process.errorStream.bufferedReader().readText()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Arcana session listing timed out")
        }
        check(process.exitValue() == 0) { stderr.ifBlank { "Arcana session listing failed" } }
        (json.parseToJsonElement(stdout.trim()) as? JsonArray).orEmpty().mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val id = value.text("session_id") ?: return@mapNotNull null
            OpsNativeSession(
                sessionId = id,
                title = value.text("title") ?: id,
                updatedAtMs = runCatching { Instant.parse(value.text("updated_at")).toEpochMilli() }.getOrDefault(0),
                detail = listOfNotNull(value.text("age"), value["rounds"]?.jsonPrimitive?.contentOrNull?.let { "$it rounds" }).joinToString(" · "),
                state = arcanaSessionState(value.text("status"), active = false),
                changesKnown = value.boolean("changes_known") == true,
                hasChanges = value.boolean("has_changes") == true,
                cause = value.sessionCause(),
                checkpointRound = value["checkpoint_round"]?.jsonPrimitive?.longOrNull?.toInt(),
                runtimeId = value.text("runtime_id"),
            )
        }
    }

    override suspend fun launch(
        request: OpsAgentLaunch,
        output: suspend (OpsSessionChannelDto, String) -> Unit,
        structured: suspend (OpsStructuredEventDto) -> Unit,
        lifecycle: suspend (OpsSessionStateDto, String?, String?, Int?) -> Unit,
    ): OpsAgentProcess = withContext(Dispatchers.IO) {
        check(entry.canExecute()) { "Arcana is not installed at ${home.path}" }
        val model = request.model?.let { wire ->
            requireNotNull(ArcanaModelOption.fromWire(wire)) { "Unsupported Arcana model: $wire" }
        }
        val args = buildList {
            add(entry.absolutePath)
            addAll(listOf("--path", request.workspace.path, if (request.auto) "--auto" else "--manual", "--stdio"))
            if (request.sandbox && request.mode != OpsArcanaModeDto.GENERAL && request.ticket == null) add("--sandbox")
            if (!request.indexSync) add("--no-index-sync")
            when (request.mode) {
                OpsArcanaModeDto.WORKSPACE -> Unit
                OpsArcanaModeDto.ISSUES -> add("--issues")
                OpsArcanaModeDto.GENERAL -> add("--general")
            }
            if (model != null) {
                addAll(listOf("--model", model.cliModel))
                model.apiEffort?.let { addAll(listOf("--api", "--thinking-effort", it)) }
            }
            if (model?.apiEffort == null) {
                if (request.noPace == true) add("--no-pace")
                request.paceMinSeconds?.let { addAll(listOf("--pace-min-seconds", it.toString())) }
                request.paceMaxSeconds?.let { addAll(listOf("--pace-max-seconds", it.toString())) }
            }
            request.resumeSessionId?.let { addAll(listOf("--resume-session", it)) }
            if (request.media != null) add("--query-stdio")
            else request.initialInput.takeIf(String::isNotBlank)?.let { addAll(listOf("--query", it)) }
        }
        val eventToken = UUID.randomUUID().toString().replace("-", "")
        val modelFile = model?.takeIf { request.ticket == null }?.let { Files.createTempDirectory("arcana-model-").resolve("model") }
        val process = try {
            ProcessBuilder(args)
                .directory(home)
                .apply {
                    environment()["PYTHONUNBUFFERED"] = "1"
                    environment()["ARCANA_EVENT_TOKEN"] = eventToken
                    request.runtimeId?.let { environment()["ARCANA_RUNTIME_ID"] = it }
                    request.generalHome?.let { environment()["ARCANA_GENERAL_HOME"] = it.absolutePath }
                    request.ticket?.let {
                        environment()["ARCANA_TICKET_ID"] = it.key
                        environment()["ARCANA_TICKET_ROOT"] = it.repo.root.absolutePath
                    }
                    modelFile?.let { environment()[modelFileEnv] = it.toString() }
                }
                .start()
        } catch (error: Exception) {
            modelFile?.let { runCatching { Files.deleteIfExists(it.parent) } }
            throw error
        }
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
        val stopped = AtomicBoolean()
        val stream = StreamProcess(process, writer, stopped, lifecycle, modelFile)
        val stdout = scope.launch { readCharacters(process.inputStream) { output(OpsSessionChannelDto.STDOUT, it) } }
        val stderr = scope.launch { readArcanaStderr(process.errorStream, eventToken, output, structured) }
        val resumeId = request.resumeSessionId
        scope.launch {
            val exit = withContext(Dispatchers.IO) { process.waitFor() }
            stream.closeModelFile()
            joinAll(stdout, stderr)
            lifecycle(
                if (stopped.get()) OpsSessionStateDto.STOPPED else if (exit == 0) OpsSessionStateDto.EXITED else OpsSessionStateDto.FAILED,
                resumeId,
                "Arcana exited with code $exit",
                exit,
            )
        }
        request.media?.let { stream.input(request.initialInput, it) }
        lifecycle(OpsSessionStateDto.RUNNING, request.resumeSessionId, "Arcana process attached", null)
        stream
    }
}

private class StreamProcess(
    private val process: Process,
    private val writer: BufferedWriter,
    private val stopped: AtomicBoolean,
    private val lifecycle: suspend (OpsSessionStateDto, String?, String?, Int?) -> Unit,
    private val modelFile: Path?,
) : OpsAgentProcess {
    private val writeLock = Mutex()

    override suspend fun input(text: String) = input(text, JsonObject(emptyMap()))

    override suspend fun input(text: String, media: JsonObject) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writer.write(buildJsonObject {
                put("type", "arcana.input.v1")
                put("text", text)
                if (media.isNotEmpty()) put("media", media)
            }.toString())
            writer.newLine()
            writer.flush()
        }
    }

    override suspend fun selectModel(model: String) = writeLock.withLock {
        val file = modelFile ?: error("No live Arcana model selection is available")
        check(process.isAlive) { "The Arcana process has exited" }
        withContext(Dispatchers.IO) {
            val pending = Files.createTempFile(file.parent, "selection-", ".tmp")
            try {
                Files.writeString(pending, model)
                Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
        }
        Unit
    }

    suspend fun closeModelFile() = writeLock.withLock {
        modelFile?.let { runCatching { Files.deleteIfExists(it); Files.deleteIfExists(it.parent) } }
    }

    override suspend fun interrupt() {
        val interrupted = withContext(Dispatchers.IO) {
            runCatching { ProcessBuilder("kill", "-INT", process.pid().toString()).start().waitFor() == 0 }.getOrDefault(false)
        }
        if (!interrupted) process.destroy()
        lifecycle(OpsSessionStateDto.INTERRUPTED, null, "Interrupt sent", null)
    }

    override suspend fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        withContext(Dispatchers.IO) {
            runCatching { writer.close() }
            runCatching { ProcessBuilder("kill", "-INT", process.pid().toString()).start().waitFor() }
            // Arcana's sandbox supervisor needs a bounded drain window to rescue its durable DB before deployment stops the service cgroup.
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }
}

internal class CodexAgentAdapter(
    private val scope: CoroutineScope,
    private val command: List<String> = listOf(System.getenv("CODEX_BIN") ?: "codex"),
) : OpsAgentAdapter {
    override suspend fun list(workspace: File): List<OpsNativeSession> {
        val stderr = StringBuilder()
        val client = CodexAppClient(scope, command, onStderr = { stderr.append(it) })
        return try {
            client.initialize()
            val result = client.request(
                "thread/list",
                buildJsonObject {
                    put("cwd", workspace.path)
                    put("limit", 50)
                    put("sortKey", "updated_at")
                    put("sortDirection", "desc")
                    put("sourceKinds", buildJsonArray {
                        listOf("cli", "vscode", "exec", "appServer", "subAgent", "subAgentReview", "subAgentCompact", "subAgentThreadSpawn", "subAgentOther", "unknown")
                            .forEach { add(JsonPrimitive(it)) }
                    })
                },
            )
            result["data"]?.jsonArray.orEmpty().mapNotNull { item ->
                val value = item as? JsonObject ?: return@mapNotNull null
                val id = value.text("id") ?: return@mapNotNull null
                OpsNativeSession(
                    sessionId = id,
                    title = value.text("name") ?: value.text("preview")?.lineSequence()?.firstOrNull()?.take(160) ?: id,
                    updatedAtMs = (value["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0) * 1_000,
                    detail = value.text("modelProvider") ?: "Codex",
                )
            }
        } catch (error: Throwable) {
            error(stderr.toString().trim().ifBlank { error.message ?: "Codex session listing failed" })
        } finally {
            client.close()
        }
    }

    override suspend fun launch(
        request: OpsAgentLaunch,
        output: suspend (OpsSessionChannelDto, String) -> Unit,
        structured: suspend (OpsStructuredEventDto) -> Unit,
        lifecycle: suspend (OpsSessionStateDto, String?, String?, Int?) -> Unit,
    ): OpsAgentProcess {
        val processRef = AtomicReference<CodexAgentProcess?>()
        val startupLock = Any()
        val startupMessages = ArrayDeque<CodexInboundMessage>()
        val protocolFailed = AtomicBoolean()
        lateinit var client: CodexAppClient
        suspend fun dispatch(message: CodexInboundMessage) {
            val process = synchronized(startupLock) {
                processRef.get() ?: run {
                    startupMessages.addLast(message)
                    null
                }
            }
            if (process != null) {
                if (message.request) process.request(message.message) else process.notification(message.message)
            }
        }
        client = CodexAppClient(
            scope = scope,
            command = command,
            onNotification = { dispatch(CodexInboundMessage(request = false, message = it)) },
            onRequest = { dispatch(CodexInboundMessage(request = true, message = it)) },
            onStderr = { output(OpsSessionChannelDto.STDERR, it) },
            onProtocolFailure = { message ->
                protocolFailed.set(true)
                lifecycle(OpsSessionStateDto.FAILED, processRef.get()?.threadId, message, null)
            },
            onExit = { code ->
                lifecycle(
                    if (protocolFailed.get() || code != 0) OpsSessionStateDto.FAILED else OpsSessionStateDto.EXITED,
                    processRef.get()?.threadId,
                    "Codex app-server exited with code $code",
                    code,
                )
            },
        )
        try {
            client.initialize()
            val method = if (request.resumeSessionId == null) "thread/start" else "thread/resume"
            val result = client.request(
                method,
                buildJsonObject {
                    put("cwd", request.workspace.path)
                    put("approvalPolicy", "on-request")
                    put("approvalsReviewer", "user")
                    put("sandbox", "workspace-write")
                    request.resumeSessionId?.let { put("threadId", it) }
                },
            )
            val threadId = result["thread"]?.jsonObject?.text("id") ?: error("Codex did not return a thread id")
            val history = request.resumeSessionId?.let {
                client.request("thread/read", buildJsonObject {
                    put("threadId", threadId)
                    put("includeTurns", true)
                })["thread"] as? JsonObject
            }
            history?.let { emitCodexHistory(it, structured) }
            val process = CodexAgentProcess(scope, client, threadId, output, structured, lifecycle)
            val buffered = synchronized(startupLock) {
                processRef.set(process)
                startupMessages.toList().also { startupMessages.clear() }
            }
            buffered.forEach { message ->
                if (message.request) process.request(message.message) else process.notification(message.message)
            }
            lifecycle(OpsSessionStateDto.READY, threadId, "Codex thread attached", null)
            request.initialInput.takeIf(String::isNotBlank)?.let { process.input(it) }
            return process
        } catch (error: Throwable) {
            client.close()
            throw error
        }
    }
}

private data class CodexInboundMessage(val request: Boolean, val message: JsonObject)

private suspend fun emitCodexHistory(
    thread: JsonObject,
    structured: suspend (OpsStructuredEventDto) -> Unit,
) {
    val threadId = thread.text("id") ?: return
    thread["turns"]?.jsonArray.orEmpty().forEach { turnElement ->
        val turn = turnElement as? JsonObject ?: return@forEach
        val turnId = turn.text("id") ?: return@forEach
        turn["items"]?.jsonArray.orEmpty().forEach { item ->
            structured(
                OpsStructuredEventDto(
                    type = "item/completed",
                    phase = "codex",
                    schema = "codex.app-server.v2",
                    payload = buildJsonObject {
                        put("threadId", threadId)
                        put("turnId", turnId)
                        put("turn_status", turn.text("status").orEmpty())
                        put("history", true)
                        put("item", item)
                    },
                ),
            )
        }
    }
}

internal class CodexAgentProcess(
    private val scope: CoroutineScope,
    private val client: CodexAppClient,
    val threadId: String,
    private val output: suspend (OpsSessionChannelDto, String) -> Unit,
    private val structured: suspend (OpsStructuredEventDto) -> Unit,
    private val lifecycle: suspend (OpsSessionStateDto, String?, String?, Int?) -> Unit,
) : OpsAgentProcess {
    private val turnCommandLock = Mutex()
    private val startingTurn = Any()
    private val activeTurn = AtomicReference<Any?>()
    private val pendingRequest = AtomicReference<CodexServerRequest?>()
    private val pendingTimeout = AtomicReference<Job?>()

    override suspend fun input(text: String) {
        val pending = pendingRequest.get()
        if (pending != null) {
            val response = pending.response(text)
            if (response == null) {
                output(OpsSessionChannelDto.STDERR, pending.invalidResponse(text))
                emitInputRequest(pending)
                return
            }
            if (!pendingRequest.compareAndSet(pending, null)) return
            pendingTimeout.getAndSet(null)?.cancel()
            try {
                client.respond(pending.id, response)
                structured(
                    OpsStructuredEventDto(
                        type = "input_resolved",
                        phase = "codex",
                        schema = "codex.app-server.v2",
                        payload = buildJsonObject {
                            put("request_id", pending.id)
                            put("method", pending.method)
                            put("response", response)
                        },
                    ),
                )
            } catch (error: Throwable) {
                pendingRequest.compareAndSet(null, pending)
                emitInputRequest(pending)
                throw error
            }
            return
        }
        val input = buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        turnCommandLock.withLock {
            val active = activeTurn.get() as? String
            if (active == null) check(activeTurn.compareAndSet(null, startingTurn))
            try {
                val result = client.request(
                    if (active == null) "turn/start" else "turn/steer",
                    buildJsonObject {
                        put("threadId", threadId)
                        put("input", input)
                        active?.let { put("expectedTurnId", it) }
                    },
                )
                if (active == null) {
                    val id = result["turn"]?.jsonObject?.text("id")
                    activeTurn.compareAndSet(startingTurn, id)
                }
            } catch (error: Throwable) {
                if (active == null) activeTurn.compareAndSet(startingTurn, null)
                throw error
            }
        }
    }

    override suspend fun interrupt() {
        turnCommandLock.withLock {
            val turn = activeTurn.get() as? String ?: return
            client.request("turn/interrupt", buildJsonObject { put("threadId", threadId); put("turnId", turn) })
            activeTurn.compareAndSet(turn, null)
        }
        lifecycle(OpsSessionStateDto.READY, threadId, "Codex turn interrupted", null)
    }

    override suspend fun stop() {
        client.close()
        lifecycle(OpsSessionStateDto.STOPPED, threadId, "Codex app-server stopped", null)
    }

    suspend fun notification(message: JsonObject) {
        val method = message.text("method") ?: return
        val params = message["params"] as? JsonObject ?: return
        structured(OpsStructuredEventDto(type = method, phase = "codex", schema = "codex.app-server.v2", payload = params))
        when (method) {
            "turn/started" -> {
                val id = params["turn"]?.jsonObject?.text("id")
                if (id != null) activeTurn.compareAndSet(startingTurn, id)
                lifecycle(OpsSessionStateDto.RUNNING, threadId, "Codex turn started", null)
            }
            "turn/completed" -> {
                val turn = params["turn"] as? JsonObject
                val id = turn?.text("id")
                val active = activeTurn.get()
                if (active == id) activeTurn.compareAndSet(active, null)
                val status = turn?.text("status")
                lifecycle(if (status == "failed") OpsSessionStateDto.FAILED else OpsSessionStateDto.READY, threadId, status?.let { "Codex turn $it" }, null)
            }
            "item/agentMessage/delta", "item/commandExecution/outputDelta" -> params.text("delta")?.let { output(OpsSessionChannelDto.STDOUT, it) }
            "error" -> {
                val error = params["error"] as? JsonObject
                output(OpsSessionChannelDto.STDERR, error?.text("message") ?: "Codex turn failed")
            }
        }
    }

    suspend fun request(message: JsonObject) {
        val request = CodexServerRequest.from(message) ?: run {
            client.respondError(message, "Malformed Codex server request")
            return
        }
        structured(OpsStructuredEventDto(type = request.method, phase = "codex", schema = "codex.app-server.v2", payload = request.params))
        if (!request.isInteractive) {
            client.respondError(message, "Codex request ${request.method} is not supported by this client")
            output(OpsSessionChannelDto.STDERR, "Unsupported Codex server request: ${request.method}\n")
            return
        }
        if (!pendingRequest.compareAndSet(null, request)) {
            client.respondError(message, "Another Codex input request is already pending")
            output(OpsSessionChannelDto.STDERR, "Codex input request rejected: another request is pending\n")
            return
        }
        emitInputRequest(request)
        request.autoResolutionMs?.takeIf { it > 0 }?.let { timeout ->
            pendingTimeout.set(scope.launch {
                delay(timeout)
                if (pendingRequest.compareAndSet(request, null)) {
                    runCatching { client.respond(request.id, request.timeoutResponse()) }
                    structured(
                        OpsStructuredEventDto(
                            type = "input_timeout",
                            phase = "codex",
                            schema = "codex.app-server.v2",
                            payload = buildJsonObject {
                                put("request_id", request.id)
                                put("method", request.method)
                                put("timeout_ms", timeout)
                            },
                        ),
                    )
                }
            })
        }
    }

    private suspend fun emitInputRequest(request: CodexServerRequest) = structured(
        OpsStructuredEventDto(
            type = "input_request",
            phase = "codex",
            schema = "trio.ops.codex-input.v1",
            payload = request.inputPayload(),
        ),
    )
}

private data class CodexServerRequest(
    val id: JsonElement,
    val method: String,
    val params: JsonObject,
) {
    val autoResolutionMs get() = params["autoResolutionMs"]?.jsonPrimitive?.longOrNull
    val isInteractive get() = method in interactiveMethods

    fun inputPayload() = buildJsonObject {
        put("kind", if (method == "item/tool/requestUserInput") "codex_user_input" else "codex_approval")
        put("prompt", prompt())
        put("request_id", id)
        put("method", method)
        put("allow_empty", false)
        options()?.let { put("options", it) }
    }

    fun response(text: String): JsonObject? {
        val input = text.trim()
        return when (method) {
            "item/commandExecution/requestApproval", "item/fileChange/requestApproval" -> approval(input)?.let { decision ->
                buildJsonObject { put("decision", decision) }
            }
            "item/permissions/requestApproval" -> permissionResponse(input)
            "item/tool/requestUserInput" -> userInputResponse(input)
            "mcpServer/elicitation/request" -> input.lowercase().takeIf { it in setOf("accept", "decline", "cancel") }?.let { action ->
                buildJsonObject { put("action", action) }
            }
            else -> null
        }
    }

    fun timeoutResponse() = when (method) {
        "item/tool/requestUserInput" -> buildJsonObject { put("answers", buildJsonObject {}) }
        "mcpServer/elicitation/request" -> buildJsonObject { put("action", "cancel") }
        "item/permissions/requestApproval" -> buildJsonObject { put("permissions", buildJsonObject {}) }
        else -> buildJsonObject { put("decision", "cancel") }
    }

    fun invalidResponse(text: String) = "${prompt()} Reply ${expectedResponse()} (received ${text.trim().ifBlank { "empty" }}).\n"

    private fun prompt(): String = when (method) {
        "item/commandExecution/requestApproval" -> listOfNotNull(
            "Approve command",
            params.text("command"),
            params.text("reason"),
        ).joinToString(" · ")
        "item/fileChange/requestApproval" -> listOfNotNull("Approve file changes", params.text("reason")).joinToString(" · ")
        "item/permissions/requestApproval" -> listOfNotNull("Approve additional permissions", params.text("reason")).joinToString(" · ")
        "item/tool/requestUserInput" -> params["questions"]?.jsonArray?.joinToString(" · ") { question ->
            (question as? JsonObject)?.let { "${it.text("header")}: ${it.text("question")}" }.orEmpty()
        }.orEmpty().ifBlank { "Codex needs input" }
        "mcpServer/elicitation/request" -> "MCP ${params.text("serverName").orEmpty().ifBlank { "server" }} needs a response"
        else -> "Codex needs a response"
    }

    private fun expectedResponse() = when (method) {
        "item/tool/requestUserInput" -> "with an answer${if ((params["questions"] as? JsonArray)?.size == 1) "" else " JSON object keyed by question id"}"
        "mcpServer/elicitation/request" -> "accept, decline, or cancel"
        else -> "accept, acceptForSession, decline, or cancel"
    }

    private fun options(): JsonElement? = when (method) {
        "item/tool/requestUserInput" -> params["questions"]
        "mcpServer/elicitation/request" -> buildJsonArray { listOf("accept", "decline", "cancel").forEach { add(JsonPrimitive(it)) } }
        else -> buildJsonArray { listOf("accept", "acceptForSession", "decline", "cancel").forEach { add(JsonPrimitive(it)) } }
    }

    private fun approval(input: String) = input.lowercase().let {
        when (it) {
            "accept", "allow", "yes" -> "accept"
            "acceptforsession", "accept_for_session", "always" -> "acceptForSession"
            "decline", "deny", "no" -> "decline"
            "cancel" -> "cancel"
            else -> null
        }
    }

    private fun permissionResponse(input: String): JsonObject? = when (approval(input)) {
        "accept", "acceptForSession" -> buildJsonObject {
            put("permissions", params["permissions"] ?: buildJsonObject {})
            put("scope", if (approval(input) == "acceptForSession") "session" else "turn")
        }
        "decline", "cancel" -> buildJsonObject { put("permissions", buildJsonObject {}) }
        else -> null
    }

    private fun userInputResponse(input: String): JsonObject? {
        val questions = params["questions"] as? JsonArray ?: return null
        if (questions.size == 1) {
            val id = (questions.single() as? JsonObject)?.text("id") ?: return null
            return buildJsonObject {
                put("answers", buildJsonObject {
                    put(id, buildJsonObject { put("answers", buildJsonArray { add(JsonPrimitive(input)) }) })
                })
            }
        }
        val answers = runCatching { Json.parseToJsonElement(input).jsonObject }.getOrNull() ?: return null
        return buildJsonObject {
            put("answers", buildJsonObject {
                answers.forEach { (id, value) ->
                    val values = value as? JsonArray ?: return null
                    put(id, buildJsonObject { put("answers", values) })
                }
            })
        }
    }

    companion object {
        private val interactiveMethods = setOf(
            "item/commandExecution/requestApproval",
            "item/fileChange/requestApproval",
            "item/permissions/requestApproval",
            "item/tool/requestUserInput",
            "mcpServer/elicitation/request",
        )

        fun from(message: JsonObject): CodexServerRequest? {
            val id = message["id"] ?: return null
            val method = message.text("method") ?: return null
            val params = message["params"] as? JsonObject ?: return null
            return CodexServerRequest(id, method, params)
        }
    }
}

internal class CodexAppClient(
    scope: CoroutineScope,
    command: List<String> = listOf(System.getenv("CODEX_BIN") ?: "codex"),
    private val onNotification: suspend (JsonObject) -> Unit = {},
    private val onRequest: suspend (JsonObject) -> Unit = {},
    private val onStderr: suspend (String) -> Unit = {},
    private val onProtocolFailure: suspend (String) -> Unit = {},
    private val onExit: suspend (Int) -> Unit = {},
    private val process: Process = ProcessBuilder(command + listOf("app-server", "--stdio")).start(),
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
    private val writeLock = Mutex()
    private val requestIds = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val closed = AtomicBoolean()
    private val protocolFailed = AtomicBoolean()
    private val stdoutJob: Job
    private val stderrJob: Job

    init {
        stdoutJob = scope.launch {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val message = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                    if (message == null) {
                        failProtocol("Invalid Codex protocol output")
                    } else {
                        val id = message["id"]?.jsonPrimitive?.longOrNull
                        when {
                            message["method"] != null && message["id"] != null -> onRequest(message)
                            id != null -> pending.remove(id)?.complete(message)
                            else -> onNotification(message)
                        }
                    }
                }
            }
        }
        stderrJob = scope.launch { readCharacters(process.errorStream, onStderr) }
        scope.launch {
            val exit = withContext(Dispatchers.IO) { process.waitFor() }
            val failure = IllegalStateException("Codex app-server exited with code $exit")
            pending.values.forEach { it.completeExceptionally(failure) }
            pending.clear()
            joinAll(stdoutJob, stderrJob)
            if (!closed.get()) onExit(exit)
        }
    }

    suspend fun initialize() {
        request(
            "initialize",
            buildJsonObject {
                put("clientInfo", buildJsonObject {
                    put("name", "trio_ops_cockpit")
                    put("title", "Trio Ops Cockpit")
                    put("version", "0.1.0")
                })
            },
        )
        notify("initialized")
    }

    suspend fun request(method: String, params: JsonObject): JsonObject {
        val id = requestIds.incrementAndGet()
        val response = CompletableDeferred<JsonObject>()
        pending[id] = response
        send(buildJsonObject { put("method", method); put("id", id); put("params", params) })
        val message = try {
            withTimeout(20_000) { response.await() }
        } finally {
            pending.remove(id)
        }
        message["error"]?.jsonObject?.let { error(it.text("message") ?: "$method failed") }
        return message["result"] as? JsonObject ?: buildJsonObject {}
    }

    private suspend fun notify(method: String) = send(buildJsonObject { put("method", method); put("params", buildJsonObject {}) })

    suspend fun respond(id: JsonElement, result: JsonObject) = send(buildJsonObject { put("id", id); put("result", result) })

    suspend fun respondError(message: JsonObject, detail: String) {
        val id = message["id"] ?: return
        send(buildJsonObject {
            put("id", id)
            put("error", buildJsonObject {
                put("code", -32602)
                put("message", detail)
            })
        })
    }

    private suspend fun send(message: JsonObject) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writer.write(message.toString())
            writer.newLine()
            writer.flush()
        }
    }

    private suspend fun failProtocol(message: String) {
        if (!protocolFailed.compareAndSet(false, true)) return
        val failure = IllegalStateException(message)
        pending.values.forEach { it.completeExceptionally(failure) }
        pending.clear()
        onProtocolFailure(message)
        runCatching { writer.close() }
        runCatching { process.destroy() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { writer.close() }
        process.destroy()
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

private suspend fun readCharacters(stream: InputStream, emit: suspend (String) -> Unit) = withContext(Dispatchers.IO) {
    InputStreamReader(stream, StandardCharsets.UTF_8).use { reader ->
        val buffer = CharArray(2_048)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            emit(String(buffer, 0, read))
        }
    }
}

internal suspend fun readArcanaStderr(
    stream: InputStream,
    token: String,
    output: suspend (OpsSessionChannelDto, String) -> Unit,
    structured: suspend (OpsStructuredEventDto) -> Unit,
) = withContext(Dispatchers.IO) {
    val prefix = "$arcanaEventPrefix:$token:"
    val decoder = ArcanaEventDecoder()
    InputStreamReader(stream, StandardCharsets.UTF_8).use { reader ->
        val buffer = CharArray(2_048)
        val line = StringBuilder()
        suspend fun flush(complete: Boolean) {
            if (line.isEmpty()) return
            val exact = line.toString()
            val candidate = if (complete) exact.dropLast(1) else exact
            if (!candidate.startsWith(prefix)) {
                output(OpsSessionChannelDto.STDERR, exact)
            } else {
                runCatching { decoder.accept(candidate.removePrefix(prefix)) }
                    .onFailure { output(OpsSessionChannelDto.STDERR, exact) }
                    .getOrNull()
                    ?.let { structured(it) }
            }
            line.clear()
        }
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            repeat(read) { index ->
                line.append(buffer[index])
                if (buffer[index] == '\n') flush(complete = true)
            }
        }
        flush(complete = false)
        decoder.incomplete().forEach { output(OpsSessionChannelDto.STDERR, "$it\n") }
    }
}

internal class ArcanaEventDecoder {
    private data class Pending(val total: Int, val digest: String, val chunks: MutableMap<Int, String> = mutableMapOf())
    private val json = Json { ignoreUnknownKeys = true }
    private val pending = LinkedHashMap<String, Pending>()

    fun accept(frame: String): OpsStructuredEventDto? {
        val parts = frame.split(':', limit = 4)
        require(parts.size == 4) { "invalid envelope" }
        val id = parts[0].takeIf { it.length == 32 && it.all(Char::isHexDigit) } ?: error("invalid event id")
        val position = parts[1].split('/', limit = 2)
        val index = position.getOrNull(0)?.toIntOrNull() ?: error("invalid chunk index")
        val total = position.getOrNull(1)?.toIntOrNull() ?: error("invalid chunk total")
        require(index in 1..total && total in 1..4_096) { "invalid chunk bounds" }
        val digest = parts[2].takeIf { it.length == 16 && it.all(Char::isHexDigit) } ?: error("invalid checksum")
        val event = pending.getOrPut(id) {
            require(pending.size < 64) { "too many pending events" }
            Pending(total, digest)
        }
        require(event.total == total && event.digest == digest) { "inconsistent chunks" }
        event.chunks[index]?.let { require(it == parts[3]) { "conflicting duplicate chunk" } }
        event.chunks[index] = parts[3]
        if (event.chunks.size != total) return null
        pending.remove(id)
        val raw = Base64.getDecoder().decode((1..total).joinToString("") { event.chunks.getValue(it) })
        val actual = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }.take(16)
        require(actual == digest) { "checksum mismatch" }
        return json.decodeFromString(raw.toString(StandardCharsets.UTF_8))
    }

    fun incomplete() = pending.map { (id, event) ->
        "Arcana event $id truncated (${event.chunks.size}/${event.total} chunks)"
    }.also { pending.clear() }
}

private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

private fun JsonObject.boolean(key: String) = this[key]?.jsonPrimitive?.booleanOrNull

private fun OpsStructuredEventDto.startsOperation() = when (type) {
    "phase" -> payload.text("state") == "started"
    "telemetry" -> payload.text("kind") == "transport" && payload.text("status") == "started"
    "command" -> payload.text("status") == "started"
    else -> false
}

private fun OpsSessionCauseDto?.withCheckpoint(checkpoint: OpsSessionCauseDto?): OpsSessionCauseDto? {
    if (checkpoint == null) return this
    return checkpoint.copy(
        phase = checkpoint.phase ?: this?.phase,
        round = checkpoint.round ?: this?.round,
        exitCode = checkpoint.exitCode ?: this?.exitCode,
        trigger = checkpoint.trigger ?: this?.trigger?.takeIf { checkpoint.source == "process" },
        deploymentRevision = checkpoint.deploymentRevision ?: this?.deploymentRevision?.takeIf { checkpoint.source == "process" },
    )
}

internal fun arcanaSessionState(status: String?, active: Boolean) = when (status) {
    "awaiting_acceptance" -> OpsSessionStateDto.AWAITING_ACCEPTANCE
    "concluded" -> OpsSessionStateDto.CONCLUDED
    "interrupted" -> OpsSessionStateDto.INTERRUPTED
    "failed" -> OpsSessionStateDto.FAILED
    else -> if (active) OpsSessionStateDto.RUNNING else OpsSessionStateDto.ONGOING
}

private fun OpsSessionCommandDto.error(text: String) = OpsSessionEventDto(
    requestId = requestId,
    kind = OpsSessionEventKindDto.ERROR,
    runtimeId = runtimeId,
    sessionId = sessionId,
    workspaceId = workspaceId,
    agent = agent,
    channel = OpsSessionChannelDto.SYSTEM,
    text = text,
)

private fun Throwable.safeSessionMessage() = message?.lineSequence()?.firstOrNull()?.take(500)?.ifBlank { null } ?: "Session command failed"
