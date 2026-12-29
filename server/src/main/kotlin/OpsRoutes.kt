package net.sdfgsdfg

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.flow
import net.sdfgsdfg.data.model.OpsVoiceDto
import net.sdfgsdfg.data.model.VOICE_PATH
import net.sdfgsdfg.data.model.canRunSessions
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.request.host
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import net.sdfgsdfg.data.model.ARCANA_PYRAMID_RUN_LABEL
import net.sdfgsdfg.data.model.ArcanaIngestDto
import net.sdfgsdfg.data.model.FleetSnapshotDto
import net.sdfgsdfg.data.model.IssueEventChangeDto
import net.sdfgsdfg.data.model.IssueEventDto
import net.sdfgsdfg.data.model.IssueItemDto
import net.sdfgsdfg.data.model.IssueMutationRequestDto
import net.sdfgsdfg.data.model.IssueSummaryDto
import net.sdfgsdfg.data.model.IssueSourceSummaryDto
import net.sdfgsdfg.data.model.OPS_ISSUES_PATH
import net.sdfgsdfg.data.model.OPS_SUMMARY_PATH
import net.sdfgsdfg.data.model.OPS_VIEWER_PATH
import net.sdfgsdfg.data.model.OPS_WS_PATH
import net.sdfgsdfg.data.model.OpsHostSnapshotDto
import net.sdfgsdfg.data.model.OpsSignalDto
import net.sdfgsdfg.data.model.OpsStatusDto
import net.sdfgsdfg.data.model.OpsSummaryDto
import net.sdfgsdfg.data.model.OpsArtifactDto
import net.sdfgsdfg.data.model.OpsViewerDto
import net.sdfgsdfg.data.model.RepoHealthDto
import net.sdfgsdfg.data.model.SelfTestCaseSummaryDto
import net.sdfgsdfg.data.model.SelfTestResultDto
import net.sdfgsdfg.data.model.SelfTestSummaryDto
import net.sdfgsdfg.data.model.TestArtifactDto
import net.sdfgsdfg.data.model.TestCaseDto
import net.sdfgsdfg.data.model.TestRunSummaryDto
import net.sdfgsdfg.data.model.arcanaLayerArtifactName
import net.sdfgsdfg.data.model.arcanaTestLayerKeys
import net.sdfgsdfg.data.model.worstStatus
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

private val opsJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val fleetSnapshotFile = File(System.getenv("FLEET_SNAPSHOT_FILE") ?: "/run/backend-fleet/nodes.json")
private var rosterVersion: Triple<File, FileTime, Any?>? = null
private var rosterContents: FleetSnapshotDto? = null

@Synchronized
internal fun readFleetSnapshot(file: File = fleetSnapshotFile): FleetSnapshotDto? =
    runCatching {
        val stat = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val version = Triple(file, stat.lastModifiedTime(), stat.fileKey())
        if (version != rosterVersion) {
            rosterContents = opsJson.decodeFromString<FleetSnapshotDto>(file.readText())
            rosterVersion = version
        }
        rosterContents?.copy(stale = System.currentTimeMillis() - stat.lastModifiedTime().toMillis() > 40_000)
    }.getOrNull()

internal fun OpsSummaryDto.forViewer(viewer: OpsViewerDto) =
    if (viewer.role == "admin") this else copy(fleet = null, issueBoards = emptyList(),
        repos = repos.map { it.copy(issues = it.issues.withoutRunDetails()) })

internal fun IssueSummaryDto.withoutRunDetails() = copy(items = items.map { it.copy(runResult = null, runId = null, runModel = null) })

private val opsZoneId = ZoneId.of("Australia/Melbourne")
private val opsTimeFormatter = DateTimeFormatter
    .ofPattern("d MMM, h:mm a z", Locale.ENGLISH)
    .withZone(opsZoneId)
private val sessionDatePathFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneId.systemDefault())
private val psStartFormatter = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.ENGLISH)

private val defaultArcanaIngestFile = File(resolveLogDir(), "arcana-ingest.json")
private val serverPySelfTestFile = File(resolveLogDir(), "server-py-selftest.json")
private val defaultServerPyUnitFile = File(resolveLogDir(), "server-py-unit.json")
private val deployHistoryFile = File(resolveLogDir(), "deploy-history.jsonl")
private val defaultArcanaIngestHistoryFile = File(resolveLogDir(), "arcana-ingest-history.jsonl")
internal val serverPySelfTestHistoryFile = File(resolveLogDir(), "server-py-selftest-history.jsonl")
private val defaultServerPyUnitHistoryFile = File(resolveLogDir(), "server-py-unit-history.jsonl")
private val homeDir = File(System.getProperty("user.home"))
private val backendRepo = File(".").canonicalFile
private val serverPyRepo = homeDir.resolve("Desktop/py/server_py")
internal val arcanaRepo = File(System.getenv("ARCANA_HOME") ?: homeDir.resolve("Desktop/py/arcana").path)
private val serverPySocket = File("/tmp/server_py/server_py.sock")
private val backendFullSuiteUrl = "https://github.com/sdfgsdfgd/backend/actions/workflows/full-suite.yml"
private val serverPyLiveSelftestUrl = "https://github.com/sdfgsdfgd/server_py/actions/workflows/live-selftest.yml"
private const val backendDeployArtifactUrl = "/api/ops/artifacts/backend-deploy.json"
private const val backendUnitArtifactUrl = "/api/ops/artifacts/backend-unit.json"
private const val backendFullSuiteArtifactUrl = "/api/ops/artifacts/backend-full-suite.json"
private const val serverPySelfTestArtifactUrl = "/api/ops/artifacts/server-py-selftest.json"
private const val serverPyLiveE2eArtifactUrl = "/api/ops/artifacts/server-py-live-e2e.json"
private const val serverPyUnitArtifactUrl = "/api/ops/artifacts/server-py-unit.json"
private const val arcanaIngestArtifactUrl = "/api/ops/artifacts/arcana-ingest.json"
private val arcanaLayerArtifactNames = arcanaTestLayerKeys.map(::arcanaLayerArtifactName).toSet()
private val githubIssueCache = mutableMapOf<String, CachedIssueSummary>()
private const val githubIssueCacheMs = 5 * 60 * 1_000L
private val backendFullSuiteLock = Any()
private var backendFullSuiteCache: CachedTestRun? = null
private val backendFullSuiteArtifactLock = Any()
private var backendFullSuiteArtifactCache: CachedTestArtifact? = null
private const val githubWorkflowCacheMs = 10 * 60 * 1_000L
private const val localRuntimeLabel = "local"
// Preserve the pre-fleet display label for unconfigured clients. It is never an SSH route.
private val linuxRuntimeLabel = (System.getenv("FLEET_NODE_NAME") ?: System.getenv("FLEET_NODE_ID"))
    ?.let { "remote $it" } ?: "remote q"
private const val fleetPrimarySnapshot = "fleet:primary"
private val macSshTarget = System.getenv("OPS_MAC_SSH_TARGET")?.takeIf { it.isNotBlank() }
private const val peerSnapshotRefreshMs = 45_000L
private const val peerSnapshotFailBackoffMs = 45_000L
private const val peerSnapshotStaleMs = 150_000L
private const val activeProcessesLabel = "active"

private data class CachedIssueSummary(val expiresAtMs: Long, val summary: IssueSummaryDto)
private data class CachedPeerSnapshot(val url: String, val snapshot: OpsHostSnapshotDto?, val nextAttemptAtMs: Long, val misses: Int = 0)
private data class CachedTestRun(val expiresAtMs: Long, val run: TestRunSummaryDto)
private data class CachedTestArtifact(val expiresAtMs: Long, val artifact: TestArtifactDto)
private data class TestTotals(val tests: Int, val failures: Int, val errors: Int, val skipped: Int, val durationMs: Double, val coveragePct: Double? = null) {
    val passed: Int = (tests - failures - errors - skipped).coerceAtLeast(0)
    val status: OpsStatusDto = if (failures + errors > 0) OpsStatusDto.FAIL else OpsStatusDto.OK
    val detail: String = buildList {
        add("$passed/$tests passed")
        if (failures > 0) add("$failures failed")
        if (errors > 0) add("$errors errors")
        if (skipped > 0) add("$skipped skipped")
    }.joinToString(" · ")
}

private val peerSnapshotLock = Any()
private var peerSnapshotCache: CachedPeerSnapshot? = null

