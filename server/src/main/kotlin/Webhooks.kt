package net.sdfgsdfg

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.sdfgsdfg.data.model.ARCANA_PYRAMID_RUN_LABEL
import net.sdfgsdfg.data.model.EvidenceProvenanceDto
import net.sdfgsdfg.data.model.OpsStatusDto
import net.sdfgsdfg.data.model.TestArtifactDto
import net.sdfgsdfg.data.model.TestRunSummaryDto
import java.io.File

private val webhookDeployMutex = Mutex()
private val webhookSelfTestMutex = Mutex()
private val webhookArcanaSmokeMutex = Mutex()
private const val LIVE_SELFTEST_REVISION_WAIT_SECONDS = 2400

internal fun Route.githubWebhookRoute(opsSocketHub: OpsSocketHub) {
    post("/webhook/github") { call.processGitHubWebhook(targetOverride = null, opsSocketHub) }
    post("/webhook/github/{target}") { call.processGitHubWebhook(targetOverride = call.parameters["target"], opsSocketHub) }
}

private val json = Json { ignoreUnknownKeys = true }
private val arcanaSmokeWebhookSecret = System.getenv("ARCANA_SMOKE_WEBHOOK_SECRET")?.trim().takeIf { !it.isNullOrEmpty() }
private val arcanaSmokeWebhookHeader = System.getenv("ARCANA_SMOKE_WEBHOOK_HEADER")?.trim()
    .takeIf { !it.isNullOrEmpty() } ?: "X-Arcana-Smoke-Secret"
private const val SERVER_PY_REPO_DIR = "~/Desktop/py/server_py"
private const val SERVER_PY_READY_CMD = "cd $SERVER_PY_REPO_DIR && timeout 180 venv/bin/python -c \"import grpc; channel=grpc.insecure_channel('unix:///tmp/server_py/server_py.sock'); grpc.channel_ready_future(channel).result(timeout=170); channel.close()\""
private const val SERVER_PY_SELF_TEST_ARTIFACT_URL = "/api/ops/artifacts/server-py-selftest.json"
private const val SERVER_PY_UNIT_ARTIFACT_URL = "/api/ops/artifacts/server-py-unit.json"
private const val ARCANA_INGEST_ARTIFACT_URL = "/api/ops/artifacts/arcana-ingest.json"
private val serverPyUnitFile = File(resolveLogDir(), "server-py-unit.json")
private val serverPyUnitHistoryFile = File(resolveLogDir(), "server-py-unit-history.jsonl")
private val gitShaRegex = Regex("[0-9a-f]{40}")

private data class DeploymentProfile(
    val commands: List<String>,
    val repoFullName: String? = null,
)

// Register GitHub repositories that should trigger deployments here.
private val deploymentProfiles: Map<String, DeploymentProfile> = mapOf(
    "default" to DeploymentProfile(
        repoFullName = "sdfgsdfgd/backend",
        commands = listOf(
            // Resolve the private SDK inside the unit as the caller, after systemd switches users.
            """sudo systemd-run --unit=backend-deploy-$(date +%s%N) --collect
                --uid=$(id -u) --gid=$(id -g) --working-directory="$(pwd)"
                --property=PartOf=backend-fleet-primary.target --property=ConditionPathExists=/run/backend-fleet/primary
                --setenv=JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
                --setenv=PATH="/usr/lib/jvm/java-21-openjdk-amd64/bin:${'$'}HOME/.sdkman/candidates/kotlin/current/bin:/usr/bin:/bin"
                /usr/bin/env kotlin 0_scripts/deploy.main.kts deploy 2>&1""".lines().joinToString(" ") { it.trim() },
        ),
    ),
    "frontend-next" to DeploymentProfile(
        repoFullName = "sdfgsdfgd/frontend-next",
        commands = listOf(
            "sudo systemctl restart frontend.service --no-ask-password --no-block",
        ),
    ),
    "server-py" to DeploymentProfile(
        repoFullName = "sdfgsdfgd/server_py",
        commands = listOf(
            // Provisioned nodes boot from a local release. Only the push path needs network access.
            """if [ -f /run/backend-fleet/node-id ]; then
                set -eu
                [ -f /run/backend-fleet/primary ]
                cd $SERVER_PY_REPO_DIR
                git diff --quiet HEAD --
                git fetch --quiet origin main
                git merge --ff-only FETCH_HEAD
                [ "$(git rev-parse HEAD)" = "$(git rev-parse FETCH_HEAD)" ]
            fi""".trimIndent(),
            "XDG_RUNTIME_DIR=/run/user/$(id -u) DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/$(id -u)/bus " +
                "systemctl --user restart server_py.service",
            SERVER_PY_READY_CMD
        ),
    ),
    "server-py-selftest" to DeploymentProfile(
        commands = listOf(
            "curl -fsS -H 'Content-Type: application/json' -H 'X-GitHub-Event: manual-selftest' -d '{}' http://127.0.0.1/api/selftest/run"
        ),
    ),
    "arcana-smoke" to DeploymentProfile(
        commands = listOf(
            "~/.sdkman/candidates/kotlin/current/bin/kotlin 0_scripts/deploy.main.kts arcana-smoke"
        ),
    ),
)

