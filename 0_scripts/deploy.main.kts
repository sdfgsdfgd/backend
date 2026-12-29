#!/usr/bin/env kotlin

import java.io.File
import java.io.RandomAccessFile
import java.io.StringReader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.net.Socket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.system.exitProcess
import org.xml.sax.InputSource

val app: String = "backend"
val service: String = "backend.service"
val port: Int = 80
val postgresPort: Int = 5432
val javaHome: String = "/usr/lib/jvm/java-21-openjdk-amd64"
val arcanaCheckout: String = "~/Desktop/py/arcana"
val arcanaUnitTests: String = "z_tests_n_benchmarks/unit"
val arcanaIntegrationTests: String = "z_tests_n_benchmarks/integration"
val arcanaE2eTests: String = "z_tests_n_benchmarks/e2e"
val arcanaBenchmarkTests: String = "z_tests_n_benchmarks/benchmarks"
val arcanaIngestArtifactUrl: String = "/api/ops/artifacts/arcana-ingest.json"
fun arcanaLayerArtifactUrl(label: String): String = "/api/ops/artifacts/arcana-$label.json"
val root: File = File(".").canonicalFile
val home: File = File(System.getProperty("user.home"))
val frontendNextEnvFiles: List<File> = listOf(
    home.resolve("Desktop/FE/frontend-next/.env.development"),
    home.resolve("Desktop/FE/frontend-next/.env.local"),
    home.resolve("Desktop/FE/frontend-next/.env.production"),
    home.resolve("Desktop/FE/frontend-next/.env"),
)
val logs: File = root.resolve("0_scripts/logs").apply { mkdirs() }
val deployLog: File = logs.resolve("deploy.log").apply { if (!exists()) createNewFile() }
val deployHistory: File = logs.resolve("deploy-history.jsonl").apply { if (!exists()) createNewFile() }
val buildLog: File = logs.resolve("build.log").apply { if (!exists()) createNewFile() }
val appLog: File = logs.resolve("app.log").apply { if (!exists()) createNewFile() }
val lockFile: File = logs.resolve("deploy.lock")
val runtimeLockFile: File = logs.resolve("webhook-runtime.lock")
val scriptPath: String = "0_scripts/deploy.main.kts"
val scriptFile: File = root.resolve(scriptPath)
val syncFromEnv: String = "BACKEND_DEPLOY_SYNC_FROM"
val dashboardWebArtifact: File = root.resolve("dashboard/web/build/dist/wasmJs/productionExecutable/dashboard-web.js")
val dashboardInputs: List<String> = listOf(
    "dashboard",
    "core/src/commonMain",
    "core/build.gradle.kts",
    "gradle/libs.versions.toml",
    "gradle.properties",
    "settings.gradle.kts",
    "build.gradle.kts",
)
val localDbCompose: File = root.resolve("ops/local/postgres.compose.yml")
val bin: String = root.resolve("server/build/install/server/bin/server").canonicalPath
val timeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
val dockerCompose: String by lazy {
    when {
        run("docker compose version", null, check = false, quiet = true).code == 0 -> "docker compose"
        run("docker-compose version", null, check = false, quiet = true).code == 0 -> "docker-compose"
        else -> fail("Docker Compose is required for local foreground deploy.")
    }
}
data class Result(val code: Int, val out: String)

class ScriptFailure(message: String) : RuntimeException(message)

fun now(): String = LocalDateTime.now().format(timeFormat)

fun log(mark: String, message: String, file: File? = deployLog) {
    val line = "$mark $message"
    println(line)
    file?.appendText("[${now()}] $line\n")
}

fun run(command: String, file: File? = deployLog, check: Boolean = true, quiet: Boolean = false): Result {
    if (!quiet) log("▸", command, file)
    val p = ProcessBuilder("bash", "-lc", command)
        .directory(root)
        .redirectErrorStream(true)
        .start()
    val out = StringBuilder()
    p.inputStream.bufferedReader().useLines { lines ->
        lines.forEach {
            if (!quiet) println("│ $it")
            out.appendLine(it)
            file?.appendText("│ $it\n")
        }
    }
    val code = p.waitFor()
    if (!quiet) log(if (code == 0) "✓" else "✗", "exit=$code", file)
    if (check && code != 0) error("exit=$code: $command")
    return Result(code, out.toString())
}

fun q(command: String): String = run(command, file = null, check = false, quiet = true).out.trim()

fun head(): String = q("git rev-parse HEAD 2>/dev/null || true")

fun fail(s: String): Nothing {
    log("✗", s)
    throw ScriptFailure(s)
}

fun String.shellQuote(): String = "'${replace("'", "'\\''")}'"

fun readDotenv(file: File): Map<String, String> =
    file.takeIf(File::isFile)
        ?.readLines()
        ?.mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isBlank() || trimmed.startsWith('#') || '=' !in trimmed) return@mapNotNull null
            val key = trimmed.substringBefore('=').trim().takeIf { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) } ?: return@mapNotNull null
            val value = trimmed.substringAfter('=').trim().substringBefore(" #").removeSurrounding("\"").removeSurrounding("'")
            key to value
        }
        ?.toMap()
        .orEmpty()