internal fun Route.opsRoutes(
    localPreview: Boolean = System.getenv("BACKEND_ENV") == "local",
    arcanaIngestTargetFile: File = defaultArcanaIngestFile,
    arcanaIngestHistoryFile: File = defaultArcanaIngestHistoryFile,
    selfTestArtifactFile: File = serverPySelfTestFile,
    selfTestHistoryFile: File = serverPySelfTestHistoryFile,
    serverPyUnitFile: File = defaultServerPyUnitFile,
    serverPyUnitHistoryFile: File = defaultServerPyUnitHistoryFile,
    deployHistorySourceFile: File = deployHistoryFile,
    githubIssues: ((String) -> IssueSummaryDto)? = null,
    backendFullSuite: (() -> TestRunSummaryDto)? = null,
    enablePeerSnapshots: Boolean = false,
    peerSnapshot: ((Boolean) -> OpsHostSnapshotDto?)? = null,
    resolveViewer: (suspend (ApplicationCall) -> OpsViewerDto)? = null,
    opsSocketHub: OpsSocketHub? = null,
    opsHttp: HttpClient? = null,
    workspaceCommands: OpsWorkspaceCommandHandler? = null,
    voiceBridge: ServerPyBridge? = null,
) {
    val http = opsHttp ?: HttpClient.newHttpClient()
    val socketHub = opsSocketHub ?: OpsSocketHub()
    val issueSource = githubIssues ?: { repo -> githubIssues(repo, http) }
    val fullSuiteSource = backendFullSuite ?: { backendFullSuiteRun(http) }
    val peerSource = peerSnapshot ?: { preview -> peerHostSnapshot(preview, http) }
    val viewer: suspend (ApplicationCall) -> OpsViewerDto = resolveViewer ?: { call -> call.opsViewer(http) }
    // Only standalone/test fallbacks close here; injected resources retain their runtime owner.
    if (opsHttp == null || opsSocketHub == null) application.monitor.subscribe(ApplicationStopped) {
        if (opsHttp == null) http.close()
        if (opsSocketHub == null) socketHub.close()
    }
    fun allowed(call: ApplicationCall): Boolean {
        val opsHost = call.request.host().substringBefore(':').lowercase() == "ops.sdfgsdfg.net"
        return opsHost || (localPreview && call.clientInfo().isLocal)
    }
    fun summary() = socketHub.withActiveRuns(opsSummary(
        localPreview,
        arcanaIngestTargetFile,
        arcanaIngestHistoryFile,
        selfTestArtifactFile,
        selfTestHistoryFile,
        serverPyUnitFile,
        serverPyUnitHistoryFile,
        deployHistorySourceFile,
        issueSource,
        fullSuiteSource,
        if (enablePeerSnapshots) peerSource(localPreview) else null,
        socketHub.clientCount,
    ))

    socketHub.configure(::summary, workspaceCommands ?: OpsWorkspaceService(http, primary = ::ownsFleet))
    if (!localPreview && opsSocketHub != null) socketHub.startIssueDispatch()
    opsGithubAuthRoutes(http, ::allowed)

    suspend fun ApplicationCall.respondJsonArtifact(file: File) {
        if (!allowed(this)) {
            respondText("Not Found", status = HttpStatusCode.NotFound)
            return
        }

        val artifact = file.takeIf { it.isFile }
        if (artifact == null) {
            respondText("Not Found", status = HttpStatusCode.NotFound)
        } else {
            response.headers.append(HttpHeaders.CacheControl, "no-store")
            respondText(artifact.readText(), ContentType.Application.Json)
        }
    }

    suspend fun ApplicationCall.respondTestArtifact(artifact: TestArtifactDto?) {
        if (!allowed(this) || artifact == null) {
            respondText("Not Found", status = HttpStatusCode.NotFound)
            return
        }
        response.headers.append(HttpHeaders.CacheControl, "no-store")
        respond(artifact)
    }

    // Browser UI uses /api/ops/ws as the primary transport; keep this as the canonical snapshot endpoint for fallback and diagnostics.
    get(OPS_SUMMARY_PATH) {
        if (!allowed(call)) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        val principal = viewer(call)
        call.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
        call.respond(withContext(Dispatchers.IO) { summary().forViewer(principal) })
    }

    get(OPS_VIEWER_PATH) {
        if (!allowed(call)) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        call.respond(viewer(call))
    }

    recoveringWebSocket(OPS_WS_PATH) {
        if (!allowed(call)) {
            close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Not Found"))
            return@recoveringWebSocket
        }
        socketHub.serve(this, OpsSocketPrincipal(viewer(call), call.opsGithubBearerToken()))
    }

    get("/api/ops/host-snapshot") {
        if (!call.clientInfo().isLocal) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        call.respond(hostSnapshot(localPreview))
    }

    post("/api/ops/ingest/arcana") {
        if (!call.clientInfo().isLocal) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@post
        }

        val ingest = runCatching {
            opsJson.decodeFromString<ArcanaIngestDto>(call.receiveText())
        }.getOrElse {
            call.respondText("Invalid Arcana ingest JSON", status = HttpStatusCode.BadRequest)
            return@post
        }.let {
            it.copy(timestampMs = it.timestampMs ?: System.currentTimeMillis())
        }

        withContext(Dispatchers.IO) {
            val body = opsJson.encodeToString(ingest)
            ingest.requestId?.takeIf(arcanaRequestId::matches)?.let {
                arcanaIngestTargetFile.resolveSibling("arcana-requests/$it.json").replaceJson(body)
            }
            val revision = ingest.stableArcanaRevision()
            if (revision != null) {
                arcanaIngestTargetFile.resolveSibling("arcana-revisions/$revision/stable.json").replaceJson(body)
            }
            if (revision == null || arcanaIngestTargetFile != defaultArcanaIngestFile ||
                !arcanaRepo.resolve(".git").exists() || adoptedArcanaHead() == revision) {
                arcanaIngestTargetFile.replaceJson(body)
            }
            appendRunHistory(arcanaIngestHistoryFile, ingest.toRunSummary())
        }
        socketHub.broadcastSummary()
        call.respondText("""{"ok":true}""", ContentType.Application.Json, HttpStatusCode.Accepted)
    }

    post(VOICE_PATH) {
        if (!allowed(call) || !viewer(call).canRunSessions()) {
            call.respondText("Voice requires an operator session", status = HttpStatusCode.Forbidden)
            return@post
        }
        val request = runCatching {
            val body = call.receiveText()
            require(body.length <= 2_570_000)
            opsJson.decodeFromString<OpsVoiceDto>(body)
        }.getOrElse {
            call.respondText("Invalid voice request", status = HttpStatusCode.BadRequest)
            return@post
        }
        call.respondWithHeartbeat(ContentType.Application.Json, " ", flow {
            val result = try {
                requireNotNull(voiceBridge).voice(request)
            } catch (error: io.grpc.StatusException) {
                OpsVoiceDto(error = error.status.description?.take(140) ?: "Voice request failed")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                OpsVoiceDto(error = "No voice result. Check the clip and retry.")
            }
            emit(opsJson.encodeToString(result))
        })
    }

    post(OPS_ISSUES_PATH) {
        if (!allowed(call)) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@post
        }
        val operator = viewer(call)
        if (!operator.canWriteIssues()) {
            call.respondText("Issue mutations require admin viewer", status = HttpStatusCode.Forbidden)
            return@post
        }

        val mutation = runCatching {
            opsJson.decodeFromString<IssueMutationRequestDto>(call.receiveText())
        }.getOrElse {
            call.respondText("Invalid issue mutation JSON", status = HttpStatusCode.BadRequest)
            return@post
        }
        runCatching {
            withContext(Dispatchers.IO) {
                when (mutation.op) {
                    "track" -> IssueRepository.configure(mutation.repo, operator.userId)
                    "automation" -> {
                        require(mutation.status in setOf("on", "off"))
                        IssueRepository.configure(mutation.repo, operator.userId, mutation.status == "on")
                    }
                    "run" -> socketHub.runTicket(operator, mutation)
                    "create", "update", "move", "archive", "restore" -> mutateArcanaIssue(mutation)
                    else -> error("Unknown issue operation")
                }
            }
        }.getOrElse {
            call.respondText(it.message ?: "Issue mutation failed", status = HttpStatusCode.BadRequest)
            return@post
        }
        socketHub.broadcastIssuePatch()
        call.respond(withContext(Dispatchers.IO) { summary().issuePatch() })
    }

    get(backendDeployArtifactUrl) {
        call.respondTestArtifact(runHistory(deployHistorySourceFile).firstOrNull()?.let(::deployGateArtifact))
    }

    get(backendUnitArtifactUrl) {
        call.respondTestArtifact(backendUnitArtifact())
    }

    get(backendFullSuiteArtifactUrl) {
        call.respondTestArtifact(withContext(Dispatchers.IO) { backendFullSuiteArtifact(http, fullSuiteSource) })
    }

    get(serverPySelfTestArtifactUrl) {
        // GitHub and operators consume this raw cross-repo contract; the dashboard uses the normalized sibling below.
        call.respondJsonArtifact(selfTestArtifactFile)
    }

    get(serverPyLiveE2eArtifactUrl) {
        call.respondTestArtifact(latestServerPySelfTest(selfTestArtifactFile)?.toTestArtifact())
    }

    get(serverPyUnitArtifactUrl) {
        call.respondJsonArtifact(serverPyUnitFile)
    }

    get(arcanaIngestArtifactUrl) {
        call.request.queryParameters["request_id"]?.let { id ->
            if (!arcanaRequestId.matches(id)) return@get call.respondText("Invalid Arcana request", status = HttpStatusCode.BadRequest)
            return@get call.respondJsonArtifact(arcanaIngestTargetFile.resolveSibling("arcana-requests/$id.json"))
        }
        val revision = call.request.queryParameters["revision"]
        val run = call.request.queryParameters["run"]
        if (revision == null && run == null) call.respondJsonArtifact(arcanaIngestTargetFile)
        else if (revision != null && arcanaRevision.matches(revision) && run?.toLongOrNull()?.let { it > 0 } == true)
            call.respondJsonArtifact(arcanaIngestTargetFile.resolveSibling("arcana-revisions/$revision/${run.toLong()}/receipt.json"))
        else call.respondText("Invalid Arcana receipt", status = HttpStatusCode.BadRequest)
    }

    get("/api/ops/artifacts/{name}") {
        val name = call.parameters["name"]?.takeIf { it in arcanaLayerArtifactNames }
        if (name == null) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
        } else {
            val revision = call.request.queryParameters["revision"]
            val run = call.request.queryParameters["run"]
            val root = arcanaIngestTargetFile.parentFile ?: resolveLogDir()
            val file = when {
                revision == null && run == null -> root.resolve(name)
                revision != null && arcanaRevision.matches(revision) && run?.toLongOrNull()?.let { it > 0 } == true ->
                    root.resolve("arcana-revisions/$revision/${run.toLong()}/$name")
                else -> return@get call.respondText("Invalid Arcana receipt", status = HttpStatusCode.BadRequest)
            }
            val artifact = runCatching { opsJson.decodeFromString<TestArtifactDto>(file.readText()) }.getOrNull()
            if (artifact?.ledgerSha == null) {
                call.respondJsonArtifact(file)
            } else {
                call.respondTestArtifact(artifact.withCapabilityContracts(
                    arcanaRepo.resolve("z_tests_n_benchmarks/ledgers/capability_contracts.json"),
                ))
            }
        }
    }
}