private val repoToSlug: Map<String, String> = deploymentProfiles
    .mapNotNull { (slug, profile) ->
        profile.repoFullName?.lowercase()?.let { it to slug }
    }
    .toMap()

private suspend fun ApplicationCall.processGitHubWebhook(targetOverride: String?, opsSocketHub: OpsSocketHub) {
    val deploymentLog = File(resolveLogDir(), "webhook.log")
    val payload = runCatching { receiveText() }.getOrElse { error ->
        log(
            "❌ Error reading GitHub webhook payload: ${error.localizedMessage}",
            deploymentLog
        )
        respondText(
            "❌ Error processing GitHub webhook: ${error.localizedMessage}",
            status = HttpStatusCode.InternalServerError
        )
        return
    }

    val eventType = request.headers["X-GitHub-Event"] ?: "unknown"
    val repoFullName = extractRepoFullName(payload)
    val requestedSlug = targetOverride?.lowercase()
    val matchedSlug = when {
        requestedSlug != null && deploymentProfiles.containsKey(requestedSlug) -> requestedSlug
        repoFullName != null -> repoToSlug[repoFullName.lowercase()]
        else -> null
    } ?: "default"
    if (matchedSlug !in setOf("server-py-selftest", "arcana-smoke") && eventType != "push") {
        log("ℹ️ Ignoring GitHub webhook event='$eventType' for target='$matchedSlug'; deployments only run on push.", deploymentLog)
        respondText("🙇 Deployment ignored for non-push GitHub event '$eventType'", status = HttpStatusCode.Accepted)
        return
    }
    val profile = deploymentProfiles.getValue(matchedSlug)

    if (requestedSlug != null && requestedSlug != matchedSlug) {
        log("ℹ️ Unregistered webhook slug '$requestedSlug' - using $matchedSlug.", deploymentLog)
    }
    if (repoFullName != null && repoToSlug[repoFullName.lowercase()] == null) {
        log("ℹ️ Repository '$repoFullName' not registered - using $matchedSlug.", deploymentLog)
    }

    println("GitHub payload ($eventType -> $matchedSlug): $payload")
    log(
        "📬 GitHub webhook event='$eventType', repo='${repoFullName ?: "unknown"}', target='$matchedSlug', route='${targetOverride ?: "default"}'.",
        deploymentLog
    )

    if (matchedSlug == "server-py-selftest") {
        /*
         * Exact-commit selftest gate
         * --------------------------
         * A push to server_py creates two independent webhook paths:
         *
         * 1. server-py deploy: sync the fleet checkout and restart server_py.service.
         *    Legacy nodes sync via systemd pre-start. Then the deploy
         *    waits for /tmp/server_py/server_py.sock.
         * 2. server-py-selftest: GitHub Actions asks this backend to run the
         *    live browser/gRPC selftest.
         *
         * The selftest is only meaningful if it proves the exact commit that
         * triggered the workflow. Reachability alone is too weak: a fast selftest
         * can otherwise hit the previous Python process, or hit the new process
         * before its Unix socket exists.
         *
         * Lock order is deliberate:
         * - wait for the requested git HEAD before taking webhookDeployMutex, so
         *   an early selftest cannot block the deploy that will produce that HEAD;
         * - take webhookDeployMutex for in-process deploy hooks;
         * - take webhookSelfTestMutex, so multiple live audits never overlap;
         * - recheck HEAD under the lock, then wait for the UDS socket and call
         *   /api/selftest/run, which shares webhook-runtime.lock with backend and
         *   server_py runtime swaps plus Arcana's live E2E layer.
         */
        val selfTestPayload = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
        val newChatFlag = selfTestPayload?.get("new_chat")?.jsonPrimitive?.booleanOrNull
        val workflowUrl = selfTestPayload?.get("workflow_url")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val headSha = selfTestPayload?.get("head_sha")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.lowercase()
        if (headSha != null && !gitShaRegex.matches(headSha)) {
            respondText(
                text = """{"ok":false,"raw_error":"invalid head_sha"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest,
            )
            return
        }
        val readyDeadlineAtMs = System.currentTimeMillis() + LIVE_SELFTEST_REVISION_WAIT_SECONDS * 1000L
        val payloadBody = buildString {
            append("""{"new_chat": ${newChatFlag ?: false}""")
            append(""", "ready_deadline_at_ms": $readyDeadlineAtMs""")
            workflowUrl?.let { append(""", "workflow_url": "${it.escapeJson()}"""") }
            headSha?.let { append(""", "head_sha": "$it"""") }
            append("}")
        }
        val quotedPayloadBody = "'${payloadBody.replace("'", "'\\''")}'"
        val selfTestCmd =
            """$SERVER_PY_READY_CMD && curl -fsS -H 'Content-Type: application/json' -H 'X-GitHub-Event: manual-selftest' -d $quotedPayloadBody http://127.0.0.1/api/selftest/run"""

        recordSelfTestWorkflowStatus(
            workflowUrl, headSha,
            phase = if (headSha != null) "waiting_for_revision" else "waiting_for_browser",
            deadlineAtMs = readyDeadlineAtMs,
        )
        broadcastRunStarted(
            opsSocketHub,
            repoId = "server_py",
            label = "live selftest",
            detail = "Live browser/gRPC selftest running.",
            url = workflowUrl ?: SERVER_PY_SELF_TEST_ARTIFACT_URL,
        )
        val stdoutLines = mutableListOf<String>()
        val stderrLines = mutableListOf<String>()
        suspend fun run(command: String) = runWebhookCommand(matchedSlug, command, deploymentLog, stdoutLines, stderrLines)

        var rawError = "selftest webhook command failed"
        suspend fun runWhenReady(): Int {
            while (!webhookDeployMutex.tryLock()) {
                if (System.currentTimeMillis() >= readyDeadlineAtMs) {
                    rawError = "server_py selftest timed out waiting for the deployment lock"
                    return 124
                }
                delay(200)
            }
            try {
                if (System.currentTimeMillis() >= readyDeadlineAtMs) {
                    rawError = "server_py selftest readiness deadline expired"
                    return 124
                }
                return webhookSelfTestMutex.withLock {
                    val checkExit = if (headSha == null) 0 else run(serverPyHeadCmd(headSha, wait = false))
                    if (checkExit != 0) {
                        rawError = stderrLines.lastOrNull { it.startsWith("server_py HEAD mismatch:") } ?: "server_py checkout changed before selftest"
                        checkExit
                    } else {
                        run(selfTestCmd)
                    }
                }
            } finally {
                webhookDeployMutex.unlock()
            }
        }
        val exit = if (headSha == null) runWhenReady() else {
            val sha = headSha
            val waitExit = run(serverPyHeadCmd(sha, wait = true))
            if (waitExit != 0) {
                rawError = stderrLines.lastOrNull { it.startsWith("server_py HEAD superseded:") } ?: "server_py checkout did not reach requested head"
                waitExit
            } else {
                recordSelfTestWorkflowStatus(
                    workflowUrl, headSha, phase = "waiting_for_browser", deadlineAtMs = readyDeadlineAtMs,
                )
                runWhenReady()
            }
        }

        val stdoutBody = stdoutLines.joinToString("\n").trim()
        if (exit == 0) {
            val parsed = runCatching { json.parseToJsonElement(stdoutBody) }.getOrNull()
            if (parsed != null) {
                respondText(
                    text = stdoutBody,
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.OK,
                )
            } else {
                val preview = stdoutBody.ifBlank { "(empty)" }.escapeJson()
                recordSelfTestWorkflowStatus(workflowUrl, headSha, error = "non-json selftest webhook response")
                respondText(
                    text = """{"ok":false,"raw_error":"non-json selftest webhook response","preview":"$preview"}""",
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.BadGateway,
                )
            }
            return
        }

        val stderrBody = stderrLines.joinToString("\n").ifBlank { "(empty)" }.escapeJson()
        val stdoutPreview = stdoutBody.ifBlank { "(empty)" }.escapeJson()
        val headShaField = headSha?.let { ",\"head_sha\":\"$it\"" } ?: ""
        recordSelfTestWorkflowStatus(workflowUrl, headSha, error = rawError)
        respondText(
            text = """{"ok":false,"raw_error":"$rawError","exit_code":$exit$headShaField,"stderr":"$stderrBody","stdout":"$stdoutPreview"}""",
            contentType = ContentType.Application.Json,
            status = when {
                rawError.startsWith("server_py HEAD superseded:") || rawError.startsWith("server_py HEAD mismatch:") -> HttpStatusCode.Conflict
                exit == 124 -> HttpStatusCode.GatewayTimeout
                else -> HttpStatusCode.InternalServerError
            },
        )
        return
    }

    if (matchedSlug == "arcana-smoke") {
        if (arcanaSmokeWebhookSecret.isNullOrBlank() || request.headers[arcanaSmokeWebhookHeader]?.trim() != arcanaSmokeWebhookSecret) {
            log("⚠️ Rejected unauthorized arcana-smoke webhook.", deploymentLog)
            respondText(
                text = """{"ok":false,"raw_error":"unauthorized arcana-smoke webhook"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.Unauthorized,
            )
            return
        }

        val requestId = runCatching { json.parseToJsonElement(payload).jsonObject["request_id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        if (requestId != null && !arcanaRequestId.matches(requestId)) {
            respondText("Invalid Arcana request", status = HttpStatusCode.BadRequest)
            return
        }
        val command = profile.commands.single() + (requestId?.let { " $it" } ?: "")
        broadcastRunStarted(opsSocketHub, "arcana", ARCANA_PYRAMID_RUN_LABEL, "Arcana full pyramid running on the primary.", ARCANA_INGEST_ARTIFACT_URL)
        val stdoutLines = mutableListOf<String>()
        val stderrLines = mutableListOf<String>()
        val exit = webhookArcanaSmokeMutex.withLock {
            runWebhookCommand(matchedSlug, command, deploymentLog, stdoutLines, stderrLines)
        }
        val stdoutPreview = stdoutLines.joinToString("\n").trim().take(4_000).escapeJson()
        val stderrPreview = stderrLines.joinToString("\n").trim().take(4_000).escapeJson()
        respondText(
            text = """{"ok":${exit == 0},"exit_code":$exit,"stdout":"$stdoutPreview","stderr":"$stderrPreview"}""",
            contentType = ContentType.Application.Json,
            status = if (exit == 0) HttpStatusCode.OK else HttpStatusCode.InternalServerError,
        )
        return
    }

    respondText(
        "🙇 Deployment triggered for $matchedSlug!",
        status = HttpStatusCode.Accepted
    )

    if (matchedSlug == "default") {
        broadcastRunStarted(
            opsSocketHub,
            repoId = "backend",
            label = "deploy ${extractPushHeadSha(payload)?.take(7) ?: "pending"}",
            detail = "verifyServer, verifyDashboard-if-needed, installServer, local smoke.",
        )
    } else if (matchedSlug == "server-py") {
        broadcastRunStarted(opsSocketHub, "server_py", "unit tests", "Restarting server_py; unit tests queued.", SERVER_PY_UNIT_ARTIFACT_URL)
    }
    webhookDeployMutex.withLock {
        if (matchedSlug == "server-py") {
            log("◆ server_py restart waiting for webhook-sensitive work", deploymentLog)
            val ready = withWebhookRuntimeLock(onAcquired = { waitedMs ->
                log("✓ server_py runtime lock acquired in ${waitedMs}ms", deploymentLog)
            }) {
                profile.commands.all { runWebhookCommand(matchedSlug, it, deploymentLog) == 0 }
            }
            if (ready) runServerPyUnitTests(deploymentLog, opsSocketHub)
        } else {
            for (command in profile.commands) runWebhookCommand(matchedSlug, command, deploymentLog)
        }
    }
}

private fun broadcastRunStarted(opsSocketHub: OpsSocketHub, repoId: String, label: String, detail: String, url: String? = null) {
    opsSocketHub.broadcastRunStarted(
        repoId,
        TestRunSummaryDto(
            label = label,
            status = OpsStatusDto.WIP,
            timestampMs = System.currentTimeMillis(),
            detail = detail,
            url = url,
        ),
    )
}

private suspend fun runServerPyUnitTests(logFile: File, opsSocketHub: OpsSocketHub): Int {
    val startedAtMs = System.currentTimeMillis()
    val started = System.nanoTime()
    suspend fun sourceIdentity(): String? {
        val output = mutableListOf<String>()
        val exit = runWebhookCommand(
            slug = "server-py-unit-provenance",
            command = """cd $SERVER_PY_REPO_DIR && state=dirty; test -n "${'$'}(git status --porcelain --untracked-files=normal)" || state=clean; printf '%s:%s:%s' "${'$'}(git rev-parse HEAD)" "${'$'}(git rev-parse HEAD^{tree})" "${'$'}state"""",
            logFile = logFile,
            stdoutLines = output,
        )
        return output.joinToString("").trim().takeIf { exit == 0 && it.isNotEmpty() }
    }
    val sourceStart = sourceIdentity()
    val junitFile = File.createTempFile("server-py-unit-", ".xml")
    val stdout = mutableListOf<String>()
    val stderr = mutableListOf<String>()
    val exit = runWebhookCommand(
        slug = "server-py-unit",
        command = "cd $SERVER_PY_REPO_DIR || exit 1; venv/bin/python -m pip show coverage >/dev/null 2>&1 || venv/bin/python -m pip install coverage || exit 1; set +e; venv/bin/python -m coverage erase; venv/bin/python -m coverage run --source=. --omit='tests/*' -m pytest -m unit -q --junitxml='${junitFile.absolutePath}'; rc=${'$'}?; venv/bin/python -m coverage report --format=total || true; exit ${'$'}rc",
        logFile = logFile,
        stdoutLines = stdout,
        stderrLines = stderr,
    )
    val sourceEnd = sourceIdentity()
    val finishedAtMs = System.currentTimeMillis()
    val stable = sourceStart != null && sourceStart == sourceEnd && sourceStart.endsWith(":clean")
    val lines = stdout + stderr
    val status = if (exit == 0 && stable) OpsStatusDto.OK else OpsStatusDto.FAIL
    val summary = lines.asReversed()
        .map(String::trim)
        .firstOrNull { line -> line.contains(" passed") || line.contains(" failed") || line.contains(" error") }
        ?: "pytest exit=$exit"
    val detail = if (stable) summary else "$summary; source provenance unstable"
    val durationMs = (System.nanoTime() - started) / 1_000_000.0
    val coveragePct = lines.coveragePct()
    val artifact = (junitArtifact(
        label = "unit tests",
        sources = listOf(JunitEvidenceSource(file = junitFile)),
        timestampMs = startedAtMs,
        durationMs = durationMs,
        detail = detail,
        coveragePct = coveragePct,
    ) ?: TestArtifactDto(
        label = "unit tests",
        timestampMs = startedAtMs,
        durationMs = durationMs,
        detail = detail,
        coveragePct = coveragePct,
    )).copy(
        status = status,
        provenance = EvidenceProvenanceDto(
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            sourceStart = sourceStart,
            sourceEnd = sourceEnd,
            stable = stable,
        ),
    )
    junitFile.delete()
    serverPyUnitFile.writeText(json.encodeToString(artifact))
    appendRunHistory(serverPyUnitHistoryFile, artifact.toRunSummary(SERVER_PY_UNIT_ARTIFACT_URL))
    opsSocketHub.broadcastSummary()
    return exit
}

private suspend fun runWebhookCommand(
    slug: String,
    command: String,
    logFile: File,
    stdoutLines: MutableList<String>? = null,
    stderrLines: MutableList<String>? = null,
): Int {
    val capture: (suspend (String, Boolean) -> Unit)? =
        if (stdoutLines == null && stderrLines == null) null
        else { line, isError -> (if (isError) stderrLines else stdoutLines)?.add(line) }

    log("Running command for $slug: '$command'", logFile)
    val exit = command.shell(logFile = logFile, onLine = capture)
    val ok = exit == 0
    log("${if (ok) "✅ SUCCESS" else "❌ FAILURE"} ($slug): '$command' ${if (ok) "executed" else "failed"} (exit=$exit).", logFile)
    return exit
}

private fun extractRepoFullName(payload: String): String? = runCatching {
    json.parseToJsonElement(payload)
        .jsonObject["repository"]
        ?.jsonObject
        ?.get("full_name")
        ?.jsonPrimitive
        ?.content
}.getOrNull()

private fun extractPushHeadSha(payload: String): String? = runCatching {
    json.parseToJsonElement(payload)
        .jsonObject["after"]
        ?.jsonPrimitive
        ?.contentOrNull
        ?.trim()
        ?.lowercase()
        ?.takeIf { gitShaRegex.matches(it) }
}.getOrNull()

private fun String.escapeJson(): String = buildString {
    for (ch in this@escapeJson) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}

private fun List<String>.coveragePct(): Double? = asReversed()
    .firstNotNullOfOrNull { it.trim().removeSuffix("%").toDoubleOrNull()?.takeIf { pct -> pct in 0.0..100.0 } }

private fun serverPyHeadCmd(headSha: String, wait: Boolean): String =
    if (wait) {
        """timeout $LIVE_SELFTEST_REVISION_WAIT_SECONDS bash -c '
            cd $SERVER_PY_REPO_DIR || exit 1
            while current=$(git rev-parse HEAD); do
                if [ "${'$'}current" = "$headSha" ]; then exit 0; fi
                if git merge-base --is-ancestor "$headSha" "${'$'}current" 2>/dev/null; then
                    echo "server_py HEAD superseded: expected=$headSha current=${'$'}current" >&2
                    exit 2
                fi
                echo "waiting for server_py HEAD $headSha (current=${'$'}current)" >&2
                sleep 3
            done
            exit 1'""".trimIndent()
    } else
        """cd $SERVER_PY_REPO_DIR && current=${'$'}(git rev-parse HEAD) && [ "${'$'}current" = "$headSha" ] || { echo "server_py HEAD mismatch: expected $headSha current=${'$'}current" >&2; exit 1; }"""
