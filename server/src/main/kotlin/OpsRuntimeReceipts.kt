package net.sdfgsdfg

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import net.sdfgsdfg.data.model.OpsSessionCauseDto
import net.sdfgsdfg.data.model.OpsSessionEventDto
import net.sdfgsdfg.data.model.OpsSessionStateDto
import net.sdfgsdfg.data.model.isActiveRuntime
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.TimeUnit

private val receiptJson = Json { ignoreUnknownKeys = true }

internal fun JsonObject.sessionCause(): OpsSessionCauseDto? = (this["cause"] as? JsonObject)?.let {
    runCatching { receiptJson.decodeFromJsonElement<OpsSessionCauseDto>(it) }.getOrNull()
}

/** Bounded process evidence. Arcana remains the only writer of its conversation checkpoint. */
internal class OpsRuntimeReceipts(logDir: () -> File = ::resolveLogDir) {
    @Serializable
    private data class Receipt(val owner: String, val workspace: String, val invocation: String, val event: OpsSessionEventDto)

    @Serializable
    private data class DeployStop(val revision: String, val timestampMs: Long)

    private val log = LoggerFactory.getLogger(OpsRuntimeReceipts::class.java)
    private val uuid = Regex("[0-9a-f-]{36}")
    private val serviceInvocation = System.getenv("INVOCATION_ID")?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
    private val invocation = serviceInvocation ?: UUID.randomUUID().toString()
    private val directory by lazy {
        logDir().resolve("session-runtimes").apply {
            mkdirs()
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
            listFiles()?.forEach { if (it.isFile && it.lastModified() < cutoff) it.delete() }
        }
    }

    fun save(owner: String, workspace: File, event: OpsSessionEventDto) {
        val id = event.runtimeId ?: return
        runCatching {
            val target = directory.resolve("$id.json").toPath()
            val tmp = Files.createTempFile(directory.toPath(), ".runtime-", ".tmp")
            try {
                val snapshot = event.copy(structured = null, text = null)
                Files.writeString(tmp, receiptJson.encodeToString(Receipt.serializer(), Receipt(owner, workspace.path, invocation, snapshot)))
                Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }.onFailure { log.warn("Could not save session runtime receipt {}", id, it) }
    }

    fun find(id: String?, owner: String): Pair<OpsSessionEventDto, File>? = id?.takeIf(uuid::matches)
        ?.let { read(directory.resolve("$it.json")) }
        ?.takeIf { it.owner == owner }
        ?.let { resolve(it) to File(it.workspace) }

    fun history(owner: String, workspace: File): List<OpsSessionEventDto> = directory.listFiles().orEmpty().asSequence()
        .filter { it.extension == "json" && uuid.matches(it.nameWithoutExtension) }
        .mapNotNull(::read)
        .filter { it.owner == owner && it.workspace == workspace.path }
        .sortedByDescending { it.event.timestampMs }
        .map(::resolve)
        .toList()

    fun withDeploy(cause: OpsSessionCauseDto, observedAt: Long): OpsSessionCauseDto = withDeploy(cause, invocation, observedAt)

    private fun read(file: File): Receipt? = runCatching { receiptJson.decodeFromString<Receipt>(file.readText()) }.getOrNull()

    private fun resolve(receipt: Receipt): OpsSessionEventDto {
        val event = receipt.event
        return if (event.state?.isActiveRuntime == true) {
            val cause = withDeploy(
                OpsSessionCauseDto(
                    "backend", "runtime_lost",
                    trigger = "backend_restarted".takeIf { serviceInvocation != null && invocation != receipt.invocation },
                    phase = event.cause?.phase,
                    round = event.cause?.round,
                ),
                receipt.invocation, System.currentTimeMillis(),
            )
            event.copy(state = OpsSessionStateDto.INTERRUPTED, cause = cause)
        } else {
            event.copy(cause = event.cause?.let { withDeploy(it, receipt.invocation, event.timestampMs ?: 0) })
        }
    }

    private fun withDeploy(cause: OpsSessionCauseDto, invocation: String, observedAt: Long): OpsSessionCauseDto {
        if (cause.trigger in setOf("user_stop", "user_interrupt") ||
            (cause.signal != "SIGTERM" && cause.code != "runtime_lost" && cause.trigger != "backend_shutdown" &&
                !(cause.source == "process" && cause.exitCode == 143))) return cause
        if (!invocation.matches(Regex("[0-9a-f]{32}"))) return cause
        val stop = runCatching {
            receiptJson.decodeFromString<DeployStop>(directory.resolve("deploy-$invocation.json").readText())
        }.getOrNull()?.takeIf { it.timestampMs <= observedAt } ?: return cause
        return cause.copy(trigger = "backend_deploy", deploymentRevision = stop.revision)
    }
}