internal suspend fun ApplicationCall.respondOpsDashboard(
    dashboardDir: File = Paths.get("dashboard", "web", "build", "dist", "wasmJs", "productionExecutable").toFile(),
) {
    val path = request.path().trimStart('/')
    if (path.startsWith("api/")) {
        respondText("Not Found", status = HttpStatusCode.NotFound)
    } else {
        respondDashboardAsset(path.ifBlank { "index.html" }, dashboardDir)
    }
}

private suspend fun ApplicationCall.respondDashboardAsset(asset: String, dashboardDir: File) {
    val root = dashboardDir.canonicalFile
    val requested = root.resolve(asset.ifBlank { "index.html" }).canonicalFile
    val insideRoot = requested == root || requested.path.startsWith(root.path + File.separator)
    val target = requested.takeIf { insideRoot && it.isFile }
    val fallback = root.resolve("index.html").takeIf { !asset.substringAfterLast('/').contains('.') && it.isFile }
    val responseFile = target ?: fallback

    if (responseFile == null) {
        respondText(
            text = if (root.isDirectory) "Not Found" else "Trio Ops Cockpit artifact is not built yet. Run ./gradlew :dashboard:web:wasmJsBrowserDistribution.",
            contentType = ContentType.Text.Plain,
            status = if (root.isDirectory) HttpStatusCode.NotFound else HttpStatusCode.ServiceUnavailable,
        )
    } else {
        response.headers.append(HttpHeaders.CacheControl, responseFile.dashboardCacheControl())
        if (responseFile.name == "index.html") {
            respondText(responseFile.dashboardIndex(root), ContentType.Text.Html)
        } else {
            respondOutputStream(responseFile.dashboardContentType()) {
                responseFile.inputStream().use { it.copyTo(this) }
            }
        }
    }
}

private fun File.dashboardIndex(root: File): String {
    val script = root.resolve("dashboard-web.js")
    val styles = root.resolve("styles.css")
    val scriptVersion = script.takeIf { it.isFile }?.sha256Prefix() ?: lastModified().toString()
    val styleVersion = styles.takeIf { it.isFile }?.sha256Prefix() ?: lastModified().toString()
    return readText()
        .replace(Regex("""styles\.css(?:\?v=[^"]*)?"""), "styles.css?v=$styleVersion")
        .replace(Regex("""dashboard-web\.js(?:\?v=[^"]*)?"""), "dashboard-web.js?v=$scriptVersion")
}

private fun File.sha256Prefix(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().take(8).joinToString("") { "%02x".format(it) }
}

private fun File.dashboardCacheControl() = if (extension.equals("wasm", ignoreCase = true)) {
    "public, max-age=31536000, immutable"
} else {
    "no-cache"
}

private fun File.dashboardContentType() = when (extension.lowercase()) {
    "css" -> ContentType.Text.CSS
    "html" -> ContentType.Text.Html
    "js" -> ContentType.Application.JavaScript
    "wasm" -> ContentType.parse("application/wasm")
    else -> ContentType.Application.OctetStream
}