fun ProcessBuilder.addLocalGithubOauthEnv() {
    val env = environment()
    val frontendEnv = frontendNextEnvFiles
        .asSequence()
        .map(::readDotenv)
        .firstOrNull { !it["GITHUB_CLIENT_ID"].isNullOrBlank() && !it["GITHUB_CLIENT_SECRET"].isNullOrBlank() }
        ?: return
    if (env["OPS_GITHUB_OAUTH_CLIENT_SECRET"].isNullOrBlank()) {
        env["OPS_GITHUB_OAUTH_CLIENT_ID"] = frontendEnv.getValue("GITHUB_CLIENT_ID")
        env["OPS_GITHUB_OAUTH_CLIENT_SECRET"] = frontendEnv.getValue("GITHUB_CLIENT_SECRET")
    }
    env.putIfAbsent("OPS_AUTH_PUBLIC_BASE_URL", "http://localhost")
    env.putIfAbsent("OPS_AUTH_CALLBACK_PATH", "/api/auth/callback/github")
    env.putIfAbsent("OPS_AUTH_DEFAULT_RETURN_TO", "http://localhost:8080/")
}

fun String.jsonString(): String = buildString {
    append('"')
    for (ch in this@jsonString) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch < ' ') append("\\u${ch.code.toString(16).padStart(4, '0')}") else append(ch)
        }
    }
    append('"')
}

fun List<String>.shellPathspec(): String = joinToString(" ") { it.shellQuote() }

fun portPid(): String? = listOf(
    "lsof -tiTCP:$port -sTCP:LISTEN 2>/dev/null | head -n1",
    "ss -ltnp 'sport = :$port' 2>/dev/null | sed -n 's/.*pid=\\([0-9][0-9]*\\).*/\\1/p' | head -n1",
    "sudo ss -ltnp 'sport = :$port' 2>/dev/null | sed -n 's/.*pid=\\([0-9][0-9]*\\).*/\\1/p' | head -n1",
).firstNotNullOfOrNull { q(it).takeIf(String::isNotBlank) }

fun localDb(command: String, check: Boolean = true, quiet: Boolean = false): Result =
    run("$dockerCompose -f ${localDbCompose.absolutePath.shellQuote()} $command", check = check, quiet = quiet)

fun execStart(): String? = run("systemctl show -p ExecStart --value $service 2>/dev/null", null, check = false, quiet = true)
    .takeIf { it.code == 0 }
    ?.out
    ?.trim()
    ?.takeIf { it.isNotBlank() }

fun serviceMode(): String = execStart()?.let {
    when {
        "server/build/install/server/bin/server" in it -> "runtime"
        "deploy.main.kts" in it -> "legacy"
        else -> "other"
    }
} ?: "none"

fun insideBackendService(): Boolean = runCatching { File("/proc/self/cgroup").readText().contains(service) }.getOrDefault(false)

fun portOpen(): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_000) }
}.isSuccess

fun waitPort(seconds: Long = 30) {
    log("◆", "waiting for 127.0.0.1:$port")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (System.nanoTime() < deadline) {
        if (portOpen()) return log("✓", "$app is listening on port $port")
        Thread.sleep(1_000)
    }
    fail("$app did not open port $port within ${seconds}s")
}

fun smoke(name: String, url: String, expect: String = "[ OK ]") {
    log("◆", "$name: $url")
    val result = run("curl -fsS --max-time 10 ${url.shellQuote()}", check = false, quiet = true)
    if (result.code != 0) fail("$name failed: exit=${result.code}")
    if (expect !in result.out) fail("$name failed: unexpected response: ${result.out.trim().take(200)}")
    log("✓", "$name passed")
}

fun localSmoke() {
    waitPort()
    smoke("local /test", "http://127.0.0.1:$port/test")
    smoke("local /metrics/security", "http://127.0.0.1:$port/metrics/security", "backend_request_event_class_total")
}

fun publicSmoke() {
    smoke("public smoke", "https://sdfgsdfg.net/test")
}

fun gitIdentity(directory: String): String = run(
    """cd $directory && state=dirty; test -n "${'$'}(git status --porcelain --untracked-files=normal)" || state=clean; printf '%s:%s:%s' "${'$'}(git rev-parse HEAD)" "${'$'}(git rev-parse HEAD^{tree})" "${'$'}state"""",
    quiet = true,
).out.trim()

fun gitBlob(directory: String, path: String): String = run("cd $directory && git hash-object -- ${path.shellQuote()}", quiet = true).out.trim()

fun Map<String, String>.jsonObject(): String = entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
    "${key.jsonString()}:${value.jsonString()}"
}

