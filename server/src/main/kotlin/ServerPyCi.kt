package net.sdfgsdfg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.encodeToString
import net.sdfgsdfg.data.model.OpsStatusDto
import net.sdfgsdfg.data.model.ServerPyCiDto
import net.sdfgsdfg.data.model.TestRunSummaryDto
import net.sdfgsdfg.data.model.ZenRepairDto
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Projects q's atomic workflow and repair receipts into an Ops snapshot. Only compact terminal outcomes are archived. */
internal class ServerPyCi {
    private val json = Json { ignoreUnknownKeys = true }
    private val runs = File(resolveLogDir(), "selftest-runs")
    private val archive = File(resolveLogDir(), "server-py-zen-history.json")
    private val dates = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm z", Locale.ENGLISH)
        .withZone(ZoneId.of("Australia/Melbourne"))
    private var zenStamp = -1L
    private var repairs = emptyList<ZenRepairDto>()
    private var runStamp = -1L
    private var workflows = emptyList<String>()

    @Synchronized
    fun snapshot(): ServerPyCiDto {
        val stamp = zenAutofixStatusFile.lastModified()
        if (stamp != zenStamp) {
            val retained = runCatching {
                if (archive.isFile) json.decodeFromString<List<ZenRepairDto>>(archive.readText()) else emptyList()
            }.onFailure { println("[ops] Could not read Zen history: ${it.message}") }.getOrNull()
            val current = readRepair(zenAutofixStatusFile)
            val recent = zenAutofixStatusFile.parentFile.listFiles().orEmpty().asSequence()
                .filter { it.isDirectory && it.name.matches(Regex("""\d{8}-\d{6}""")) }
                .mapNotNull { readRepair(it.resolve("status.json")) }
                .filterNot { it.active }.toList()
            val merged = (listOfNotNull(current) + recent + (retained ?: repairs.filterNot { it.active })).distinctBy { it.id }
                .sortedByDescending { it.id }.take(80)
            val finished = merged.filterNot { it.active }
            if (retained != null && finished != retained) runCatching {
                Files.createDirectories(archive.parentFile.toPath())
                val tmp = Files.createTempFile(archive.parentFile.toPath(), "zen-", ".tmp")
                try {
                    Files.writeString(tmp, json.encodeToString(finished))
                    Files.move(tmp, archive.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally { Files.deleteIfExists(tmp) }
            }.onFailure { println("[ops] Could not retain Zen history: ${it.message}") }
            repairs = merged
            zenStamp = stamp
        }
        val version = runs.lastModified()
        if (version != runStamp) {
            workflows = runs.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file ->
                val saved = file.obj() ?: return@mapNotNull null
                saved.string("workflow_url")?.takeIf { saved.string("phase") != null }
            }
            runStamp = version
        }
        val now = System.currentTimeMillis()
        val running = workflows.mapNotNull { url ->
            val saved = loadWorkflowSelfTestResult(url) ?: return@mapNotNull null
            val phase = saved.phase ?: return@mapNotNull null
            if (saved.deadlineAtMs?.let { now > it + 180_000 } == true) return@mapNotNull null
            TestRunSummaryDto(
                "live selftest", OpsStatusDto.WIP, saved.timestampMs, detail = phase, url = url,
                headSha = saved.headSha, deadlineAtMs = saved.deadlineAtMs,
            )
        }.sortedByDescending { it.timestampMs }
        return ServerPyCiDto(running, repairs)
    }

    private fun readRepair(file: File): ZenRepairDto? {
        val status = file.obj() ?: return null
        val id = status.string("run_id")?.takeIf { it.matches(Regex("""autofix-\d{8}-\d{6}""")) } ?: return null
        val state = status.string("state") ?: return null
        val dir = zenAutofixStatusFile.parentFile.resolve(id.removePrefix("autofix-"))
        val launch = dir.resolve("autofix-context.json").obj()
        val context = launch?.get("selftest_context") as? JsonObject
        val attempt = status.string("attempt")?.toIntOrNull()
        val recovery = attempt?.let { dir.resolve("attempt-$it/recovery-receipt.json").obj() }
            ?.takeIf { it.string("run_id") == id }
        // Only a typed provider error captured for this repair can qualify a historical timeout.
        val quotaNotice = sequenceOf(context?.get("failure_evidence"), recovery?.get("failure_captures"))
            .filterIsInstance<JsonArray>().flatMap { it.asSequence() }.filterIsInstance<JsonObject>()
            .filter { it.string("phase") == "deepseek_query" }.mapNotNull { it.string("error") }
            .firstOrNull { it.startsWith("DeepSeekQuotaError: ") }?.substringAfter(": ")
        val agent = status["codex"] as? JsonObject
        val verification = status["verification"] as? JsonObject
        val problems = buildList {
            status.string("error")?.let(::add)
            if (agent?.string("verdict") != "INVALID") {
                agent?.string("summary")?.takeUnless { it == status.string("summary") }?.let(::add)
            } else if (state == "failed_codex" && agent.string("exit_code") != "124") {
                // Codex can reject a model before it writes a structured handoff.
                val stdout = dir.resolve("attempt-${status.string("attempt")}/codex.stdout.log")
                if (stdout.isFile) stdout.useLines { lines ->
                    lines.filter { it.startsWith("{\"type\":\"error\"") }.forEach { line ->
                        val message = runCatching { json.parseToJsonElement(line).jsonObject.string("message") }.getOrNull()
                        val error = message?.let { runCatching { json.parseToJsonElement(it).jsonObject["error"] as? JsonObject }.getOrNull() }
                        error?.string("message")?.let(::add)
                    }
                }
            }
            (agent?.get("blockers") as? JsonArray)?.mapNotNullTo(this) { (it as? JsonPrimitive)?.contentOrNull }
            (agent?.get("discoveries") as? JsonArray)?.filterIsInstance<JsonObject>()
                ?.filter { it.string("resolution") == "unresolved" }?.forEach { add(listOfNotNull(it.string("label"), it.string("reason")).joinToString(": ")) }
            (status["validation"] as? JsonObject)?.string("exit_code")?.takeUnless { it == "0" }?.let { add("Source validation exited with code $it") }
            (verification?.get("cases_failed") as? JsonArray)?.mapNotNullTo(this) { (it as? JsonPrimitive)?.contentOrNull }
            verification?.string("raw_error")?.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
        val time = status.string("finished_at") ?: status.string("started_at") ?: status.string("queued_at")
        return ZenRepairDto(
            id, state, time?.let { runCatching { dates.format(Instant.parse(it)) }.getOrNull() }.orEmpty(),
            workflow = context?.string("workflow_url"), revision = context?.string("head_sha"),
            trigger = context?.string("raw_error")?.takeIf { it.isNotBlank() } ?: launch?.string("extra_text")?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: status.string("reason"),
            summary = status.string("summary") ?: agent?.string("summary"), reasons = problems,
            changes = ((status["git"] as? JsonObject)?.get("changed_files") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            deepSeekQuotaNotice = quotaNotice, attempt = attempt, exitCode = agent?.string("exit_code")?.toIntOrNull(),
            seconds = agent?.string("duration_sec")?.toDoubleOrNull(), published = (status["git"] as? JsonObject)?.string("pushed")?.toBooleanStrictOrNull(),
            verified = verification?.string("ok")?.toBooleanStrictOrNull(),
        )
    }

    private fun File.obj() = if (isFile) runCatching { json.parseToJsonElement(readText()).jsonObject }.getOrNull() else null
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
}