private fun opsSummary(
    localPreview: Boolean = System.getenv("BACKEND_ENV") == "local",
    arcanaIngestFile: File = defaultArcanaIngestFile,
    arcanaHistoryFile: File = defaultArcanaIngestHistoryFile,
    selfTestFile: File = serverPySelfTestFile,
    selfTestHistoryFile: File = serverPySelfTestHistoryFile,
    serverPyUnitFile: File = defaultServerPyUnitFile,
    serverPyUnitHistoryFile: File = defaultServerPyUnitHistoryFile,
    historyFile: File = deployHistoryFile,
    githubIssues: (String) -> IssueSummaryDto,
    backendFullSuite: () -> TestRunSummaryDto,
    peerSnapshot: OpsHostSnapshotDto? = null,
    socketClients: Int = 0,
): OpsSummaryDto {
    val ownServerPySelfTest = latestServerPySelfTest(selfTestFile)?.toOpsSelfTestSummary()
    val ownSnapshot = hostSnapshot(localPreview, ownServerPySelfTest)
    val httpPeerSnapshot = peerSnapshot?.takeIf { it.host != "ssh:$localRuntimeLabel" }
    val snapshots = listOfNotNull(ownSnapshot, httpPeerSnapshot).distinctBy { it.host }
    val processSnapshots = listOfNotNull(ownSnapshot, peerSnapshot).distinctBy { it.host }
    val backendRuntimeLabels = snapshots.runtimeLabels { it.backendRuntimeLabel }
    val arcanaRuntimeLabels = processSnapshots.runtimeLabels { it.backendRuntimeLabel }
    val serverPyReadySnapshot = snapshots.firstOrNull { it.serverPyReady } ?: ownSnapshot
    val serverPyRuntimeLabel = serverPyReadySnapshot.serverPyRuntimeLabel
    val serverPyRuntimeLabels = snapshots.runtimeLabels { it.serverPyRuntimeLabel }
    val serverPySelfTest = ownServerPySelfTest ?: snapshots.firstNotNullOfOrNull { it.serverPySelfTest }
    val ownServerPyUnit = latestTestRun(serverPyUnitFile)
    val serverPyUnit = ownServerPyUnit ?: snapshots
        .firstNotNullOfOrNull { snapshot -> snapshot.serverPyUnitTest?.takeIf { snapshot.host != ownSnapshot.host } }
        ?.withPeerArtifactUrl(localPreview)
    val serverPyReady = serverPyReadySnapshot.serverPyReady
    val serverPyTransport = serverPyReadySnapshot.serverPyTransport
    val serverPySocketStatus = if (serverPyReady) OpsStatusDto.OK else OpsStatusDto.WARN
    val serverPyLatestRun = serverPySelfTest?.toRunSummary() ?: TestRunSummaryDto(
        label = "gRPC bridge",
        status = serverPySocketStatus,
        detail = if (serverPyReady) "$serverPyTransport bridge ready." else "$serverPyTransport bridge unavailable.",
    )
    val lastArcanaIngest = latestArcanaIngest(arcanaIngestFile)
    val trackAdoption = !localPreview && arcanaIngestFile == defaultArcanaIngestFile && arcanaRepo.resolve(".git").exists()
    val adopted = if (trackAdoption) adoptedArcanaHead() else null
    val arcanaIngest = when {
        !trackAdoption -> lastArcanaIngest
        adopted == null -> null
        lastArcanaIngest?.stableArcanaRevision() == adopted -> lastArcanaIngest
        else -> latestArcanaIngest(arcanaIngestFile.resolveSibling("arcana-revisions/$adopted/stable.json"))
            ?.takeIf { it.stableArcanaRevision() == adopted }
    }
    val backendHistory = runHistory(historyFile)
    val backendIssues = repoIssues(backendRepo, "backend", githubIssues)
    val serverPyIssues = repoIssues(serverPyRepo, "server_py", githubIssues)
    val backendLatestRun = if (localPreview) {
        TestRunSummaryDto("local preview", OpsStatusDto.OK, detail = "Local health probes passed.")
    } else backendHistory.firstOrNull() ?: TestRunSummaryDto(
        "deploy gate", OpsStatusDto.UNKNOWN, detail = "No deployment recorded on this node.",
    )
    val arcanaLatestRun = arcanaIngest?.toRunSummary() ?: adopted?.let {
        TestRunSummaryDto(ARCANA_PYRAMID_RUN_LABEL, OpsStatusDto.UNKNOWN, detail = "Pending validation of ${it.take(8)}", headSha = it)
    }
    val serverPyHistory = (runHistory(selfTestHistoryFile) + runHistory(serverPyUnitHistoryFile))
        .sortedByDescending { it.timestampMs ?: 0L }
        .ifEmpty { listOfNotNull(serverPySelfTest?.toRunSummary(), serverPyUnit) }
    val arcanaHistory = runHistory(arcanaHistoryFile).ifEmpty { listOfNotNull(arcanaLatestRun) }
    val arcanaIssues = arcanaIngest?.issues?.takeIf { it.hasAny() }?.withSource("arcana", "Arcana ingest", arcanaIngestArtifactUrl)
        ?: localArcanaIssues(arcanaRepo)
    val arcanaSignals = mergedArcanaSignals(processSnapshots)
    val backendRuns = backendRuns(backendLatestRun, backendFullSuite())
    val serverPyRuns = serverPyRuns(serverPySelfTest, serverPyUnit, serverPyLatestRun)
    val arcanaRuns = arcanaRuns(arcanaLatestRun, arcanaIngest)
    val backendStatus = (listOf(OpsStatusDto.OK) + backendRuns.map { it.status }).worstStatus()
    val serverPyStatus = (listOf(serverPySocketStatus) + serverPyRuns.map { it.status }).worstStatus()
    val arcanaStatus = arcanaRuns.map { it.status }.worstStatus()

    return OpsSummaryDto(
        generatedAtMs = System.currentTimeMillis(),
        fleet = readFleetSnapshot(),
        issueBoards = IssueRepository.all().map { it.board() },
        repos = listOf(
            RepoHealthDto(
                id = "backend",
                name = "backend",
                role = "Ktor control plane",
                status = backendStatus,
                runtimeLabel = backendRuntimeLabels.joinedRuntimeLabel(),
                runtimeLabels = backendRuntimeLabels,
                latestRun = backendLatestRun,
                runs = backendRuns,
                history = backendHistory,
                issues = backendIssues,
                signals = listOf(
                    OpsSignalDto(
                        label = "websocket clients",
                        status = if (socketClients > 0) OpsStatusDto.OK else OpsStatusDto.UNKNOWN,
                        timestampMs = System.currentTimeMillis(),
                        detail = "$socketClients active dashboard ${if (socketClients == 1) "client" else "clients"}",
                        meta = "ops websocket",
                    ),
                ),
            ),
            RepoHealthDto(
                id = "server_py",
                name = "server_py",
                role = "ChatGPT/browser automation bridge",
                status = serverPyStatus,
                runtimeLabel = serverPyRuntimeLabels.joinedRuntimeLabel(),
                runtimeLabels = serverPyRuntimeLabels,
                latestRun = serverPyLatestRun,
                runs = serverPyRuns,
                history = serverPyHistory,
                selfTest = serverPySelfTest,
                issues = serverPyIssues,
                signals = snapshots.map { it.serverPySignal() },
            ),
            RepoHealthDto(
                id = "arcana",
                name = "arcana",
                role = "Local codebase comprehension and session engine",
                status = arcanaStatus,
                runtimeLabel = arcanaRuntimeLabels.joinedRuntimeLabel(),
                runtimeLabels = arcanaRuntimeLabels,
                latestRun = arcanaLatestRun,
                runs = arcanaRuns,
                history = arcanaHistory,
                issues = arcanaIssues,
                signals = arcanaSignals,
                note = arcanaLatestRun?.detail,
            ),
        ),
    )
}

private fun hostSnapshot(
    localPreview: Boolean,
    serverPySelfTest: SelfTestSummaryDto? = latestServerPySelfTest()?.toOpsSelfTestSummary(),
): OpsHostSnapshotDto {
    val backendRuntimeLabel = if (localPreview) localRuntimeLabel else linuxRuntimeLabel
    val serverPyRuntimeLabel = if (System.getProperty("os.name").contains("Linux", ignoreCase = true)) linuxRuntimeLabel else localRuntimeLabel
    val serverPyReady = if (serverPyRuntimeLabel == localRuntimeLabel) {
        tcpReady("127.0.0.1", 1453)
    } else {
        serverPySocket.exists() && runCatching {
            SocketChannel.open(UnixDomainSocketAddress.of(serverPySocket.toPath())).use { true }
        }.getOrDefault(false)
    }
    return OpsHostSnapshotDto(
        generatedAtMs = System.currentTimeMillis(),
        host = backendRuntimeLabel,
        backendRuntimeLabel = backendRuntimeLabel,
        serverPyRuntimeLabel = serverPyRuntimeLabel,
        serverPyReady = serverPyReady,
        serverPyTransport = if (serverPyRuntimeLabel == localRuntimeLabel) "TCP 1453" else "UDS",
        serverPySelfTest = serverPySelfTest,
        serverPyUnitTest = latestTestRun(defaultServerPyUnitFile),
        arcanaSignals = arcanaSignals(backendRuntimeLabel),
    )
}

private fun TestRunSummaryDto.withPeerArtifactUrl(localPreview: Boolean): TestRunSummaryDto =
    if (localPreview && url?.startsWith("/") == true) copy(url = "https://ops.sdfgsdfg.net$url") else this

private fun peerHostSnapshot(localPreview: Boolean, http: HttpClient): OpsHostSnapshotDto? {
    val url = System.getenv("OPS_PEER_SNAPSHOT_URL") ?: when {
        localPreview -> fleetPrimarySnapshot
        macSshTarget != null -> "ssh:$localRuntimeLabel"
        else -> return null
    }
    val now = System.currentTimeMillis()
    val previous = synchronized(peerSnapshotLock) { peerSnapshotCache?.takeIf { it.url == url } }
    if (previous != null && previous.nextAttemptAtMs > now) {
        return previous.snapshot?.takeIf { now - it.generatedAtMs <= peerSnapshotStaleMs }
    }
    val fetched = when (url) {
        "ssh:$localRuntimeLabel" -> sshMacProcessSnapshot()
        else -> fetchPeerHostSnapshot(url, http).getOrNull()
    }
    val snapshot = fetched ?: previous?.snapshot?.takeIf {
        url != fleetPrimarySnapshot && now - it.generatedAtMs <= peerSnapshotStaleMs
    }
    val missed = fetched == null
    synchronized(peerSnapshotLock) {
        peerSnapshotCache = CachedPeerSnapshot(
            url = url,
            snapshot = snapshot,
            nextAttemptAtMs = now + if (missed) peerSnapshotBackoffMs(previous?.misses.orZero()) else peerSnapshotRefreshMs,
            misses = if (missed) previous?.misses.orZero() + 1 else 0,
        )
        return snapshot
    }
}

private fun fetchPeerHostSnapshot(url: String, http: HttpClient) = runCatching {
    if (url == fleetPrimarySnapshot) {
        val process = ProcessBuilder(
            "python3", "ops/fleet/client.py", "primary", "curl", "-fsS", "--max-time", "4",
            "http://127.0.0.1/api/ops/host-snapshot",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val body = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Fleet primary snapshot unavailable" }
        return@runCatching opsJson.decodeFromString<OpsHostSnapshotDto>(body)
    }
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofMillis(900))
        .header("Accept", "application/json")
        .header("User-Agent", "sdfgsdfg-backend-ops-peer")
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) error("Ops peer snapshot HTTP ${response.statusCode()}")
    opsJson.decodeFromString<OpsHostSnapshotDto>(response.body())
}

private fun sshMacProcessSnapshot(): OpsHostSnapshotDto? = runCatching {
    val processes = sshMacProcesses()
    OpsHostSnapshotDto(
        generatedAtMs = System.currentTimeMillis(),
        host = "ssh:$localRuntimeLabel",
        backendRuntimeLabel = localRuntimeLabel,
        serverPyRuntimeLabel = localRuntimeLabel,
        serverPyReady = false,
        serverPyTransport = "SSH",
        arcanaSignals = arcanaSignals(localRuntimeLabel, processes),
    )
}.getOrNull()