fun arcanaSmoke(adopted: String? = null, requestId: String? = null): Unit = if (!File("/run/backend-fleet/node-id").isFile) {
    require(adopted == null) { "Adoption validation runs on the serving node" }
    val remote = "cd ~/Desktop/kotlin/backend && exec ~/.sdkman/candidates/kotlin/current/bin/kotlin $scriptPath arcana-smoke" +
        (requestId?.let { " " + it.shellQuote() } ?: "")
    run("python3 ops/fleet/client.py primary bash -c ${remote.shellQuote()}")
    Unit
} else withRuntimeLock("Arcana validation") {
    check(File("/run/backend-fleet/primary").isFile) { "Arcana validation requires the fleet primary" }
    if (adopted == null) {
        runArcanaLayers(arcanaCheckout, requestId)
    } else {
        require(adopted.matches(Regex("[0-9a-f]{40}")))
        val receipt = logs.resolve("arcana-revisions/$adopted/stable.json")
        if (receipt.isFile) return@withRuntimeLock log("✓", "Arcana $adopted already validated")
        val checkout = Files.createTempDirectory(home.resolve("Desktop/py").toPath(), "arcana-adopt-").toFile()
        val target = checkout.path.shellQuote()
        try {
            run("git -C $arcanaCheckout worktree add --detach $target $adopted")
            val sameEnvironment = run("cd $arcanaCheckout && cmp -s requirements.txt $target/requirements.txt && test -x .venv/bin/python",
                check = false, quiet = true).code == 0
            runArcanaLayers(target, venv = if (sameEnvironment) "$arcanaCheckout/.venv" else "$target/.venv")
        } finally {
            run("git -C $arcanaCheckout worktree remove --force $target", check = false)
            Files.deleteIfExists(checkout.toPath())
        }
    }
}

