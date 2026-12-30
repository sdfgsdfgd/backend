package net.sdfgsdfg

import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.channel.epoll.EpollDomainSocketChannel
import io.grpc.netty.shaded.io.netty.channel.epoll.EpollEventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.unix.DomainSocketAddress
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.log
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.util.reflect.TypeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.sdfgsdfg.data.model.AskReplyDto
import net.sdfgsdfg.data.model.AskRequestDto
import net.sdfgsdfg.data.model.ModelAuditResultDto
import net.sdfgsdfg.data.model.OpsPacingProfileDto
import net.sdfgsdfg.data.model.OpsPacingRangeDto
import net.sdfgsdfg.data.model.SelfTestCaseDto
import net.sdfgsdfg.data.model.SelfTestRequestDto
import net.sdfgsdfg.data.model.SelfTestResultDto
import net.sdfgsdfg.data.model.OpsVoiceDto
import net.sdfgsdfg.data.model.VOICE_CLIP_SECONDS
import net.sdfgsdfg.data.model.VOICE_BYTES_PER_SECOND
import net.sdfgsdfg.data.model.VOICE_PASSAGE_BYTES
import rpc.BotOuterClass.AudioFrame
import rpc.BotGrpcKt
import rpc.BotOuterClass.AskRequest
import rpc.BotOuterClass.PacingRequest
import rpc.BotOuterClass.SelfTestRequest
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds


/* ---------- single gRPC channel reused by all requests ---------- */

// ---
// todo: remove, if below channel works on both platforms TODO: Test on OSX for debugging [ WIP ] & Linux for prod [ Done ]
//private val channel_old = ManagedChannelBuilder
//    .forAddress("localhost", 1453)
//    .usePlaintext()
//    .build()
// ---

// Reuse the same JSON shape the ContentNegotiation plugin uses
private val heartbeatJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val selfTestResultFile = File(resolveLogDir(), "server-py-selftest.json")
private val webhookRuntimeLockFile = File(resolveLogDir(), "webhook-runtime.lock")
private val webhookRuntimeMutex = Mutex()
internal val zenAutofixStatusFile = File("/home/x/Desktop/py/server_py/artifacts/zen/autofix-status.json")
internal val browserSelfTestProgressFile = File(zenAutofixStatusFile.parentFile.parentFile, "selftest/server-py-selftest-progress.json")
private val selfTestWorkflowPattern = Regex("https://github\\.com/sdfgsdfgd/(server_py|backend)/actions/runs/([0-9]{1,20})")
private const val LIVE_SELFTEST_BUDGET_MINUTES = 30L
private val zenRunIdPattern = Regex("autofix-\\d{8}-\\d{6}")
private const val ASK_JOB_RESULT_TTL_MS = 24L * 60 * 60 * 1000
private const val ASK_JOB_RUNNING_TTL_MS = 2L * 60 * 60 * 1000
private const val ARCANA_RPC_ID_HEADER = "X-Arcana-Rpc-Id"
private const val SERVER_PY_ERROR_KIND_TRAILER = "server-py-error-kind"
private val serverPyErrorKindKey = Metadata.Key.of(SERVER_PY_ERROR_KIND_TRAILER, Metadata.ASCII_STRING_MARSHALLER)
private val serverPyErrorKindPattern = Regex("[a-z][a-z0-9_]{0,63}")

internal fun grpcAskFailure(error: StatusException): Pair<HttpStatusCode, String> {
    val kind = error.trailers
        ?.get(serverPyErrorKindKey)
        ?.takeIf(serverPyErrorKindPattern::matches)

    if (kind != null && error.status.code == Status.Code.UNAVAILABLE) {
        return HttpStatusCode.ServiceUnavailable to kind
    }

    return when (error.status.code) {
        Status.Code.DEADLINE_EXCEEDED -> HttpStatusCode.GatewayTimeout to "timeout"
        Status.Code.UNAVAILABLE       -> HttpStatusCode.BadGateway to "unavailable"
        Status.Code.CANCELLED         -> HttpStatusCode.BadRequest to "cancelled"
        else                          -> HttpStatusCode.BadGateway to "grpc_error"
    }
}