private fun OpsHostSnapshotDto.serverPySignal() = OpsSignalDto(
    label = "transport",
    status = if (serverPyReady) OpsStatusDto.OK else OpsStatusDto.WARN,
    detail = serverPyTransport,
    meta = serverPyRuntimeLabel,
)

private fun mergedArcanaSignals(hostSnapshots: List<OpsHostSnapshotDto>): List<OpsSignalDto> {
    if (hostSnapshots.size == 1) return hostSnapshots.first().arcanaSignals
    val summaries = hostSnapshots.mapNotNull { snapshot ->
        snapshot.arcanaSignals.firstOrNull { it.isActiveProcessSignal() }
    }
    val rows = hostSnapshots.flatMap { snapshot ->
        snapshot.arcanaSignals.filterNot { it.isActiveProcessSignal() }
    }
    return listOf(
        OpsSignalDto(
            label = activeProcessesLabel,
            status = if (summaries.any { it.status == OpsStatusDto.WIP }) OpsStatusDto.WIP else OpsStatusDto.UNKNOWN,
            detail = summaries.joinToString(" / ") { "${it.meta}: ${it.detail}" }.compact(180),
            meta = hostSnapshots.map { it.backendRuntimeLabel }.runtimeLabels().joinToString(" · "),
        ),
    ) + rows.sortedByDescending { it.timestampMs ?: 0L }.take(10)
}

private fun OpsSignalDto.isActiveProcessSignal() = label == activeProcessesLabel || label.startsWith("visible ")

private fun <T> List<T>.runtimeLabels(label: (T) -> String): List<String> = map(label).runtimeLabels()

private fun List<String>.runtimeLabels(): List<String> = distinct().filter { it.isNotBlank() }

private fun List<String>.joinedRuntimeLabel(): String? = takeIf { it.isNotEmpty() }?.joinToString(" + ")

private fun Int?.orZero() = this ?: 0

private fun peerSnapshotBackoffMs(misses: Int) = when {
    misses >= 3 -> 5 * 60_000L
    misses >= 1 -> 2 * 60_000L
    else -> peerSnapshotFailBackoffMs
}

internal fun latestServerPySelfTest(file: File = serverPySelfTestFile): SelfTestResultDto? = runCatching {
    file.takeIf { it.exists() }
        ?.readText()
        ?.let { opsJson.decodeFromString<SelfTestResultDto>(it).withZenStatus() }
}.getOrNull()

private fun latestTestRun(file: File): TestRunSummaryDto? = runCatching {
    file.takeIf { it.exists() }
        ?.readText()
        ?.let { opsJson.decodeFromString<TestRunSummaryDto>(it) }
}.getOrNull()

internal val arcanaRequestId = Regex("[0-9a-f]{32}")
private val arcanaRevision = Regex("[0-9a-f]{40}")

private fun adoptedArcanaHead(): String? = runCatching {
    val git = ProcessBuilder("git", "-C", arcanaRepo.path, "rev-parse", "--verify", "HEAD").start()
    val revision = git.inputStream.bufferedReader().use { it.readLine()?.trim() }
    if (git.waitFor() == 0) revision?.takeIf(arcanaRevision::matches) else null
}.getOrNull()

private fun ArcanaIngestDto.stableArcanaRevision(): String? = provenance?.let {
    if (it.stable == true && it.sourceStart == it.sourceEnd && it.sourceStart?.endsWith(":clean") == true)
        it.sourceStart?.substringBefore(':')?.takeIf(arcanaRevision::matches) else null
}

private fun File.replaceJson(body: String) {
    val directory = Files.createDirectories(parentFile.toPath())
    val staging = Files.createTempFile(directory, "arcana-", ".tmp")
    try {
        Files.writeString(staging, body)
        Files.move(staging, toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { Files.deleteIfExists(staging) }
}

private fun latestArcanaIngest(file: File = defaultArcanaIngestFile): ArcanaIngestDto? = runCatching {
    file.takeIf { it.isFile }
        ?.readText()
        ?.let { opsJson.decodeFromString<ArcanaIngestDto>(it) }
}.getOrNull()

private fun arcanaSignals(runtimeLabel: String, processes: List<ProcessSnapshot> = processSnapshots()): List<OpsSignalDto> = buildList {
    val arcanaGroups = processes.filter { it.command.containsArcanaProcess() }.arcanaProcessGroups()
    val codexProcesses = processes.filter { it.command.containsCodexProcess() }
    val codexSessions = codexSessionSnapshots()
    val codexGroups = codexProcesses.groupBy { it.startedAtMs?.div(1_000) ?: it.pid }
    add(
        OpsSignalDto(
            label = activeProcessesLabel,
            status = if (arcanaGroups.size + codexGroups.size > 0) OpsStatusDto.WIP else OpsStatusDto.UNKNOWN,
            detail = "${arcanaGroups.size} arcana live · ${codexGroups.size} codex live",
            meta = runtimeLabel,
        ),
    )
    (
        arcanaGroups.map { it.toSignal(runtimeLabel) } +
            codexGroups.values.map { group ->
                val head = group.minBy { it.startedAtMs ?: Long.MAX_VALUE }
                head.toSignal("codex", runtimeLabel, group.map { it.pid }, codexSessions.nearest(head.startedAtMs)?.detail)
            }
        )
        .sortedByDescending { it.timestampMs ?: 0L }
        .take(6)
        .forEach(::add)
}

internal data class ProcessSnapshot(val pid: Long, val parentPid: Long?, val command: String, val startedAtMs: Long?)

internal data class ProcessGroup(val processes: List<ProcessSnapshot>) {
    val pids = processes.map { it.pid }.sorted()
    val startedAtMs = processes.mapNotNull { it.startedAtMs }.minOrNull()
    val head = processes.minWith(
        compareBy<ProcessSnapshot> { it.command.contains("docker ", ignoreCase = true) }
            .thenBy { it.startedAtMs ?: Long.MAX_VALUE }
            .thenBy { it.pid },
    )
}

private data class CodexSessionSnapshot(val startedAtMs: Long, val detail: String)

private fun processSnapshots(): List<ProcessSnapshot> = ProcessHandle.allProcesses()
    .toList()
    .mapNotNull { process ->
        process.info().commandLine().orElse(null)?.let { command ->
            ProcessSnapshot(
                pid = process.pid(),
                parentPid = process.parent().map { it.pid() }.orElse(null),
                command = command,
                startedAtMs = process.info().startInstant().orElse(null)?.toEpochMilli(),
            )
        }
    }

private fun sshMacProcesses(): List<ProcessSnapshot> {
    val command = listOf(
        "ssh",
        "-o", "BatchMode=yes",
        "-o", "ConnectTimeout=2",
        "-o", "ControlMaster=auto",
        "-o", "ControlPersist=5m",
        "-o", "ControlPath=/tmp/sdfgsdfg-ops-mac-ssh-%r@%h:%p",
        requireNotNull(macSshTarget),
        "ps -axo pid=,ppid=,lstart=,command= | grep -E 'arcana|codex|_0.py' || true",
    )
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
        process.destroyForcibly()
        error("Mac SSH process probe timed out")
    }
    if (process.exitValue() != 0) error("Mac SSH process probe failed")
    return process.inputStream.bufferedReader().lineSequence().mapNotNull { it.toProcessSnapshot() }.toList()
}

private fun String.toProcessSnapshot(): ProcessSnapshot? {
    val parts = trimStart().split(Regex("\\s+"), limit = 9)
    if (parts.size < 9) return null
    val command = parts[8].trim().takeIf { it.isNotBlank() } ?: return null
    return ProcessSnapshot(
        pid = parts[0].toLongOrNull() ?: return null,
        parentPid = parts[1].toLongOrNull(),
        command = command,
        startedAtMs = runCatching {
            LocalDateTime.parse(parts.subList(2, 7).joinToString(" "), psStartFormatter)
                .atZone(opsZoneId)
                .toInstant()
                .toEpochMilli()
        }.getOrNull(),
    )
}

internal fun List<ProcessSnapshot>.arcanaProcessGroups(): List<ProcessGroup> {
    val byPid = associateBy { it.pid }
    fun root(process: ProcessSnapshot): ProcessSnapshot {
        var current = process
        val seen = mutableSetOf<Long>()
        while (seen.add(current.pid)) {
            current = byPid[current.parentPid] ?: return current
        }
        return current
    }
    return groupBy { root(it).pid }
        .values
        .map { ProcessGroup(it) }
}

private fun ProcessSnapshot.toSignal(kind: String, runtimeLabel: String, pids: List<Long> = listOf(pid), detailOverride: String? = null) = OpsSignalDto(
    label = kind,
    status = OpsStatusDto.OK,
    timestampMs = startedAtMs,
    detail = detailOverride ?: if (kind == "codex") "Codex CLI process" else command.commandPreview(),
    meta = "$runtimeLabel · process ${pids.sorted().joinToString(" ") { "#$it" }}",
)

private fun ProcessGroup.toSignal(runtimeLabel: String) = OpsSignalDto(
    label = "arcana",
    status = OpsStatusDto.OK,
    timestampMs = startedAtMs,
    detail = head.command.normalizedCommand(),
    meta = "$runtimeLabel · process ${pids.joinToString(" ") { "#$it" }}",
)

private fun codexSessionSnapshots(): List<CodexSessionSnapshot> = runCatching {
    val dir = homeDir.resolve(".codex/sessions").resolve(sessionDatePathFormatter.format(Instant.now()))
    dir.listFiles { file -> file.isFile && file.name.startsWith("rollout-") && file.extension == "jsonl" }.orEmpty()
        .mapNotNull { file ->
            var startedAtMs: Long? = null
            var detail: String? = null
            file.useLines { lines ->
                lines.take(180).forEach { line ->
                    val root = runCatching { opsJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEach
                    val payload = root.obj("payload")
                    if (root.text("type") == "session_meta") startedAtMs = payload?.instantMs("timestamp")
                    if (detail == null) detail = payload?.obj("goal")?.text("objective")
                }
            }
            startedAtMs?.let {
                CodexSessionSnapshot(
                    it,
                    detail?.replace(Regex("\\s+"), " ")?.trim()?.takeIf(String::isNotBlank) ?: "Codex session",
                )
            }
        }
}.getOrDefault(emptyList())

private fun List<CodexSessionSnapshot>.nearest(startedAtMs: Long?): CodexSessionSnapshot? = startedAtMs
    ?.let { start -> minByOrNull { abs(it.startedAtMs - start) }?.takeIf { abs(it.startedAtMs - start) < 4 * 60_000 } }

private fun String.containsArcanaProcess() = lowercase().let {
    !it.isProbeCommand() &&
        "computer-use" !in it &&
        "computeruse" !in it &&
        "_0.py" in it &&
        ("desktop/py/arcana" in it || "/arcana/" in it || it.endsWith("/arcana"))
}

private fun String.containsCodexProcess() = lowercase().let { !it.isProbeCommand() && "computeruse" !in it && "codex_snapshot" !in it && (" codex" in it || "/codex" in it) }

private fun String.isProbeCommand() = "grep" in this || "/rg " in this || endsWith("/rg") || " rg " in this

private fun String.commandPreview(): String = normalizedCommand().compact(150)

private fun String.normalizedCommand(): String = replace(Regex("/opt/homebrew/lib/node_modules/@openai/codex/\\S*/bin/codex"), "codex")
    .replace("/opt/homebrew/bin/node /opt/homebrew/bin/codex", "node codex")
    .replace("/opt/homebrew/bin/codex", "codex")
    .replace(Regex("(/Users|/home)/x/"), "~/")
    .replace(Regex("\\s+"), " ")
    .trim()

private fun tcpReady(host: String, port: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress(host, port), 150) }
}.isSuccess