fun runArcanaLayers(arcanaDir: String, requestId: String? = null, venv: String = "$arcanaDir/.venv") {
    val python = "$venv/bin/python"
    require(requestId == null || requestId.matches(Regex("[0-9a-f]{32}")))
    val host = System.getenv("FLEET_NODE_NAME") ?: q("hostname -s 2>/dev/null || hostname")
    log("◆", "Arcana full pyramid on $host")
    fun evidenceIdentity() = gitIdentity(arcanaDir) to mapOf(
        "server_py" to gitIdentity("~/Desktop/py/server_py"),
        "server_py/_4_models.py" to gitBlob("~/Desktop/py/server_py", "_4_models.py"),
        "publisher_backend" to gitIdentity("~/Desktop/kotlin/backend"),
        "capability_ledger" to gitBlob(arcanaDir, "z_tests_n_benchmarks/ledgers/capability_contracts.json"),
    )
    val startedAtMs = System.currentTimeMillis()
    val (sourceStart, dependenciesStart) = evidenceIdentity()
    val head = sourceStart.substringBefore(':')
    // Snapshot identity lets backend enrich cases from the ledger without projecting later taxonomy changes onto this run.
    val ledgerSha = run("cd $arcanaDir && sha256sum z_tests_n_benchmarks/ledgers/capability_contracts.json", quiet = true)
        .out.substringBefore(' ').trim().takeIf(String::isNotBlank)
    val started = System.nanoTime()
    run(
        """
        set -euo pipefail
        cd $arcanaDir
        if [ ! -x $python ]; then
          python3 -m venv $venv
          $python -m pip install --upgrade pip
          $python -m pip install -r requirements.txt
        fi
        $python -m pip show coverage >/dev/null 2>&1 || $python -m pip install coverage
        """.trimIndent(),
    )
    val toolchain = run("cd $arcanaDir && $python --version && $python -m pytest --version", quiet = true)
        .out.lineSequence().filter(String::isNotBlank).joinToString(" | ")

    run("cd $arcanaDir && $python -m coverage erase")

    data class Layer(val label: String, val paths: String, val coverage: Boolean = false, val appendCoverage: Boolean = false)
    data class LayerCase(val scope: String?, val name: String, val status: String, val durationMs: Long?, val detail: String?)
    fun junitCases(xml: String): List<LayerCase> = runCatching {
        val document = DocumentBuilderFactory.newInstance()
            .apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        val nodes = document.getElementsByTagName("testcase")
        (0 until nodes.length).mapNotNull { index ->
            val node = nodes.item(index) as? org.w3c.dom.Element ?: return@mapNotNull null
            val className = node.getAttribute("classname").takeIf { it.isNotBlank() }
            val name = node.getAttribute("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val failure = node.getElementsByTagName("failure").item(0) as? org.w3c.dom.Element
            val error = node.getElementsByTagName("error").item(0) as? org.w3c.dom.Element
            val skipped = node.getElementsByTagName("skipped").item(0) as? org.w3c.dom.Element
            val detailNode = failure ?: error ?: skipped
            val status = when {
                failure != null || error != null -> "FAIL"
                skipped != null -> "WARN"
                else -> "OK"
            }
            LayerCase(
                scope = className,
                name = name,
                status = status,
                durationMs = node.getAttribute("time").toDoubleOrNull()?.let { (it * 1_000).toLong() },
                detail = detailNode?.let {
                    listOfNotNull(it.getAttribute("message").takeIf(String::isNotBlank), it.textContent?.trim()?.take(600))
                        .joinToString("\n")
                        .takeIf(String::isNotBlank)
                },
            )
        }
    }.getOrElse { emptyList() }

    data class LayerResult(val layer: Layer, val code: Int, val out: String, val durationMs: Long) {
        val junitXml: String? = out
            .substringAfter("__ARCANA_JUNIT_START__", missingDelimiterValue = "")
            .substringBefore("__ARCANA_JUNIT_END__", missingDelimiterValue = "")
            .trim()
            .takeIf { it.isNotBlank() }
        val output: String = out.substringBefore("__ARCANA_JUNIT_START__")
        val status: String = if (code == 0) "OK" else "FAIL"
        val summary: String = output.lineSequence()
            .map(String::trim)
            .lastOrNull { it.contains(" passed") || it.contains(" failed") || it.contains(" error") }
            ?: "pytest exit=$code"
        val passed: Int? = Regex("""(\d+)\s+passed""").find(summary)?.groupValues?.get(1)?.toIntOrNull()
        val cases: List<LayerCase> = junitXml?.let(::junitCases).orEmpty()
    }

    fun runLayer(layer: Layer): LayerResult {
        val layerStarted = System.nanoTime()
        val command = if (layer.coverage) {
            val append = if (layer.appendCoverage) "--append " else ""
            """
            set -euo pipefail
            cd $arcanaDir
            xml=${'$'}(mktemp)
            set +e
            $python -m coverage run ${append}--source=. --omit='z_tests_n_benchmarks/*' -m pytest ${layer.paths} -q --junitxml "${'$'}xml"
            rc=${'$'}?
            printf '\n__ARCANA_JUNIT_START__\n'
            cat "${'$'}xml" 2>/dev/null || true
            printf '\n__ARCANA_JUNIT_END__\n'
            rm -f "${'$'}xml"
            exit ${'$'}rc
            """.trimIndent()
        } else {
            """
            set -euo pipefail
            cd $arcanaDir
            xml=${'$'}(mktemp)
            set +e
            $python -m pytest ${layer.paths} -q --junitxml "${'$'}xml"
            rc=${'$'}?
            printf '\n__ARCANA_JUNIT_START__\n'
            cat "${'$'}xml" 2>/dev/null || true
            printf '\n__ARCANA_JUNIT_END__\n'
            rm -f "${'$'}xml"
            exit ${'$'}rc
            """.trimIndent()
        }
        val result = run("export ARCANA_VENV=$venv\n$command", check = false)
        return LayerResult(layer, result.code, result.out, (System.nanoTime() - layerStarted) / 1_000_000)
    }

    val layers = listOf(
        Layer("unit", arcanaUnitTests, coverage = true),
        Layer("integration", arcanaIntegrationTests, coverage = true, appendCoverage = true),
        Layer("e2e", arcanaE2eTests),
        Layer("benchmarks", arcanaBenchmarkTests),
    )
    val results = layers.map(::runLayer)
    val coveragePct = run("cd $arcanaDir && $python -m coverage report --format=total", check = false, quiet = true)
        .out
        .lineSequence()
        .mapNotNull { it.trim().removeSuffix("%").toDoubleOrNull()?.takeIf { pct -> pct in 0.0..100.0 } }
        .lastOrNull()
    val (sourceEnd, dependenciesEnd) = evidenceIdentity()
    val unchanged = sourceStart == sourceEnd && dependenciesStart == dependenciesEnd
    val clean = listOf(sourceStart, dependenciesStart.getValue("server_py"), dependenciesStart.getValue("publisher_backend")).all { it.endsWith(":clean") }
    val evidenceStable = unchanged && clean
    val finishedAtMs = System.currentTimeMillis()
    val provenance = listOf(
        "\"host\":${run("hostname -f 2>/dev/null || hostname", quiet = true).out.trim().jsonString()}",
        "\"started_at_ms\":$startedAtMs",
        "\"finished_at_ms\":$finishedAtMs",
        "\"source_start\":${sourceStart.jsonString()}",
        "\"source_end\":${sourceEnd.jsonString()}",
        "\"dependencies_start\":${dependenciesStart.jsonObject()}",
        "\"dependencies_end\":${dependenciesEnd.jsonObject()}",
        "\"stable\":$evidenceStable",
        "\"toolchain\":${toolchain.jsonString()}",
    ).joinToString(prefix = "{", postfix = "}")
    val runDir = logs.resolve("arcana-revisions/$head/$startedAtMs").apply { mkdirs() }
    fun writeLayerArtifact(result: LayerResult) {
        val cases = result.cases.joinToString(prefix = "[", postfix = "]") { case ->
            listOfNotNull(
                case.scope?.let { "\"scope\":${it.jsonString()}" },
                "\"name\":${case.name.jsonString()}",
                "\"status\":${case.status.jsonString()}",
                case.durationMs?.let { "\"duration_ms\":$it" },
                case.detail?.let { "\"detail\":${it.jsonString()}" },
            ).joinToString(prefix = "{", postfix = "}")
        }
        val fileName = "arcana-${result.layer.label}.json"
        val artifactStatus = if (result.code == 0 && evidenceStable) "OK" else "FAIL"
        val artifact = listOfNotNull(
            "\"label\":${result.layer.label.jsonString()}",
            "\"paths\":${result.layer.paths.jsonString()}",
            "\"status\":${artifactStatus.jsonString()}",
            "\"timestamp_ms\":$startedAtMs",
            "\"duration_ms\":${result.durationMs}",
            "\"summary\":${result.summary.jsonString()}",
            "\"output_tail\":${result.output.takeLast(12_000).jsonString()}",
            "\"source_revision\":${head.jsonString()}",
            ledgerSha?.let { "\"ledger_sha\":${it.jsonString()}" },
            "\"cases\":$cases",
            "\"provenance\":$provenance",
        ).joinToString(prefix = "{", postfix = "}")
        runDir.resolve(fileName).writeText(artifact)
        // Existing direct artifact consumers follow the currently adopted checkout.
        if (run("cd $arcanaCheckout && git rev-parse HEAD", quiet = true).out.trim() == head) {
            val temp = Files.createTempFile(logs.toPath(), "arcana-layer-", ".tmp")
            try {
                Files.writeString(temp, artifact)
                Files.move(temp, logs.resolve(fileName).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { Files.deleteIfExists(temp) }
        }
    }
    results.forEach(::writeLayerArtifact)
    val durationMs = (System.nanoTime() - started) / 1_000_000
    val status = if (results.any { it.code != 0 } || !evidenceStable) "FAIL" else "OK"
    val totalPassed = results.mapNotNull { it.passed }.takeIf { it.size == results.size && status == "OK" }?.sum()
    val testSummary = totalPassed?.let { "$it passed" } ?: results.joinToString("; ") { "${it.layer.label}: ${it.summary}" }
    val summary = when {
        !unchanged -> "$testSummary; source/dependency changed during run"
        !clean -> "$testSummary; source/dependency worktree dirty"
        else -> testSummary
    }
    val detail = "$summary on $host @${head.take(7)}"
    val coverageField = coveragePct?.let { "\"coverage_pct\":${String.format(Locale.US, "%.1f", it)}" }
    fun layerPayload(result: LayerResult): String = listOfNotNull(
        "\"label\":${result.layer.label.jsonString()}",
        "\"status\":${(if (result.code == 0 && evidenceStable) "OK" else "FAIL").jsonString()}",
        "\"duration_ms\":${result.durationMs}",
        "\"detail\":${result.summary.jsonString()}",
        "\"artifact_url\":${(arcanaLayerArtifactUrl(result.layer.label) + "?revision=$head&run=$startedAtMs").jsonString()}",
    ).joinToString(prefix = "{", postfix = "}")

    val payload = listOfNotNull(
        "\"status\":${status.jsonString()}",
        "\"label\":\"arcana full pyramid\"",
        "\"timestamp_ms\":$startedAtMs",
        "\"duration_ms\":$durationMs",
        "\"detail\":${detail.jsonString()}",
        "\"url\":${(arcanaIngestArtifactUrl + "?revision=$head&run=$startedAtMs").jsonString()}",
        requestId?.let { "\"request_id\":${it.jsonString()}" },
        coverageField,
        "\"runs\":[${results.joinToString(",") { layerPayload(it) }}]",
        "\"provenance\":$provenance",
    ).joinToString(prefix = "{", postfix = "}")
    runDir.resolve("receipt.json").writeText(payload)
    check(File("/run/backend-fleet/primary").isFile) { "Fleet ownership changed before Arcana publication" }
    run("curl -fsS -X POST http://127.0.0.1/api/ops/ingest/arcana -H 'Content-Type: application/json' --data-binary ${payload.shellQuote()}")
    if (status != "OK") fail("Arcana full pyramid failed on $host: $summary")
    log("✓", "Arcana full pyramid passed on $host: $summary")
}

fun localTests() {
    gradle(":verifyServer :installServer")
    if (portOpen()) {
        log("◆", "using existing local backend for tests")
        localSmoke()
        return
    }
    startLocalDb()
    val process = runCatching {
        log("◆", "starting temporary local backend: $bin", appLog)
        startBackendProcess(console = false)
    }.getOrElse {
        stopLocalDb()
        throw it
    }
    try {
        localSmoke()
    } finally {
        stopBackendProcess(process)
        stopLocalDb()
    }
}

fun allTests() {
    localTests()
    gradle(":verifyDashboard")
    publicSmoke()
    arcanaSmoke()
}

fun appendDeployHistory(
    mode: String,
    durationMs: Long,
    status: String = "OK",
    detail: String = "verifyServer, verifyDashboard-if-needed, installServer, local smoke",
) {
    val head = q("git rev-parse --short HEAD 2>/dev/null || true").ifBlank { "unknown" }
    deployHistory.appendText(
        listOf(
            "\"repo\":\"backend\"",
            "\"label\":${"deploy $head".jsonString()}",
            "\"status\":${status.jsonString()}",
            "\"timestamp_ms\":${System.currentTimeMillis()}",
            "\"duration_ms\":$durationMs",
            "\"head\":${head.jsonString()}",
            "\"mode\":${mode.jsonString()}",
            "\"detail\":${detail.jsonString()}",
        ).joinToString(prefix = "{", postfix = "}\n"),
    )
}

fun stopPort() {
    val pid = portPid() ?: return log("⚠", "$app is not listening on port $port")
    log("◆", "stopping $app pid=$pid")
    run("kill -15 $pid", check = false)
    repeat(20) {
        if (run("ps -p $pid -o pid= >/dev/null 2>&1", null, check = false, quiet = true).code != 0) {
            log("✓", "stopped $app pid=$pid")
            return
        }
        Thread.sleep(1_000)
    }
    log("⚠", "graceful stop timed out; sending SIGKILL to pid=$pid")
    run("kill -9 $pid", check = false)
}

fun startLocalDb() {
    if (!localDbCompose.exists()) fail("Missing local Postgres compose file: ${localDbCompose.absolutePath}")
    log("◆", "starting local postgres")
    localDb("up -d postgres")
    log("◆", "waiting for local postgres on 127.0.0.1:$postgresPort")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
    while (System.nanoTime() < deadline) {
        if (localDb("exec -T postgres pg_isready -U x -d x", check = false, quiet = true).code == 0) {
            return log("✓", "local postgres is ready")
        }
        Thread.sleep(1_000)
    }
    fail("local postgres did not become ready within 45s")
}

fun stopLocalDb() {
    if (!localDbCompose.exists()) return
    log("◆", "stopping local postgres")
    localDb("down --volumes --remove-orphans", check = false)
}

fun startBackendProcess(console: Boolean): Process {
    if (!File(bin).exists()) fail("Missing runtime script: $bin. Run deploy first.")
    return ProcessBuilder(bin)
        .directory(root)
        .redirectErrorStream(true)
        .also {
            it.environment().putIfAbsent("JAVA_HOME", javaHome)
            it.environment().putIfAbsent("LOG_DIR", logs.absolutePath)
            it.environment()["BACKEND_ENV"] = "local"
            it.environment()["PATH"] = "$javaHome/bin:${System.getenv("PATH").orEmpty()}"
            it.addLocalGithubOauthEnv()
            if (console) it.inheritIO() else it.redirectOutput(ProcessBuilder.Redirect.appendTo(appLog))
        }
        .start()
}

fun stopBackendProcess(process: Process) {
    if (!process.isAlive) return
    log("◆", "stopping $app process pid=${process.pid()}", appLog)
    process.destroy()
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
        log("⚠", "process did not stop; killing pid=${process.pid()}", appLog)
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}

fun foreground(start: Long, mode: String): Nothing {
    startLocalDb()
    log("◆", "starting $app in foreground: $bin", appLog)
    val process = runCatching { startBackendProcess(console = true) }
        .getOrElse {
            stopLocalDb()
            throw it
        }
    val stopped = AtomicBoolean(false)
    fun stopForeground() {
        if (!stopped.compareAndSet(false, true)) return
        stopBackendProcess(process)
        stopLocalDb()
    }
    val stopHook = Thread(::stopForeground)
    Runtime.getRuntime().addShutdownHook(stopHook)
    localSmoke()
    runCatching {
        appendDeployHistory(
            mode = mode,
            durationMs = (System.nanoTime() - start) / 1_000_000,
            detail = "Local health probes passed.",
        )
    }.onFailure { log("⚠", "could not write local preview history: ${it.message}") }
    val exit = process.waitFor()
    runCatching { Runtime.getRuntime().removeShutdownHook(stopHook) }
    stopForeground()
    exitProcess(exit)
}

fun systemctl(action: String) = run("sudo systemctl --no-ask-password $action $service")

fun startService() {
    systemctl("reset-failed")
    systemctl("start")
}

// X workers are children of the running service. A timer or a stale receipt cannot prove they exited.
fun backendHasWorkers(): Boolean {
    val pid = run("systemctl show --property=MainPID --value $service", null, quiet = true).out.trim().toLong()
    if (pid == 0L) return false
    val backend = ProcessHandle.of(pid).orElse(null) ?: return false
    return backend.children().use { children -> children.anyMatch { it.isAlive } }
}

fun stopForDeploy() {
    val marker = runCatching {
        val invocation = q("systemctl show --property=InvocationID --value $service")
            .takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return@runCatching null
        val runtimeLogs = System.getenv("LOG_DIR")?.takeIf(String::isNotBlank)?.let(::File) ?: logs
        val directory = runtimeLogs.resolve("session-runtimes").apply { mkdirs() }
        val target = directory.resolve("deploy-$invocation.json")
        val staged = Files.createTempFile(directory.toPath(), ".deploy-", ".tmp")
        try {
            Files.writeString(staged, "{\"revision\":${head().jsonString()},\"timestampMs\":${System.currentTimeMillis()}}")
            Files.move(staged, target.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staged)
        }
        target
    }.onFailure { log("⚠", "Could not record deployment stop: ${it.message}") }.getOrNull()
    try {
        systemctl("stop")
    } catch (error: Exception) {
        marker?.delete()
        throw error
    }
}

fun gradle(tasks: String) = run("./gradlew $tasks --warning-mode all", buildLog)

fun scriptChanged(from: String, to: String): Boolean =
    from.isNotBlank() && to.isNotBlank() && from != to &&
        run("git diff --name-only ${from.shellQuote()} ${to.shellQuote()} -- $scriptPath", null, check = false, quiet = true)
            .out
            .lineSequence()
            .any { it == scriptPath }

fun changedIn(from: String, to: String, paths: List<String>): Boolean =
    from.isNotBlank() && to.isNotBlank() && from != to &&
        run("git diff --name-only ${from.shellQuote()} ${to.shellQuote()} -- ${paths.shellPathspec()}", null, check = false, quiet = true)
            .out
            .lineSequence()
            .any(String::isNotBlank)

fun dirtyIn(paths: List<String>): Boolean =
    run("git status --porcelain -- ${paths.shellPathspec()}", null, check = false, quiet = true)
        .out
        .lineSequence()
        .any(String::isNotBlank)

fun dashboardVerificationReason(from: String, to: String): String? {
    if (!dashboardWebArtifact.isFile) return "missing artifact"
    if (changedIn(from, to, dashboardInputs)) return "dashboard inputs changed"
    if (dirtyIn(dashboardInputs)) return "dirty dashboard inputs"
    val artifactMs = dashboardWebArtifact.lastModified()
    val stale = dashboardInputs.asSequence()
        .map(root::resolve)
        .flatMap { if (it.isDirectory) it.walkTopDown().onEnter { dir -> dir.name != "build" } else sequenceOf(it) }
        .any { it.isFile && it.lastModified() > artifactMs }
    return if (stale) "dashboard artifact older than inputs" else null
}

fun verifyDashboardIfNeeded(from: String, to: String) {
    val reason = dashboardVerificationReason(from, to) ?: return log("✓", "dashboard artifact is current")
    log("◆", "verifying dashboard: $reason")
    gradle(":verifyDashboard")
}

fun kotlinRunner(): String =
    sequenceOf(
        q("command -v kotlin || true"),
        System.getenv("KOTLIN_HOME")?.let { "$it/bin/kotlin" }.orEmpty(),
        File(System.getProperty("user.home"), ".sdkman/candidates/kotlin/current/bin/kotlin").path,
    )
        .filter(String::isNotBlank)
        .firstOrNull { File(it).canExecute() }
        ?: fail("Could not find executable kotlin runner for deploy reload.")

fun reloadDeploy(command: String, syncFrom: String): Nothing {
    log("◆", "$scriptPath changed during git sync; restarting updated deploy script")
    val process = ProcessBuilder(kotlinRunner(), scriptFile.absolutePath, command)
        .directory(root)
        .inheritIO()
        .also { it.environment()[syncFromEnv] = syncFrom }
        .start()
    val exit = process.waitFor()
    exitProcess(exit)
}

fun syncGit() = run(
    """
    set -euo pipefail
    orig_head=${'$'}(git rev-parse HEAD)
    dirty=0
    autostashes() {
      echo "Recoverable backend autostashes:"
      git stash list --grep="autostash:$app" || true
    }
    restore_head() {
      git rebase --abort >/dev/null 2>&1 || true
      git reset --hard "${'$'}orig_head"
    }
    restore() {
      restore_head
      if [ "${'$'}dirty" -eq 1 ] && ! git stash pop --index; then
        echo "Git sync: restore stash pop failed; local changes remain recoverable."
        autostashes
        return 1
      fi
    }
    if [ -n "${'$'}(git status --porcelain)" ]; then dirty=1; fi
    if [ "${'$'}dirty" -eq 1 ]; then git stash push -u -m "autostash:$app ${'$'}(date +%s)"; fi
    git fetch origin main --prune --quiet
    set -- ${'$'}(git rev-list --left-right --count HEAD...refs/remotes/origin/main)
    local_ahead=${'$'}1
    remote_ahead=${'$'}2
    if [ "${'$'}remote_ahead" -gt 0 ]; then
      echo "Git sync: rebasing ${'$'}remote_ahead remote commits; local ahead=${'$'}local_ahead."
      if ! git rebase refs/remotes/origin/main; then
        restore || true
        exit 1
      fi
    else
      echo "Git sync: already up to date; local ahead=${'$'}local_ahead."
    fi
    if [ "${'$'}dirty" -eq 1 ] && ! git stash pop --index; then
      echo "Git sync: stash pop failed; local changes remain recoverable."
      autostashes
      restore_head || true
      exit 1
    fi
    """.trimIndent(),
    buildLog,
)

fun <T> withLock(block: () -> T): T =
    RandomAccessFile(lockFile, "rw").channel.use { channel ->
        val lock = channel.tryLock() ?: fail("Another deploy is already running: ${lockFile.absolutePath}")
        lock.use { block() }
    }

fun <T> withRuntimeLock(owner: String, block: () -> T): T {
    log("◆", "$owner waiting for webhook-sensitive work")
    val started = System.nanoTime()
    RandomAccessFile(runtimeLockFile, "rw").channel.use { channel ->
        val lock = channel.lock()
        try {
            log("✓", "$owner runtime lock acquired in ${(System.nanoTime() - started) / 1_000_000}ms")
            return block()
        } finally {
            lock.release()
            log("✓", "$owner runtime lock released")
        }
    }
}

fun installAndForeground(start: Long, mode: String): Nothing {
    log("◆", "using foreground process mode")
    stopPort()
    gradle(":installServer")
    foreground(start, mode)
}

fun deploy() {
    val start = System.nanoTime()
    val mode = serviceMode()
    val reloadFrom = runCatching {
        withLock<String?> {
            val carriedSyncFrom = System.getenv(syncFromEnv)?.takeIf(String::isNotBlank)
            val beforeSync = carriedSyncFrom ?: head()
            log("◆", "deploying $app")
            listOf(
                "mode" to mode,
                "head" to q("git rev-parse --short HEAD 2>/dev/null || true"),
            ).forEach { (name, value) -> log(" ", "${name.padEnd(12)} $value") }
            syncGit()
            if (carriedSyncFrom == null && scriptChanged(beforeSync, head())) return@withLock beforeSync
            gradle(":verifyServer")
            verifyDashboardIfNeeded(beforeSync, head())

            when (mode) {
                "runtime" -> {
                    log("✓", "verification passed; runtime systemd unit detected")
                    // Leave the shared lock available for server_py and Arcana while an X worker is busy.
                    do {
                        if (backendHasWorkers()) {
                            log("◆", "waiting for backend child processes to finish before restart")
                            while (backendHasWorkers()) Thread.sleep(5_000)
                        }
                        val swapped = withRuntimeLock("runtime swap") {
                            if (backendHasWorkers()) return@withRuntimeLock false
                            check(!File("/run/backend-fleet/node-id").exists() || File("/run/backend-fleet/primary").isFile) {
                                "Fleet ownership changed before backend restart"
                            }
                            stopForDeploy()
                            gradle(":installServer")
                            startService()
                            localSmoke()
                            true
                        }
                    } while (!swapped)
                }
                "legacy" -> {
                    if (!insideBackendService()) {
                        fail("$service still self-deploys through deploy.main.kts. Install the runtime unit before detached deploy.")
                    }
                    installAndForeground(start, mode)
                }
                "other" -> fail("$service has an unsupported ExecStart: ${execStart()}")
                else -> installAndForeground(start, mode)
            }

            val durationMs = (System.nanoTime() - start) / 1_000_000
            appendDeployHistory(mode, durationMs)
            log("✓", "deploy complete in ${durationMs}ms")
            null
        }
    }.getOrElse {
        val durationMs = (System.nanoTime() - start) / 1_000_000
        runCatching { appendDeployHistory(mode, durationMs, "FAIL", it.message ?: it::class.qualifiedName.orEmpty()) }
            .onFailure { historyError -> log("⚠", "could not write deploy failure history: ${historyError.message}") }
        throw it
    }
    if (reloadFrom != null) reloadDeploy("deploy", reloadFrom)
}

fun status() {
    log("◆", "$app status")
    listOf(
        "project" to root.toString(),
        "head" to q("git rev-parse --short HEAD 2>/dev/null || true").ifBlank { "unknown" },
        "mode" to serviceMode(),
        "exec" to (execStart() ?: "unavailable"),
        "port:$port" to (portPid()?.let { "listening pid=$it" } ?: if (portOpen()) "listening" else "closed"),
    ).forEach { (name, value) -> log(" ", "${name.padEnd(12)} $value") }
}

fun dispatch(command: String) {
    val mode = serviceMode()
    when (command) {
        "deploy", "" -> deploy()
        "start" -> when (mode) {
            "runtime" -> { startService(); localSmoke() }
            "other" -> fail("$service has an unsupported ExecStart: ${execStart()}")
            else -> foreground(System.nanoTime(), mode)
        }
        "stop" -> when (mode) {
            "runtime" -> systemctl("stop")
            "other" -> fail("$service has an unsupported ExecStart: ${execStart()}")
            else -> { stopPort(); stopLocalDb() }
        }
        "status" -> status()
        "smoke", "local-smoke" -> localSmoke()
        "public-smoke" -> publicSmoke()
        "arcana-smoke" -> arcanaSmoke(requestId = args.getOrNull(1))
        "arcana-adopt" -> arcanaSmoke(args[1])
        "local-tests" -> localTests()
        "all-tests" -> allTests()
        "verify" -> gradle(":verifyServer :installServer")
        else -> fail("Usage: ./0_scripts/deploy.main.kts [deploy|start|stop|status|verify|local-smoke|public-smoke|arcana-smoke|local-tests|all-tests]")
    }
}

val scriptExit = runCatching { dispatch(args.firstOrNull() ?: "deploy") }
    .fold(
        onSuccess = { 0 },
        onFailure = {
            if (it !is ScriptFailure) log("✗", it.message ?: it::class.qualifiedName.orEmpty())
            1
        },
    )
if (scriptExit != 0) exitProcess(scriptExit)
