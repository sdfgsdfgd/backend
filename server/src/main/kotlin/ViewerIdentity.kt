package net.sdfgsdfg

import io.ktor.server.application.ApplicationCall
import net.sdfgsdfg.data.model.OPS_CAPABILITY_ISSUES_WRITE
import net.sdfgsdfg.data.model.OPS_CAPABILITY_SESSIONS_RUN
import net.sdfgsdfg.data.model.OpsViewerDto
import net.sdfgsdfg.data.model.canRunSessions
import java.net.InetAddress
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime

private const val ownerUserId = "kaan"
private const val ownerGithubId = 16299826L // sdfgsdfgd
private const val ownerRole = "admin"
private const val guestUserId = "guest"
private const val guestRole = "guest"
private val fleetMember = !System.getenv("FLEET_NODE_ID").isNullOrBlank()
private val ownerPublicIpFile = Paths.get(
    System.getenv("OWNER_PUBLIC_IP_FILE")?.trim()?.takeIf { it.isNotBlank() }
        ?: "/home/x/Desktop/SCRIPTS/public_ip.txt"
)

private data class OwnerIpCache(val modifiedAt: FileTime, val addresses: Pair<String?, String?>)
@Volatile private var ownerIpCache: OwnerIpCache? = null

internal suspend fun ApplicationCall.opsViewer(http: HttpClient): OpsViewerDto {
    val client = clientInfo()
    return resolveOpsViewer(client, opsGithubSession() ?: opsGithubBearerSession(http))
}

internal fun resolveOpsViewer(client: ClientInfo, githubSession: OpsGithubSession? = null): OpsViewerDto {
    val ownerProof = ownerNetworkProof(client.clientIp)
        ?: githubSession?.takeIf { it.id == ownerGithubId }?.let { "github_owner:${it.id}" }
    val proofs = listOfNotNull(ownerProof, githubSession?.let { "github:${it.login}" })
    val issueWrite = ownerProof != null
    val capabilities = if (issueWrite) listOf(OPS_CAPABILITY_ISSUES_WRITE, OPS_CAPABILITY_SESSIONS_RUN) else emptyList()
    if (githubSession != null) {
        return OpsViewerDto(
            userId = githubSession.login,
            displayName = githubSession.displayName,
            role = if (issueWrite) ownerRole else guestRole,
            proofs = proofs,
            capabilities = capabilities,
            avatarUrl = githubSession.avatarUrl,
            issueWrite = issueWrite,
            clientHint = client.clientIp.redactedIp(),
            source = client.source,
        )
    }
    return if (issueWrite) {
        OpsViewerDto(
            userId = ownerUserId,
            displayName = ownerUserId,
            role = ownerRole,
            proofs = proofs,
            capabilities = capabilities,
            issueWrite = true,
            clientHint = client.clientIp.redactedIp(),
            source = client.source,
        )
    } else {
        OpsViewerDto(
            userId = guestUserId,
            displayName = guestUserId,
            role = guestRole,
            proofs = proofs,
            clientHint = client.clientIp.redactedIp(),
            source = client.source,
        )
    }
}

internal fun OpsViewerDto.canWriteIssues() = issueWrite || OPS_CAPABILITY_ISSUES_WRITE in capabilities

internal fun isOwnerNetworkIp(ip: String) = ownerNetworkProof(ip) != null

internal fun isGrafanaViewerIp(ip: String) = ownerNetworkProof(ip, includeFleetViewers = true) != null

private fun ownerNetworkProof(ip: String, includeFleetViewers: Boolean = false): String? {
    if (ip.isLoopbackIp()) return "loopback"
    if (ip.startsWith("192.168.1.")) return "lan"
    if (!fleetMember) return "owner_network".takeIf { ip.matchesCurrentOwnerPublicIp() }
    val fleet = readFleetSnapshot() ?: return null
    if (fleet.stale) return null
    val now = System.currentTimeMillis()
    for (node in fleet.nodes) {
        val home = node.id == fleet.homeNodeId
        if (!node.online || (!home && !includeFleetViewers)) continue
        val matches = if (':' in ip) {
            now < node.ipv6UntilMs && node.ipv6?.let { sameIpv6Network(ip, it, if (home) 8 else 16) } == true
        } else {
            now < node.ipv4UntilMs && ip == node.ipv4
        }
        if (matches) return if (home) "owner_network" else "fleet_viewer"
    }
    return null
}

private fun String.isLoopbackIp() =
    runCatching { InetAddress.getByName(this).isLoopbackAddress }.getOrDefault(false)

private fun String.matchesCurrentOwnerPublicIp(): Boolean {
    val (ipv4, ipv6) = currentOwnerPublicIps()
    return if (contains(":")) {
        ipv6 != null && sameIpv6Network(this, ipv6, 8)
    } else {
        ipv4 != null && this == ipv4
    }
}

private fun currentOwnerPublicIps(): Pair<String?, String?> {
    val modifiedAt = runCatching { Files.getLastModifiedTime(ownerPublicIpFile) }.getOrNull() ?: return null to null
    ownerIpCache?.takeIf { it.modifiedAt == modifiedAt }?.let { return it.addresses }

    var v4: String? = null
    var v6: String? = null
    runCatching { Files.readString(ownerPublicIpFile) }.getOrNull().orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .forEach { line ->
            when {
                line.startsWith("ipv4=") -> v4 = line.removePrefix("ipv4=")
                line.startsWith("ipv6=") -> v6 = line.removePrefix("ipv6=")
                line.contains(":") -> v6 = line
                line.count { it == '.' } == 3 -> v4 = line
            }
        }
    if (v4 != null || v6 != null) {
        ownerIpCache = OwnerIpCache(modifiedAt, v4 to v6)
    }
    return v4 to v6
}

private fun sameIpv6Network(left: String, right: String, bytes: Int): Boolean {
    val leftBytes = runCatching { InetAddress.getByName(left).address }.getOrNull() ?: return false
    val rightBytes = runCatching { InetAddress.getByName(right).address }.getOrNull() ?: return false
    if (leftBytes.size != 16 || rightBytes.size != 16) return false
    return (0 until bytes).all { leftBytes[it] == rightBytes[it] }
}

private fun String.redactedIp(): String = when {
    contains(":") -> split(':').filter { it.isNotBlank() }.take(4).joinToString(":").ifBlank { "ipv6" } + "::/64"
    else -> split('.').takeIf { it.size == 4 }?.let { "${it[0]}.${it[1]}.x.x" } ?: this
}