internal fun deployHistory(file: File = deployHistoryFile, limit: Int = 80) = runHistory(file, limit)

private fun runHistory(file: File, limit: Int = 80): List<TestRunSummaryDto> = runCatching {
    file.takeIf { it.isFile }
        ?.readLines()
        ?.asReversed()
        ?.mapNotNull { line ->
            val item = runCatching { opsJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@mapNotNull null
            val head = item.text("head")
            TestRunSummaryDto(
                label = item.text("label") ?: head?.let { "deploy $it" } ?: "deploy",
                status = item.text("status")?.let { status -> runCatching { OpsStatusDto.valueOf(status) }.getOrNull() } ?: OpsStatusDto.UNKNOWN,
                timestampMs = item.long("timestamp_ms"),
                durationMs = item.double("duration_ms"),
                detail = item.text("detail") ?: item.text("mode"),
                coveragePct = item.double("coverage_pct"),
            )
        }
        ?.take(limit)
        ?: emptyList()
}.getOrDefault(emptyList())

internal fun appendRunHistory(file: File, run: TestRunSummaryDto) = runCatching {
    file.parentFile?.mkdirs()
    file.appendText(opsJson.encodeToString(run) + "\n")
}

private fun backendRuns(latestRun: TestRunSummaryDto, fullSuite: TestRunSummaryDto): List<TestRunSummaryDto> {
    val serverChecks = backendTestTotals()
    return listOf(
        latestRun.copy(artifactUrl = backendDeployArtifactUrl),
        TestRunSummaryDto(
            "unit tests",
            serverChecks?.status ?: OpsStatusDto.UNKNOWN,
            durationMs = serverChecks?.durationMs,
            detail = serverChecks?.detail ?: "No backend test result XML found.",
            artifactUrl = backendUnitArtifactUrl,
            coveragePct = serverChecks?.coveragePct,
        ),
        fullSuite.copy(artifactUrl = backendFullSuiteArtifactUrl),
    )
}

private fun backendFullSuiteRun(http: HttpClient): TestRunSummaryDto {
    val now = System.currentTimeMillis()
    synchronized(backendFullSuiteLock) {
        backendFullSuiteCache?.takeIf { it.expiresAtMs > now }?.run?.let { return it }
        val run = fetchBackendFullSuiteRun(http).getOrDefault(TestRunSummaryDto(
            "full suite",
            OpsStatusDto.UNKNOWN,
            detail = "Latest GitHub umbrella status unavailable.",
            url = backendFullSuiteUrl,
            artifactUrl = backendFullSuiteArtifactUrl,
        ))
        backendFullSuiteCache = CachedTestRun(now + githubWorkflowCacheMs, run)
        return run
    }
}

private fun fetchBackendFullSuiteRun(http: HttpClient) = runCatching {
    val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/sdfgsdfgd/backend/actions/workflows/full-suite.yml/runs?per_page=1"))
        .timeout(Duration.ofSeconds(2))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "sdfgsdfg-backend-ops")
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) error("GitHub workflow HTTP ${response.statusCode()}")
    val run = opsJson.parseToJsonElement(response.body()).jsonObject["workflow_runs"]?.jsonArray?.firstOrNull()?.jsonObject
        ?: error("No backend full-suite runs")
    val started = run.instantMs("run_started_at") ?: run.instantMs("created_at")
    val updated = run.instantMs("updated_at")
    TestRunSummaryDto(
        label = "full suite",
        status = githubRunStatus(run),
        timestampMs = started,
        durationMs = started?.let { start -> updated?.minus(start)?.toDouble() },
        detail = "backend-local, server_py contract/live, Arcana smoke, public ingress, dashboard verification.",
        url = run.text("html_url") ?: backendFullSuiteUrl,
        artifactUrl = backendFullSuiteArtifactUrl,
    )
}

private fun backendFullSuiteArtifact(http: HttpClient, fullSuite: () -> TestRunSummaryDto): TestArtifactDto? {
    val now = System.currentTimeMillis()
    synchronized(backendFullSuiteArtifactLock) {
        backendFullSuiteArtifactCache?.takeIf { it.expiresAtMs > now }?.artifact?.let { return it }
        val run = fullSuite()
        val runId = run.url?.substringAfter("/actions/runs/", missingDelimiterValue = "")?.substringBefore('/')?.takeIf(String::isNotBlank)
            ?: return null
        val artifact = fetchBackendFullSuiteArtifact(run, runId, http).getOrNull() ?: return null
        backendFullSuiteArtifactCache = CachedTestArtifact(now + githubWorkflowCacheMs, artifact)
        return artifact
    }
}

private fun fetchBackendFullSuiteArtifact(run: TestRunSummaryDto, runId: String, http: HttpClient) = runCatching {
    val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/sdfgsdfgd/backend/actions/runs/$runId/jobs?per_page=100"))
        .timeout(Duration.ofSeconds(3))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "sdfgsdfg-backend-ops")
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) error("GitHub jobs HTTP ${response.statusCode()}")
    backendFullSuiteArtifact(
        run,
        opsJson.parseToJsonElement(response.body()).jsonObject["jobs"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject },
    )
}