/** One process bridge; request-id jobs remain claimable after an HTTP writer disconnects. */
internal class ServerPyBridge : AutoCloseable {
    private val linuxGroup = if (System.getProperty("os.name").contains("Linux", ignoreCase = true)) EpollEventLoopGroup() else null
    private val channel: ManagedChannel = linuxGroup?.let { group ->
        NettyChannelBuilder
            .forAddress(DomainSocketAddress("/tmp/server_py/server_py.sock"))
            .eventLoopGroup(group)
            .channelType(EpollDomainSocketChannel::class.java)
            .usePlaintext()
            .build()
    } ?: NettyChannelBuilder
        .forAddress("127.0.0.1", 1453)
        .usePlaintext()
        .build()
    internal val botStub = BotGrpcKt.BotCoroutineStub(channel)
    internal val askJobScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    internal val askJobs = ConcurrentHashMap<String, AskJob>()
    private val closed = AtomicBoolean()

    internal data class AskJob(
        val rpcId: String,
        val backendId: String,
        val startedAtMs: Long,
        val deferred: Deferred<AskJobResult>,
    ) {
        @Volatile
        var completedAtMs: Long? = null
    }

    internal data class AskJobResult(
        val status: HttpStatusCode,
        val payload: String,
        val textChars: Int = 0,
    )

    internal suspend fun voice(request: OpsVoiceDto): OpsVoiceDto {
        require(request.pcm16.isEmpty() != request.text.isBlank()) { "Supply one clip or passage" }
        val frame = AudioFrame.newBuilder()
        if (request.pcm16.isNotEmpty()) {
            val bytes = Base64.decode(request.pcm16)
            require(bytes.size in 3200..VOICE_BYTES_PER_SECOND * VOICE_CLIP_SECONDS && bytes.size % 2 == 0)
            frame.pcm16 = com.google.protobuf.ByteString.copyFrom(bytes)
        } else {
            require(request.text.encodeToByteArray().size <= VOICE_PASSAGE_BYTES)
            frame.readAloud = request.text
        }
        val pcm = java.io.ByteArrayOutputStream()
        var transcript = ""
        botStub.withDeadlineAfter(240, TimeUnit.SECONDS).audioChat(flow { emit(frame.build()) }).collect { reply ->
            if (reply.hasTranscript()) transcript = reply.transcript
            if (reply.hasPcm16()) reply.pcm16.writeTo(pcm)
            require(pcm.size() <= VOICE_BYTES_PER_SECOND * 240)
        }
        check(if (request.text.isBlank()) transcript.isNotBlank() else pcm.size() > 0)
        return OpsVoiceDto(Base64.encode(pcm.toByteArray()), transcript)
    }

    internal suspend fun pacingProfile(): OpsPacingProfileDto = botStub
        .getPacing(PacingRequest.getDefaultInstance())
        .let { profile ->
            OpsPacingProfileDto(
                profile.rangesList.map { range ->
                    OpsPacingRangeDto(range.provider, range.minSeconds, range.maxSeconds)
                },
            )
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        askJobScope.cancel()
        askJobs.clear()
        try {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        } finally {
            linuxGroup?.shutdownGracefully()?.awaitUninterruptibly(5, TimeUnit.SECONDS)
        }
    }
}

private fun cleanRpcId(value: String?): String? =
    value?.trim()?.take(96)?.takeIf { it.isNotBlank() && it.all { ch -> ch.isLetterOrDigit() || ch in "._-" } }

private fun statusPayload(status: String, rpcId: String): String =
    heartbeatJson.encodeToString(mapOf("status" to status, "request_id" to rpcId))

private fun ServerPyBridge.pruneAskJobs() {
    val now = System.currentTimeMillis()
    askJobs.entries.removeIf { entry ->
        val job = entry.value
        val completedAt = job.completedAtMs
        (completedAt != null && now - completedAt > ASK_JOB_RESULT_TTL_MS) ||
            (completedAt == null && now - job.startedAtMs > ASK_JOB_RUNNING_TTL_MS)
    }
}

