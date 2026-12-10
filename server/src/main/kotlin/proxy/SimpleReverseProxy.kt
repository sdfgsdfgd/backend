package proxy

import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.copyAndClose
import net.sdfgsdfg.clientInfo
import net.sdfgsdfg.IpDisposition
import net.sdfgsdfg.RequestEventRecordedKey
import net.sdfgsdfg.RequestEvents
import net.sdfgsdfg.isOwnerNetworkIp
import net.sdfgsdfg.isGrafanaViewerIp
import net.sdfgsdfg.silentDrop
import org.apache.hc.client5.http.HttpHostConnectException
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.URISyntaxException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class SimpleReverseProxy(
    private val httpClient: HttpClient,
    private val targetBaseUrl: Url,
    private val requestEvents: RequestEvents,
) {
    private val i = AtomicInteger(0)
    private val logger = LoggerFactory.getLogger("proxy.SimpleReverseProxy")
    private val rdnsCache = ConcurrentHashMap<String, Pair<Long, String?>>()
    private val rdnsCacheTtlMs = 10 * 60 * 1000L

    /**
     * Hop-by-hop headers (per RFC 2616 section 13.5.1)
     * that we typically do NOT forward from client->server or server->client.
     */
    private val hopByHopHeaders = setOf(
        "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
        "te", "trailers", "transfer-encoding", "upgrade"
    )
    private val authProxyHeader = "x-webauth-user"

    suspend fun proxy(call: ApplicationCall, hostHeader: String? = null, matchedRule: String? = null) {
        val requestId = i.getAndIncrement()
        val startNs = System.nanoTime()
        call.attributes.put(RequestEventRecordedKey, true)
        val originalUri = call.request.uri
        val host = hostHeader ?: call.request.host()
        val methodValue = call.request.httpMethod.value
        val path = call.request.path()
        val rawQuery = call.request.queryString().takeIf { it.isNotBlank() }
        val ua = call.request.headers[HttpHeaders.UserAgent]
        val client = call.clientInfo()
        val remote = client.clientIp
        val countryCode = call.request.headers["CF-IPCountry"]
            ?.takeIf { it.isNotBlank() && it != "XX" }
        val suspicion = detectSuspicious(rawQuery, ua)
        val suspiciousReason = suspicion?.first
        val suspiciousSeverity = suspicion?.second
        val trusted = if (matchedRule == "grafana") isGrafanaViewerIp(remote) else isOwnerNetworkIp(remote)
        val disposition = if (trusted) IpDisposition.ALLOW else requestEvents.disposition(remote)
        val allowlisted = disposition == IpDisposition.ALLOW
        if (disposition == IpDisposition.BLOCK) {
            val (clientPlain, clientColor) = clientTag(client, allowLookup = true)
            val plain = buildString {
                append("[BLOCK][BLACKLISTED] ")
                append(clientPlain).append(' ')
                append("host".kv(host)).append(' ')
                append("method".kv(methodValue, quote = false)).append(' ')
                append("path".kv(path)).append(' ')
                append("matched".kv(matchedRule ?: "default")).append(' ')
                append("ua".kv(ua ?: "-"))
            }
            val color = buildString {
                append("${ProxyLog.red}[BLOCK][BLACKLISTED]${ProxyLog.reset} ")
                append(clientColor).append(' ')
                append("host".kvDim(host)).append(' ')
                append("method".kvDim(methodValue, quote = false)).append(' ')
                append("path".kvDim(path)).append(' ')
                append("matched".kvDim(matchedRule ?: "default")).append(' ')
                append("ua".kvDim(ua ?: "-"))
            }
            log(plain, color, warn = true)
            requestEvents.blacklist(remote, reason = null, countryCode = null)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            requestEvents.record(
                ip = remote,
                host = host,
                method = methodValue,
                path = path,
                rawQuery = rawQuery,
                status = HttpStatusCode.Forbidden.value,
                latencyMs = elapsedMs.toInt(),
                ua = ua,
                matchedRule = matchedRule,
                requestId = requestId.toString(),
                suspiciousReason = "BLACKLISTED",
                severity = 4
            )
            call.silentDrop()
            return
        }
        if (!trusted && !allowlisted) {
            val exploitReason = detectExploitPath(path)
            if (suspiciousReason == "BOT_UA" || exploitReason != null) {
                val reason = exploitReason ?: "BOT_UA"
                val tagBlock = when {
                    exploitReason != null && suspiciousReason == "BOT_UA" -> "[BLOCK][EXPLOIT_PATH][BOT_UA]"
                    exploitReason != null -> "[BLOCK][EXPLOIT_PATH]"
                    else -> "[BLOCK][BOT_UA]"
                }
                val (clientPlain, clientColor) = clientTag(client, allowLookup = true)
                val plain = buildString {
                    append(tagBlock).append(' ')
                    append(clientPlain).append(' ')
                    append("host".kv(host)).append(' ')
                    append("method".kv(methodValue, quote = false)).append(' ')
                    append("path".kv(path)).append(' ')
                    append("matched".kv(matchedRule ?: "default")).append(' ')
                    append("ua".kv(ua ?: "-"))
                }
                val color = buildString {
                    append("${ProxyLog.red}$tagBlock${ProxyLog.reset} ")
                    append(clientColor).append(' ')
                    append("host".kvDim(host)).append(' ')
                    append("method".kvDim(methodValue, quote = false)).append(' ')
                    append("path".kvDim(path)).append(' ')
                    append("matched".kvDim(matchedRule ?: "default")).append(' ')
                    append("ua".kvDim(ua ?: "-"))
                }
                log(plain, color, warn = true)
                requestEvents.blacklist(remote, reason = reason, countryCode = countryCode)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                requestEvents.record(
                    ip = remote,
                    host = host,
                    method = methodValue,
                    path = path,
                    rawQuery = rawQuery,
                    status = HttpStatusCode.Forbidden.value,
                    latencyMs = elapsedMs.toInt(),
                    ua = ua,
                    matchedRule = matchedRule,
                    requestId = requestId.toString(),
                    suspiciousReason = reason,
                    severity = 4
                )
                call.silentDrop()
                return
            }
        }
        val proxiedUrl = try {
            URLBuilder(targetBaseUrl).apply {
                encodedPath = encodedPath.trimEnd('/') + path
                if (!rawQuery.isNullOrBlank()) {
                    encodedParameters.appendAll(parseQueryString(rawQuery, decode = false))
                }
            }.build()
        } catch (e: Exception) {
            if (isIllegalQuery(e)) {
                if (!trusted && !allowlisted) {
                    requestEvents.blacklist(remote, reason = "ILLEGAL_QUERY_CHAR", countryCode = countryCode)
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                requestEvents.record(
                    ip = remote,
                    host = host,
                    method = methodValue,
                    path = path,
                    rawQuery = rawQuery,
                    status = HttpStatusCode.BadRequest.value,
                    latencyMs = elapsedMs.toInt(),
                    ua = ua,
                    matchedRule = matchedRule,
                    requestId = requestId.toString(),
                    suspiciousReason = "ILLEGAL_QUERY_CHAR",
                    severity = 4
                )
                logger.warn("Blocked illegal URI: {}", originalUri, e)
                call.silentDrop()
                return
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            requestEvents.record(
                ip = remote,
                host = host,
                method = methodValue,
                path = path,
                rawQuery = rawQuery,
                status = HttpStatusCode.BadGateway.value,
                latencyMs = elapsedMs.toInt(),
                ua = ua,
                matchedRule = matchedRule,
                requestId = requestId.toString(),
                suspiciousReason = suspiciousReason,
                severity = suspiciousSeverity
            )
            logger.error("Proxy URL build failed for uri='{}'", originalUri, e)
            call.respondText("Bad Gateway", status = HttpStatusCode.BadGateway)
            return
        }

        val (clientPlainOut, clientColorOut) = clientTag(client, allowLookup = false)
        val proxyOutPlain = buildString {
            append("[PROXY_OUT]--> [ ").append(requestId).append(" ] ")
            append(clientPlainOut).append(' ')
            append("host".kv(host)).append(' ')
            append("matched".kv(matchedRule ?: "default")).append(' ')
            append("method".kv(methodValue, quote = false)).append(' ')
            append("uri".kv(originalUri)).append(' ')
            append("target".kv(proxiedUrl.toString()))
        }
        val proxyOutColor = buildString {
            append("${ProxyLog.red}[PROXY_OUT]-->${ProxyLog.reset} [ ${ProxyLog.dim}").append(requestId)
                .append("${ProxyLog.reset} ] ")
            append(clientColorOut).append(' ')
            append("host".kvDim(host)).append(' ')
            append("matched".kvDim(matchedRule ?: "default")).append(' ')
            append("method".kvDim(methodValue, quote = false)).append(' ')
            append("uri".kvDim(originalUri)).append(' ')
            append("target".kvDim(proxiedUrl.toString()))
        }
        log(proxyOutPlain, proxyOutColor)
        call.request.headers.forEach { key, values ->
            logger.debug("Incoming header: {} -> {}", key, values)
        }

        val proxiedResponse: HttpResponse = try {
            httpClient.request(proxiedUrl) { // Forward request to the target (Next.js)
                method = call.request.httpMethod
                // Copy all client headers except hop-by-hop
                headers {
                    call.request.headers.forEach { key, values ->
                    val lowerKey = key.lowercase()
                    if (lowerKey !in hopByHopHeaders &&
                        lowerKey != HttpHeaders.ContentLength.lowercase() &&
                        lowerKey != authProxyHeader
                    ) {
                        appendAll(key, values)
                    }
                    }
                    // (Optionally) to explicitly add Accept:
                    // accept(ContentType.Text.Html)
                    // accept(ContentType.Application.Json)
                    // accept(ContentType.Any)

                    append("X-Forwarded-Host", call.request.host())
                    append("X-Forwarded-Proto", if (call.request.origin.scheme == "https") "https" else "http")
                    append("X-Forwarded-For", remote)
                    if (matchedRule == "grafana" && trusted) {
                        append("X-WEBAUTH-USER", "x")
                    }
                }

                val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                val hasBody = (contentLength != null && contentLength > 0) ||
                    call.request.headers[HttpHeaders.TransferEncoding] != null
                if (hasBody) {
                    setBody(call.receiveChannel())
                }
            }
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            if (isIllegalQuery(e)) {
                if (!trusted && !allowlisted) {
                    requestEvents.blacklist(remote, reason = "ILLEGAL_QUERY_CHAR", countryCode = countryCode)
                }
                requestEvents.record(
                    ip = remote,
                    host = host,
                    method = methodValue,
                    path = path,
                    rawQuery = rawQuery,
                    status = HttpStatusCode.BadRequest.value,
                    latencyMs = elapsedMs.toInt(),
                    ua = ua,
                    matchedRule = matchedRule,
                    requestId = requestId.toString(),
                    suspiciousReason = "ILLEGAL_QUERY_CHAR",
                    severity = 4
                )
                logger.warn("Blocked illegal URI: {}", originalUri, e)
                call.silentDrop()
                return
            }
            requestEvents.record(
                ip = remote,
                host = host,
                method = methodValue,
                path = path,
                rawQuery = rawQuery,
                status = HttpStatusCode.BadGateway.value,
                latencyMs = elapsedMs.toInt(),
                ua = ua,
                matchedRule = matchedRule,
                requestId = requestId.toString(),
                suspiciousReason = suspiciousReason,
                severity = suspiciousSeverity
            )
            val upstreamRefused = e is HttpHostConnectException ||
                e.message?.contains("Connection refused", ignoreCase = true) == true
            if (upstreamRefused) {
                logger.warn("Proxy upstream unavailable for uri='{}', target='{}': {}", originalUri, proxiedUrl, e.message)
            } else {
                logger.error("Proxy request failed for uri='{}'", originalUri, e)
            }
            call.respondText("Bad Gateway", status = HttpStatusCode.BadGateway)
            return
        }

        val status = proxiedResponse.status
        // Log status and response headers from target
        val (clientPlainTarget, clientColorTarget) = clientTag(client, allowLookup = false)
        val targetStatusPlain = "status=${status}"
        val targetStatusColor = "status=${status.value.statusColor()}${status}${ProxyLog.reset}"
        val targetPlain = "[TARGET] $clientPlainTarget $targetStatusPlain"
        val targetColor = "${ProxyLog.blue}[TARGET]${ProxyLog.reset} $clientColorTarget $targetStatusColor"
        log(targetPlain, targetColor)
        proxiedResponse.headers.forEach { key, values ->
            logger.debug("Response header from Next.js: {} -> {}", key, values)
        }

        // Copy selected response headers to the client
        // We'll do a simple approach: copy everything except hop-by-hop.
        // We also skip "Content-Length" and "Transfer-Encoding" so Ktor can re-chunk or compute length as needed.
        // If you want a true pass-through for chunked responses, see the notes below.
        proxiedResponse.headers.names().forEach { headerName ->
            val lowerHeader = headerName.lowercase()
            if (lowerHeader !in hopByHopHeaders &&
                lowerHeader != HttpHeaders.ContentLength.lowercase() &&
                lowerHeader != HttpHeaders.TransferEncoding.lowercase()
            ) {
                val values = proxiedResponse.headers.getAll(headerName).orEmpty()
                // Ktor's response.header() sets a single value at a time.
                // If there's multiple, append them.
                values.forEach { singleValue ->
                    call.response.header(headerName, singleValue)
                }
            }
        }

        // Content-Type fallback
        val contentTypeFromServer = proxiedResponse.contentType()
        val finalContentType = contentTypeFromServer?.toString() ?: "application/octet-stream"
        call.response.header(HttpHeaders.ContentType, finalContentType)

        // Write the response body - Ktor handles chunking or content-length automatically
        call.respondBytesWriter(status = status) {
            proxiedResponse.bodyAsChannel().copyAndClose(this)
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        val len = proxiedResponse.headers[HttpHeaders.ContentLength] ?: "chunked"
        val statusPlain = "status=${status.value}"
        val statusColor = status.value.statusColor()
        val (clientPlainIn, clientColorIn) = clientTag(client, allowLookup = status.value >= 400)
        val proxyInPlain = buildString {
            append("[PROXY_IN]<-- [ ").append(requestId).append(" ] ")
            append(statusPlain).append(' ')
            append(clientPlainIn).append(' ')
            append("host".kv(host)).append(' ')
            append("matched".kv(matchedRule ?: "default")).append(' ')
            append("method".kv(methodValue, quote = false)).append(' ')
            append("uri".kv(originalUri)).append(' ')
            append("len".kv(len, quote = false)).append(' ')
            append("elapsed".kv("${elapsedMs}ms", quote = false)).append(' ')
            append("ua".kv(ua ?: "-"))
        }
        val proxyInColor = buildString {
            append("${ProxyLog.green}[PROXY_IN]<--${ProxyLog.reset} [ ${ProxyLog.dim}").append(requestId)
                .append("${ProxyLog.reset} ] ")
            append("status=${statusColor}").append(status.value).append(ProxyLog.reset).append(' ')
            append(clientColorIn).append(' ')
            append("host".kvDim(host)).append(' ')
            append("matched".kvDim(matchedRule ?: "default")).append(' ')
            append("method".kvDim(methodValue, quote = false)).append(' ')
            append("uri".kvDim(originalUri)).append(' ')
            append("len".kvDim(len, quote = false)).append(' ')
            append("elapsed".kvDim("${elapsedMs}ms", quote = false)).append(' ')
            append("ua".kvDim(ua ?: "-"))
        }
        if (status.value >= 400) {
            log(proxyInPlain, proxyInColor, warn = true)
        } else {
            log(proxyInPlain, proxyInColor)
        }

        requestEvents.record(
            ip = remote,
            host = host,
            method = methodValue,
            path = path,
            rawQuery = rawQuery,
            status = status.value,
            latencyMs = elapsedMs.toInt(),
            ua = ua,
            matchedRule = matchedRule,
            requestId = requestId.toString(),
            suspiciousReason = suspiciousReason,
            severity = suspiciousSeverity
        )
    }

    private fun detectSuspicious(rawQuery: String?, ua: String?): Pair<String, Int>? {
        val query = rawQuery?.lowercase().orEmpty()
        val uaLower = ua?.lowercase().orEmpty()
        if (query.contains("wget") || query.contains("curl") || query.contains("|") || query.contains(";") || query.contains("cmd=")) {
            return "SUSPICIOUS_QUERY" to 3
        }
        if (uaLower.isBlank()) {
            return "MISSING_UA" to 1
        }
        if (uaLower.contains("bot") || uaLower.contains("spider") || uaLower.contains("crawler") ||
            uaLower.contains("masscan") || uaLower.contains("nmap") || uaLower.contains("zgrab") ||
            uaLower.contains("curl") || uaLower.contains("wget") || uaLower.contains("python-requests") ||
            uaLower.contains("go-http-client")
        ) {
            return "BOT_UA" to 2
        }
        return null
    }

    private fun detectExploitPath(path: String): String? {
        val p = path.lowercase()
        if (p.contains("/wp-") || p.startsWith("/wp-")) return "EXPLOIT_PATH"
        if (p.contains("/.env")) return "EXPLOIT_PATH"
        if (p.contains("/cgi-bin")) return "EXPLOIT_PATH"
        if (p.contains("/phpmyadmin")) return "EXPLOIT_PATH"
        if (p.contains("/.git")) return "EXPLOIT_PATH"
        return null
    }

    private fun isIllegalQuery(e: Exception): Boolean {
        return e is URISyntaxException || e.message?.contains("Illegal character in query", ignoreCase = true) == true
    }

    private fun clientTag(info: net.sdfgsdfg.ClientInfo, allowLookup: Boolean): Pair<String, String> {
        val rdns = cachedRdns(info.clientIp, allowLookup)
        return ProxyLog.clientTag(info, rdns)
    }

    private fun cachedRdns(ip: String, allowLookup: Boolean): String? {
        val now = System.currentTimeMillis()
        rdnsCache[ip]?.takeIf { now - it.first < rdnsCacheTtlMs }?.second?.let { return it }
        if (!allowLookup) return null
        val resolved = runCatching { InetAddress.getByName(ip).canonicalHostName }
            .getOrNull()
            ?.takeUnless { it.isBlank() || it == ip }
        rdnsCache[ip] = now to resolved
        return resolved
    }

    private fun log(plain: String, color: String, warn: Boolean = false) =
        ProxyLog.write(logger, plain, color, warn)

}