internal fun backendFullSuiteArtifact(run: TestRunSummaryDto, rawJobs: List<JsonObject>): TestArtifactDto {
    val jobs = rawJobs
        .filterNot { it.text("name") == "all-tests" }
        .mapNotNull { job ->
            val rawName = job.text("name")?.removePrefix("all-tests / ") ?: return@mapNotNull null
            val started = job.instantMs("started_at")
            val completed = job.instantMs("completed_at")
            TestCaseDto(
                name = fullSuiteJobTitle(rawName),
                scope = "full suite testchain",
                status = githubRunStatus(job),
                durationMs = started?.let { start -> completed?.minus(start)?.toDouble() },
                detail = fullSuiteJobMeaning(rawName),
                url = job.text("html_url"),
            )
        }
    return TestArtifactDto(
        label = "full suite",
        status = run.status,
        timestampMs = run.timestampMs,
        durationMs = run.durationMs,
        detail = run.detail,
        url = run.url,
        summary = "${jobs.count { it.status == OpsStatusDto.OK }}/${jobs.size} testchain branches passed",
        cases = jobs,
    )
}

private fun fullSuiteJobTitle(name: String) = when (name) {
    "local-tests" -> "Local backend runtime"
    "server-py-wire-dto", "server-py-contract-tests" -> "server_py wire DTO"
    "server-py-live-selftest" -> "server_py live browser"
    "arcana-smoke" -> "Arcana full pyramid"
    "public-ingress" -> "Public ingress"
    "dashboard" -> "Dashboard verification"
    else -> name.replace('-', ' ').replaceFirstChar(Char::uppercase)
}

private fun fullSuiteJobMeaning(name: String) = when (name) {
    "local-tests" -> "Builds the server distribution, starts PostgreSQL and backend, then probes local tests and security metrics."
    "server-py-wire-dto", "server-py-contract-tests" -> "Protects backend serialization of the public server_py selftest JSON shape."
    "server-py-live-selftest" -> "Checks the primary's browser bridge and live model picker."
    "arcana-smoke" -> "Runs Arcana's unit, integration, E2E, and benchmark layers on the primary."
    "public-ingress" -> "Probes the public backend, ops summary, and dashboard shell through production ingress."
    "dashboard" -> "Runs dashboard JVM/Wasm tests and compiles its production web and desktop artifacts."
    else -> name.replace('-', ' ')
}

private fun githubRunStatus(run: JsonObject) = when (run.text("status")) {
    "completed" -> when (run.text("conclusion")) {
        "success" -> OpsStatusDto.OK
        "failure", "cancelled", "timed_out", "action_required" -> OpsStatusDto.FAIL
        "neutral", "skipped" -> OpsStatusDto.WARN
        else -> OpsStatusDto.UNKNOWN
    }
    "queued", "in_progress", "waiting", "requested", "pending" -> OpsStatusDto.WIP
    else -> OpsStatusDto.UNKNOWN
}

private fun backendTestTotals(repo: File = backendRepo): TestTotals? = runCatching {
    val files = listOf(
        repo.resolve("core/build/test-results/jvmTest"),
        repo.resolve("server/build/test-results/test"),
    ).flatMap { dir ->
        dir.listFiles { file -> file.isFile && file.name.startsWith("TEST-") && file.extension == "xml" }.orEmpty().toList()
    }
    files.mapNotNull { it.testTotals() }
        .takeIf { it.isNotEmpty() }
        ?.reduce { a, b ->
            TestTotals(
                tests = a.tests + b.tests,
                failures = a.failures + b.failures,
                errors = a.errors + b.errors,
                skipped = a.skipped + b.skipped,
                durationMs = a.durationMs + b.durationMs,
                coveragePct = a.coveragePct ?: b.coveragePct,
            )
        }
        ?.let { it.copy(coveragePct = backendCoveragePct(repo)) }
}.getOrNull()

private fun backendUnitArtifact(repo: File = backendRepo): TestArtifactDto? {
    val sources = listOf(
        "core" to repo.resolve("core/build/test-results/jvmTest"),
        "server" to repo.resolve("server/build/test-results/test"),
    ).flatMap { (label, dir) ->
        dir.listFiles { file -> file.isFile && file.name.startsWith("TEST-") && file.extension == "xml" }
            .orEmpty()
            .map { JunitEvidenceSource(label, it) }
    }
    val totals = backendTestTotals(repo)
    return junitArtifact(
        label = "unit tests",
        sources = sources,
        durationMs = totals?.durationMs,
        detail = totals?.detail,
        coveragePct = totals?.coveragePct,
    )
}

private fun File.testTotals(): TestTotals? = runCatching {
    val root = xmlRoot()
    TestTotals(
        tests = root.getAttribute("tests").toInt(),
        failures = root.getAttribute("failures").toInt(),
        errors = root.getAttribute("errors").toInt(),
        skipped = root.getAttribute("skipped").toInt(),
        durationMs = root.getAttribute("time").toDouble() * 1_000.0,
    )
}.getOrNull()

private fun backendCoveragePct(repo: File = backendRepo): Double? = repo.resolve("server/build/reports/jacoco/test/jacocoTestReport.xml").coveragePct()

private fun File.coveragePct(): Double? = runCatching {
    val counters = xmlRoot().getElementsByTagName("counter")
    (0 until counters.length)
        .map { counters.item(it).attributes }
        .lastOrNull { it.getNamedItem("type")?.nodeValue == "LINE" }
        ?.let {
            val missed = it.getNamedItem("missed").nodeValue.toDouble()
            val covered = it.getNamedItem("covered").nodeValue.toDouble()
            (covered * 100.0 / (missed + covered)).takeIf { pct -> pct.isFinite() }
        }
}.getOrNull()

private fun File.xmlRoot() = DocumentBuilderFactory.newInstance()
    .apply { runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) } }
    .newDocumentBuilder()
    .parse(this)
    .documentElement

private fun serverPyRuns(selfTest: SelfTestSummaryDto?, unit: TestRunSummaryDto?, latestRun: TestRunSummaryDto) = buildList {
    unit?.let { add(it.copy(artifactUrl = it.artifactUrl ?: serverPyUnitArtifactUrl)) }
    if (selfTest == null) return@buildList
    add(latestRun.copy(
        label = "live e2e selftest",
        url = selfTest.workflowUrl ?: serverPyLiveSelftestUrl,
        artifactUrl = serverPyLiveE2eArtifactUrl,
    ))
}

private fun arcanaRuns(latestRun: TestRunSummaryDto?, ingest: ArcanaIngestDto?) = buildList {
    latestRun?.let(::add)
    addAll(ingest?.runs.orEmpty())
}

internal fun localArcanaIssues(repoRoot: File): IssueSummaryDto = runCatching {
    val file = repoRoot.resolve(".arcana/issues.json")
    val events = issueEvents(repoRoot.resolve(".arcana/issues.events.jsonl"), "arcana", "Arcana issues")
    if (file.isFile) {
        issueObjects(opsJson.parseToJsonElement(file.readText()))
            .mapNotNull { issue -> issue.issueItem("arcana", "Arcana issues") }
            .fold(IssueSummaryDto(events = events)) { summary, issue -> summary.with(issue.status, issue) }
    } else {
        IssueSummaryDto(events = events)
    }
}.getOrDefault(IssueSummaryDto()).withSource("arcana", "Arcana issues")

private fun repoIssues(repoRoot: File, githubRepo: String, githubIssues: (String) -> IssueSummaryDto) =
    localArcanaIssues(repoRoot) + githubIssues(githubRepo)

internal fun mutateArcanaIssue(request: IssueMutationRequestDto) {
    val python = arcanaRepo.resolve(".venv/bin/python").takeIf(File::canExecute)?.path ?: "python3"
    val process = ProcessBuilder(python, "-m", "commands.issues", "--mutate-json")
        .apply {
            environment()["ARCANA_DEFER_ISSUE_SYNC"] = "1"
            directory(arcanaRepo)
            redirectErrorStream(true)
        }
        .start()
    process.outputStream.bufferedWriter().use { it.write(opsJson.encodeToString(request)) }
    val output = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() != 0) error(output.ifBlank { "Arcana issue mutation failed" })
    if (runCatching { opsJson.parseToJsonElement(output).jsonObject["issue"] }.getOrNull() == null) error("Invalid Arcana issue mutation receipt")
}

private fun githubIssues(repo: String, http: HttpClient): IssueSummaryDto {
    val now = System.currentTimeMillis()
    synchronized(githubIssueCache) {
        githubIssueCache[repo]?.takeIf { it.expiresAtMs > now }?.summary
    }?.let { return it }

    val summary = fetchGithubIssues(repo, http)
        .getOrDefault(IssueSummaryDto())
        .withSource("github", "GitHub Issues", "https://github.com/sdfgsdfgd/$repo/issues")
    synchronized(githubIssueCache) {
        githubIssueCache[repo] = CachedIssueSummary(now + githubIssueCacheMs, summary)
    }
    return summary
}

private fun fetchGithubIssues(repo: String, http: HttpClient) = runCatching {
    val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/sdfgsdfgd/$repo/issues?state=open&per_page=100"))
        .timeout(Duration.ofSeconds(2))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "sdfgsdfg-backend-ops")
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) error("GitHub issues HTTP ${response.statusCode()}")
    githubIssueSummary(opsJson.parseToJsonElement(response.body()))
}