private fun ServerPyBridge.startAskJob(
    rpcId: String,
    backendId: String,
    req: AskRequest,
    wantTts: Boolean,
    log: org.slf4j.Logger,
): ServerPyBridge.AskJob {
    val startedAtMs = System.currentTimeMillis()
    val startedAtNs = System.nanoTime()
    fun elapsedMs() = (System.nanoTime() - startedAtNs) / 1_000_000
    val deferred = askJobScope.async {
        try {
            log.info("[gRPC][$backendId][$rpcId] job started")
            val reply = botStub.ask(req)
            log.info("[gRPC][$backendId][$rpcId] grpc completed elapsed_ms=${elapsedMs()} text_chars=${reply.text.length}")
            val payload = heartbeatJson.encodeToString(
                AskReplyDto(
                    text = reply.text,
                    ttsMp3 = if (wantTts) Base64.Default.encode(reply.ttsMp3.toByteArray()) else null
                )
            )
            log.info("[gRPC][$backendId][$rpcId] job result ready elapsed_ms=${elapsedMs()} bytes=${payload.toByteArray().size}")
            ServerPyBridge.AskJobResult(HttpStatusCode.OK, payload, reply.text.length)
        } catch (err: StatusException) {
            val (status, code) = grpcAskFailure(err)
            val payload = heartbeatJson.encodeToString(
                mapOf(
                    "error" to code,
                    "detail" to (err.status.description ?: "gRPC ${err.status.code}"),
                    "status" to err.status.code.name,
                )
            )
            log.warn("[gRPC][$backendId][$rpcId] job grpc failed status=${err.status.code} error=$code elapsed_ms=${elapsedMs()} desc=${err.status.description}")
            ServerPyBridge.AskJobResult(status, payload)
        } catch (err: Throwable) {
            val payload = heartbeatJson.encodeToString(
                mapOf(
                    "error" to "proxy_error",
                    "detail" to (err.message ?: "unknown")
                )
            )
            log.error("[gRPC][$backendId][$rpcId] job failed elapsed_ms=${elapsedMs()}", err)
            ServerPyBridge.AskJobResult(HttpStatusCode.BadGateway, payload)
        }
    }
    val job = ServerPyBridge.AskJob(rpcId, backendId, startedAtMs, deferred)
    deferred.invokeOnCompletion { cause ->
        job.completedAtMs = System.currentTimeMillis()
        if (cause == null) {
            log.info("[gRPC][$backendId][$rpcId] job completed elapsed_ms=${elapsedMs()}")
        } else {
            log.warn("[gRPC][$backendId][$rpcId] job ended with coroutine cause=${cause::class.qualifiedName}: ${cause.message}")
        }
    }
    return job
}

/*
 * ---------- REST → gRPC unary bridge ----------
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun ApplicationCall.respondWithHeartbeat(contentType: ContentType, heartbeat: String, payloads: Flow<String>) {
    val label = "[gRPC][${response.headers["X-Backend-Ask-Id"] ?: "stream"}][${response.headers[ARCANA_RPC_ID_HEADER] ?: request.path()}]"
    val startedAt = System.nanoTime()
    fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
    respondTextWriter(contentType) {
        coroutineScope {
            val chunks = payloads.produceIn(this)
            var heartbeats = 0
            try {
                var frame: String? = heartbeat
                while (frame != null) {
                    val kind = if (frame == heartbeat) "heartbeat#${++heartbeats}" else "payload"
                    application.log.info("$label $kind write elapsed_ms=${elapsedMs()} bytes=${frame.toByteArray().size}")
                    write(frame)
                    flush()
                    application.log.info("$label $kind flushed elapsed_ms=${elapsedMs()}")
                    frame = select {
                        chunks.onReceiveCatching { result ->
                            result.exceptionOrNull()?.let { throw it }
                            result.getOrNull()
                        }
                        onTimeout(20.seconds) { heartbeat }
                    }
                }
            } catch (cancelled: CancellationException) {
                application.log.warn("$label writer cancelled elapsed_ms=${elapsedMs()} heartbeats=$heartbeats cause=${cancelled.message}")
                throw cancelled
            } catch (failure: Throwable) {
                application.log.error("$label writer failed elapsed_ms=${elapsedMs()} heartbeats=$heartbeats", failure)
                throw failure
            } finally {
                chunks.cancel()
                application.log.info("$label writer finished elapsed_ms=${elapsedMs()} heartbeats=$heartbeats")
            }
        }
    }
}

internal fun Route.grpc(serverPyBridge: ServerPyBridge, opsSocketHub: OpsSocketHub) {
    get("/api/ask/result/{id}") {
        serverPyBridge.pruneAskJobs()
        val rpcId = cleanRpcId(call.parameters["id"])
        if (rpcId == null) {
            call.respondText(statusPayload("bad_request", ""), ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@get
        }
        call.response.headers.append(ARCANA_RPC_ID_HEADER, rpcId)
        val job = serverPyBridge.askJobs[rpcId]
        if (job == null) {
            application.log.info("[gRPC][$rpcId] result claim unknown")
            call.respondText(statusPayload("unknown", rpcId), ContentType.Application.Json, HttpStatusCode.NotFound)
            return@get
        }
        call.response.headers.append("X-Backend-Ask-Id", job.backendId)
        if (!job.deferred.isCompleted) {
            application.log.info("[gRPC][${job.backendId}][$rpcId] result claim running")
            call.respondText(statusPayload("running", rpcId), ContentType.Application.Json, HttpStatusCode.Accepted)
            return@get
        }
        val result = job.deferred.await()
        application.log.info(
            "[gRPC][${job.backendId}][$rpcId] result claimed status=${result.status.value} " +
                "bytes=${result.payload.toByteArray().size} text_chars=${result.textChars}"
        )
        call.respondText(result.payload, ContentType.Application.Json, result.status)
    }

    post("/api/ask") {
        serverPyBridge.pruneAskJobs()
        val body = call.receive<AskRequestDto>()
        val requestId = "ask-${UUID.randomUUID().toString().take(8)}"
        val rpcId = cleanRpcId(body.requestId) ?: cleanRpcId(call.request.headers[ARCANA_RPC_ID_HEADER]) ?: "srv-${UUID.randomUUID()}"
        val startedAt = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
        val client = call.clientInfo()
        application.log.info(
            "[gRPC][$requestId][$rpcId] init POST /api/ask model=${body.model.orEmpty()} " +
                "new_chat=${body.newChat} want_tts=${body.wantTts} deepseek=${body.deepseek} " +
                "deepseek_search=${body.deepseekSearch} one_time=${body.oneTime} no_pace=${body.noPace} session_id=${body.sessionId.orEmpty()} " +
                "pace=${body.paceMinSeconds ?: 0}–${body.paceMaxSeconds ?: 0}s " +
                "end_session=${body.endSession} prompt_chars=${body.prompt.length} " +
                "client=${client.clientIp} remote=${client.remoteIp} cf=${call.request.headers["CF-Connecting-IP"].orEmpty()} " +
                "xff=${call.request.headers["X-Forwarded-For"].orEmpty()} ray=${call.request.headers["CF-Ray"].orEmpty()} " +
                "ua=${call.request.headers["User-Agent"].orEmpty()} " +
                "prompt=${body.prompt.take(30)}..."
        )
        val req = AskRequest.newBuilder()
            .setPrompt(body.prompt)
            .setModel(body.model.orEmpty())
            .setNewChat(body.newChat)
            .setWantTts(body.wantTts)
            .setDeepseek(body.deepseek)
            .setDeepseekSearch(body.deepseekSearch)
            .setOneTime(body.oneTime)
            .setNoPace(body.noPace)
            .setPaceMinSeconds(body.paceMinSeconds ?: 0.0)
            .setPaceMaxSeconds(body.paceMaxSeconds ?: 0.0)
            .setSessionId(body.sessionId.orEmpty())
            .setEndSession(body.endSession)
            .build()
        call.response.headers.append(ARCANA_RPC_ID_HEADER, rpcId)
        val job = serverPyBridge.askJobs.compute(rpcId) { _, existing ->
            if (existing != null) return@compute existing
            val turn = body.imageTicket?.let { ticket ->
                val files = opsSocketHub.takeAttachments(ticket) ?: return@compute null
                req.toBuilder().addAllAttachments(files).build()
            } ?: req
            serverPyBridge.startAskJob(rpcId, requestId, turn, body.wantTts, application.log)
        } ?: return@post call.respondText(
            """{"error":"attachment_missing","detail":"Upload expired. Reattach the files and send again."}""",
            ContentType.Application.Json, HttpStatusCode.Conflict,
        )
        call.response.headers.append("X-Backend-Ask-Id", job.backendId)
        try {
            call.respondWithHeartbeat(ContentType.Application.Json, " \n", flow {
                val result = job.deferred.await()
                application.log.info("[gRPC][$requestId][$rpcId] final payload ready elapsed_ms=${elapsedMs()} bytes=${result.payload.toByteArray().size} status=${result.status.value}")
                emit(result.payload)
            })
        } finally {
            application.log.info("[gRPC][$requestId][$rpcId] delivery finished elapsed_ms=${elapsedMs()} job_done=${job.deferred.isCompleted}")
        }
    }


    get("/api/ask/stream") {
        application.log.info("[gRPC] [init] streaming request")

        val prompt = call.request.queryParameters["q"] ?: return@get call.respond(HttpStatusCode.BadRequest, TypeInfo(String::class))
        val req = AskRequest.newBuilder().setPrompt(prompt).build()

        call.respondWithHeartbeat(ContentType.Text.EventStream, ": keep-alive\n\n", serverPyBridge.botStub.askStream(req).map { chunk ->
            application.log.info("[gRPC] streaming collected chunk --> ${chunk.text.take(14)}...${chunk.text.takeLast(14)}")
            chunk.text.lineSequence().joinToString("\n") { "data:$it" } + "\n\n"
        })

        application.log.info("[gRPC] < streaming ENDED >")
    }

    post("/api/selftest/run") {
        val body = call.receiveNullable<SelfTestRequestDto>()
        application.log.info("[gRPC] [selftest] POST /api/selftest/run prompt='${body?.prompt ?: "server_py default"}'")
        val workflowUrl = body?.workflowUrl?.takeIf { it.isNotBlank() }
        val headSha = body?.headSha?.takeIf { it.isNotBlank() }
        val req = SelfTestRequest.newBuilder()
            .setPrompt(body?.prompt?.takeIf { it.isNotBlank() }.orEmpty())
            .setExpectSubstr(body?.expectSubstr?.takeIf { it.isNotBlank() }.orEmpty())
            .setModel(body?.model.orEmpty())
            .setNewChat(body?.newChat ?: false)
            .setWorkflowUrl(workflowUrl.orEmpty())
            .setHeadSha(headSha.orEmpty())
            .setZenRunId(body?.zenRunId.orEmpty())
            .build()

        val maxReadyDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(40)
        val readyDeadline = minOf(body?.readyDeadlineAtMs ?: maxReadyDeadline, maxReadyDeadline)
        application.log.info("[gRPC] [selftest] waiting for webhook runtime lock path='${webhookRuntimeLockFile.absolutePath}'")
        try {
            withWebhookRuntimeLock(waitUntilMs = readyDeadline, onAcquired = { waitedMs ->
                application.log.info("[gRPC] [selftest] webhook runtime lock acquired waited_ms=$waitedMs")
            }) {
                recordSelfTestWorkflowStatus(
                    workflowUrl, headSha, phase = "running",
                    deadlineAtMs = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(LIVE_SELFTEST_BUDGET_MINUTES),
                )
                val result = runCatching {
                    serverPyBridge.botStub.withWaitForReady()
                        .withDeadlineAfter(LIVE_SELFTEST_BUDGET_MINUTES + 3, TimeUnit.MINUTES)
                        .selfTest(req)
                }
                val dto = result.fold(
                    onSuccess = {
                        SelfTestResultDto(
                            ok = it.ok,
                            textExcerpt = it.textExcerpt,
                            rawError = it.rawError.takeIf(String::isNotBlank),
                            latencyMs = it.latencyMs,
                            askLatencyMs = it.askLatencyMs,
                            auditLatencyMs = it.auditLatencyMs,
                            satisfiedExpectation = it.satisfiedExpectation,
                            retried = it.retried,
                            modelAudit = if (it.hasModelAudit()) it.modelAudit.let { audit ->
                                ModelAuditResultDto(audit.status, audit.unknownList, audit.discoveryErrorsList)
                            } else null,
                            zenRunId = it.zenRunId.takeIf(String::isNotBlank),
                            cases = it.casesList.map { case ->
                                SelfTestCaseDto(
                                    name = case.name,
                                    ok = case.ok,
                                    latencyMs = case.latencyMs,
                                    note = case.note.takeIf(String::isNotBlank)
                                )
                            },
                            workflowUrl = workflowUrl,
                            headSha = headSha,
                            timestampMs = System.currentTimeMillis()
                        )
                    },
                    onFailure = { err ->
                        application.log.error("[gRPC] [selftest] failed", err)
                        SelfTestResultDto(
                            ok = false,
                            textExcerpt = "",
                            rawError = err.message ?: err::class.simpleName,
                            latencyMs = 0.0,
                            satisfiedExpectation = false,
                            retried = false,
                            workflowUrl = workflowUrl,
                            headSha = headSha,
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                )

                val enriched = dto.withZenStatus()
                persistSelfTestResult(enriched, opsSocketHub)
                call.respond(enriched)
            }
        } catch (expired: SelfTestReadyTimeout) {
            val error = expired.message ?: "server_py selftest readiness deadline expired"
            recordSelfTestWorkflowStatus(workflowUrl, headSha, error = error)
            call.respond(SelfTestResultDto(
                ok = false, textExcerpt = "", rawError = error, workflowUrl = workflowUrl, headSha = headSha,
                zenRunId = body?.zenRunId, timestampMs = System.currentTimeMillis(),
            ))
        }
    }

    get("/api/selftest/status") {
        val id = call.request.queryParameters["zen_run_id"]
        if (id != null && !zenRunIdPattern.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, "Invalid Zen run id")
            return@get
        }
        val workflowUrl = call.request.queryParameters["workflow_url"]
        val saved = if (id != null || workflowUrl == null) loadLastSelfTestResult(id)
        else loadWorkflowSelfTestResult(workflowUrl)
        if (saved == null) {
            call.respond(HttpStatusCode.NoContent, "No self-test run recorded")
        } else {
            call.respond(saved.withZenStatus())
        }
    }
}

private fun persistSelfTestResult(result: SelfTestResultDto, opsSocketHub: OpsSocketHub) {
    runCatching {
        selfTestResultFile.writeText(heartbeatJson.encodeToString(result))
        writeWorkflowSelfTestResult(result)
        appendRunHistory(serverPySelfTestHistoryFile, result.toOpsSelfTestSummary().toRunSummary())
        opsSocketHub.broadcastSummary()
    }.onFailure {
        println("[gRPC] [selftest] failed to persist result: ${it.message}")
    }
}

private fun workflowSelfTestFile(url: String?): File? {
    val match = url?.let(selfTestWorkflowPattern::matchEntire) ?: return null
    val (repo, run) = match.destructured
    return File(selfTestResultFile.parentFile, "selftest-runs/$repo-$run.json")
}

private fun writeWorkflowSelfTestResult(result: SelfTestResultDto) {
    val target = workflowSelfTestFile(result.workflowUrl) ?: return
    runCatching {
        val parent = Files.createDirectories(target.parentFile.toPath())
        val staged = Files.createTempFile(parent, "selftest-", ".tmp")
        try {
            Files.writeString(staged, heartbeatJson.encodeToString(result))
            Files.move(staged, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
        if (result.phase == "waiting_for_revision" || result.phase == "waiting_for_browser") {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
            target.parentFile.listFiles()?.filter { it.extension == "json" && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }.onFailure { println("[gRPC] could not record workflow self-test status: ${it.message}") }
}

internal fun recordSelfTestWorkflowStatus(
    workflowUrl: String?, headSha: String?, phase: String? = null, deadlineAtMs: Long? = null, error: String? = null,
) = writeWorkflowSelfTestResult(SelfTestResultDto(
    ok = false, textExcerpt = "", workflowUrl = workflowUrl, headSha = headSha,
    phase = phase, deadlineAtMs = deadlineAtMs, rawError = error, timestampMs = System.currentTimeMillis(),
))

internal fun loadWorkflowSelfTestResult(workflowUrl: String): SelfTestResultDto? {
    val saved = workflowSelfTestFile(workflowUrl)?.let { file ->
        runCatching { heartbeatJson.decodeFromString<SelfTestResultDto>(file.readText()) }.getOrNull()
    } ?: return loadLastSelfTestResult()?.takeIf { it.workflowUrl == workflowUrl }
    if (saved.phase != "running") return saved
    val progress = runCatching {
        heartbeatJson.decodeFromString<SelfTestResultDto>(browserSelfTestProgressFile.readText())
    }.getOrNull()?.takeIf {
        it.workflowUrl == workflowUrl && it.phase != null && it.timestampMs >= saved.timestampMs
                && (saved.headSha == null || saved.headSha == it.headSha)
    }
    return progress ?: saved
}

private fun loadLastSelfTestResult(zenRunId: String? = null): SelfTestResultDto? {
    val latest = runCatching { heartbeatJson.decodeFromString<SelfTestResultDto>(selfTestResultFile.readText()) }.getOrNull()
    if (zenRunId == null) return latest
    val folder = File(zenAutofixStatusFile.parentFile, zenRunId.removePrefix("autofix-"))
    val repairHead = runCatching { heartbeatJson.parseToJsonElement(folder.resolve("status.json").readText()).jsonObject }
        .getOrNull()?.takeIf { it["run_id"]?.jsonPrimitive?.contentOrNull == zenRunId }
        ?.get("git")?.jsonObject?.get("repair_head")?.jsonPrimitive?.contentOrNull?.takeIf { it.matches(Regex("[0-9a-f]{40}")) }
    val receipt = folder.resolve(repairHead?.let { "verification-$it.json" } ?: "verification-selftest.json")
    return runCatching { heartbeatJson.decodeFromString<SelfTestResultDto>(receipt.readText()) }.getOrNull()
        ?.takeIf { it.zenRunId == zenRunId && (repairHead == null || it.headSha == repairHead) }
        ?: latest?.takeIf { it.zenRunId == zenRunId && (repairHead == null || it.headSha == repairHead) }
        ?: SelfTestResultDto(ok = false, textExcerpt = "", rawError = "Zen verification has not produced a result",
            zenRunId = zenRunId, timestampMs = System.currentTimeMillis())
}

private class SelfTestReadyTimeout : RuntimeException("server_py selftest timed out waiting for the runtime lock")

internal suspend fun <T> withWebhookRuntimeLock(
    onAcquired: (Long) -> Unit,
    waitUntilMs: Long? = null,
    block: suspend () -> T,
): T {
    val started = System.nanoTime()
    if (waitUntilMs == null) webhookRuntimeMutex.lock()
    else {
        while (!webhookRuntimeMutex.tryLock()) {
            if (System.currentTimeMillis() >= waitUntilMs) throw SelfTestReadyTimeout()
            delay(200)
        }
    }
    try {
        val file = withContext(Dispatchers.IO) {
            webhookRuntimeLockFile.parentFile?.mkdirs()
            RandomAccessFile(webhookRuntimeLockFile, "rw")
        }
        try {
            val lock = withContext(Dispatchers.IO) {
                if (waitUntilMs == null) file.channel.lock()
                else {
                    var candidate: java.nio.channels.FileLock? = null
                    while (candidate == null && System.currentTimeMillis() < waitUntilMs) {
                        candidate = file.channel.tryLock()
                        if (candidate == null) delay(200)
                    }
                    candidate ?: throw SelfTestReadyTimeout()
                }
            }
            try {
                onAcquired((System.nanoTime() - started) / 1_000_000)
                return block()
            } finally {
                withContext(Dispatchers.IO) { lock.release() }
            }
        } finally {
            withContext(Dispatchers.IO) { file.close() }
        }
    } finally {
        webhookRuntimeMutex.unlock()
    }
}

internal fun SelfTestResultDto.withZenStatus(): SelfTestResultDto {
    val id = zenRunId?.takeIf(zenRunIdPattern::matches) ?: return copy(zen = null)
    val latestZen = listOf(zenAutofixStatusFile, File(zenAutofixStatusFile.parentFile, "${id.removePrefix("autofix-")}/status.json"))
        .firstNotNullOfOrNull { file ->
            runCatching { heartbeatJson.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
                ?.takeIf { it["run_id"]?.jsonPrimitive?.contentOrNull == id }
        }
    return copy(zen = latestZen ?: zen?.takeIf { it["run_id"]?.jsonPrimitive?.contentOrNull == id })
}