internal fun githubIssueSummary(element: JsonElement): IssueSummaryDto = (element as? JsonArray)
    ?.filterIsInstance<JsonObject>()
    ?.filter { "pull_request" !in it }
    ?.fold(IssueSummaryDto()) { summary, issue ->
        val status = githubIssueStatus(issue)
        summary.with(status, issue.githubIssueItem(status))
    }
    ?: IssueSummaryDto()

private fun githubIssueStatus(issue: JsonObject): String {
    val labels = (issue["labels"] as? JsonArray)
        ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.lowercase() }
        .orEmpty()
    return when {
        labels.any { "block" in it } -> "blocked"
        labels.any { "review" in it } -> "review"
        labels.any { it == "wip" || "progress" in it || "doing" in it } -> "wip"
        else -> "todo"
    }
}

private fun issueObjects(element: JsonElement): List<JsonObject> = when (element) {
    is JsonArray -> element.filterIsInstance<JsonObject>()
    is JsonObject -> (element["issues"] as? JsonArray)?.filterIsInstance<JsonObject>()
        ?: element.values.filterIsInstance<JsonObject>().filter { it.statusText() != null }
    else -> emptyList()
}

private fun issueEvents(file: File, source: String, sourceLabel: String): List<IssueEventDto> = runCatching {
    file.takeIf { it.isFile }
        ?.readLines()
        ?.takeLast(80)
        ?.mapNotNull { line ->
            runCatching { opsJson.parseToJsonElement(line).jsonObject.issueEvent(source, sourceLabel) }.getOrNull()
        }
        ?: emptyList()
}.getOrDefault(emptyList())

private fun JsonObject.issueItem(source: String, sourceLabel: String) = statusText()?.normalizedIssueStatus()?.let { status ->
    IssueItemDto(
        id = issueKey() ?: return@let null,
        title = text("title").orEmpty(),
        status = status,
        source = source,
        sourceLabel = sourceLabel,
        url = text("url"),
        description = text("description").orEmpty(),
        notes = text("notes").orEmpty(),
        createdAtMs = long("created_at_ms"),
        updatedAtMs = long("updated_at_ms"),
        completedAtMs = long("completed_at_ms"),
        todoSinceMs = long("todo_since_ms"),
        runId = text("run_id"),
        runModel = text("run_model"),
        runResult = text("run_result"),
    )
}

private fun JsonObject.githubIssueItem(status: String): IssueItemDto? {
    val id = text("number")?.let { "#$it" } ?: text("id") ?: return null
    return IssueItemDto(
        id = id,
        title = text("title").orEmpty(),
        status = status.normalizedIssueStatus() ?: "todo",
        source = "github",
        sourceLabel = "GitHub Issues",
        url = text("html_url") ?: text("url"),
    )
}

private fun JsonObject.issueEvent(source: String, sourceLabel: String): IssueEventDto? {
    val eventId = text("event_id") ?: return null
    return IssueEventDto(
        eventId = eventId,
        tsMs = long("ts_ms"),
        event = text("event").orEmpty(),
        id = issueKey().orEmpty(),
        title = text("title").orEmpty(),
        status = text("status").orEmpty(),
        actor = text("actor"),
        host = text("host"),
        source = source,
        sourceLabel = sourceLabel,
        changes = (this["changes"] as? JsonObject).orEmpty().mapValues { (_, change) ->
            val obj = change as? JsonObject
            IssueEventChangeDto(obj?.text("from"), obj?.text("to"))
        },
    )
}

private fun JsonObject.issueKey(): String? = text("key") ?: text("id")

private fun JsonObject.statusText(): String? = sequenceOf("status", "state")
    .mapNotNull { this[it]?.jsonPrimitive?.contentOrNull }
    .firstOrNull()

private fun IssueSummaryDto.with(status: String, item: IssueItemDto? = null): IssueSummaryDto {
    val normalized = status.normalizedIssueStatus() ?: return this
    val counted = when (normalized) {
        "todo" -> copy(todo = todo + 1)
        "wip" -> copy(wip = wip + 1)
        "blocked" -> copy(blocked = blocked + 1)
        "review" -> copy(review = review + 1)
        "done" -> copy(done = done + 1)
        "archive" -> copy(archive = archive + 1)
        else -> this
    }
    return item?.let { counted.copy(items = counted.items + it.copy(status = normalized)) } ?: counted
}

private fun String.normalizedIssueStatus() = when (trim().lowercase().replace("-", "_")) {
    "todo", "to_do", "open", "new" -> "todo"
    "wip", "doing", "in_progress", "progress" -> "wip"
    "blocked", "blocker" -> "blocked"
    "review", "in_review", "reviewing" -> "review"
    "done", "complete", "completed", "closed" -> "done"
    "archive" -> "archive"
    else -> null
}

private fun IssueSummaryDto.hasAny(): Boolean = active + done + archive > 0

private fun IssueSummaryDto.withSource(id: String, label: String, url: String? = null) = copy(
    sources = listOf(
        IssueSourceSummaryDto(
            id = id,
            label = label,
            url = url,
            todo = todo,
            wip = wip,
            blocked = blocked,
            review = review,
            done = done,
            archive = archive,
        ),
    ),
)

private operator fun IssueSummaryDto.plus(other: IssueSummaryDto) = IssueSummaryDto(
    todo = todo + other.todo,
    wip = wip + other.wip,
    blocked = blocked + other.blocked,
    review = review + other.review,
    done = done + other.done,
    archive = archive + other.archive,
    sources = sources + other.sources,
    items = items + other.items,
    events = (events + other.events).sortedByDescending { it.tsMs ?: 0L }.take(80),
)

private fun ArcanaIngestDto.toRunSummary() = TestRunSummaryDto(
    label = label,
    status = status,
    timestampMs = timestampMs,
    durationMs = durationMs,
    detail = detail,
    url = url,
    coveragePct = coveragePct,
    provenance = provenance,
    headSha = stableArcanaRevision(),
)

internal fun SelfTestSummaryDto.toRunSummary() = TestRunSummaryDto(
    label = "live selftest",
    status = status,
    timestampMs = timestampMs?.takeIf { it > 0 },
    durationMs = latencyMs,
    detail = rawError ?: textExcerpt.take(120).ifBlank { null },
    url = workflowUrl ?: serverPyLiveSelftestUrl,
)

internal fun SelfTestResultDto.toOpsSelfTestSummary(): SelfTestSummaryDto {
    val caseSummaries = cases.map {
        SelfTestCaseSummaryDto(
            name = it.name,
            status = if (it.ok) OpsStatusDto.OK else OpsStatusDto.FAIL,
            latencyMs = it.latencyMs,
            note = it.note,
        )
    }
    return SelfTestSummaryDto(
        status = status,
        ok = ok,
        satisfiedExpectation = satisfiedExpectation,
        timestampMs = timestampMs.takeIf { it > 0 },
        timestampLabel = timestampMs.takeIf { it > 0 }?.let { opsTimeFormatter.format(Instant.ofEpochMilli(it)) },
        latencyMs = latencyMs,
        askLatencyMs = askLatencyMs,
        auditLatencyMs = auditLatencyMs,
        textExcerpt = textExcerpt,
        rawError = rawError,
        retried = retried,
        caseCount = caseSummaries.size,
        casePassCount = caseSummaries.count { it.status == OpsStatusDto.OK },
        zenPresent = zen != null,
        zenState = zen?.text("state"),
        zenReason = zen?.text("reason"),
        zenSeverity = zen?.text("severity"),
        zenArtifactPath = zen?.text("folder") ?: zen?.text("context_file") ?: zen?.text("status_file"),
        workflowUrl = workflowUrl,
        artifacts = listOf(OpsArtifactDto(name = "server-py-selftest.json", url = serverPySelfTestArtifactUrl)),
        cases = caseSummaries,
        ciStatus = copy(zenRunId = null, zen = null).status,
        zenRunId = zenRunId,
    )
}

private fun JsonObject.text(name: String): String? = this[name]
    ?.jsonPrimitive
    ?.contentOrNull
    ?.takeIf { it.isNotBlank() }

private fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject

private fun JsonObject.long(name: String): Long? = this[name]?.jsonPrimitive?.longOrNull

private fun JsonObject.double(name: String): Double? = this[name]?.jsonPrimitive?.doubleOrNull

private fun JsonObject.instantMs(name: String): Long? = text(name)?.let { value ->
    runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
}

private fun String.compact(max: Int): String = replace(Regex("\\s+"), " ")
    .trim()
    .let { if (it.length <= max) it else it.take(max - 1).trimEnd() + "…" }
