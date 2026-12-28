package net.sdfgsdfg

import io.ktor.http.Url
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.log
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.http.content.staticFiles
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.host
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.request.host
import io.ktor.server.plugins.origin
import io.ktor.server.request.uri
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import proxy.HostRouter
import proxy.HostRule
import io.ktor.client.request.headers
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import java.nio.file.Paths

fun main() {
    // TODO: DB ( Exposed - best for Ktor - NextJS duo )
    //  - db & analytics --> https://chatgpt.com/c/68abba53-9be4-832f-a171-88519b652f44    -- Ktor + Exposed + Micrometer/Prometheus
    embeddedServer(
        factory = Netty,
        configure = {
            connectors.add(EngineConnectorBuilder().apply {
                host = System.getenv("BACKEND_BIND_ADDRESS") ?: "0.0.0.0"  // xx Interesting easter egg. 0.0.0.0 (the wildcard) tries an IPv6 dual-stack socket on [::]:80, which OSX ipv6 low-port guard is off for user acc
                port = System.getenv("BACKEND_PORT")?.toInt() ?: 80         //  JVM first opens IPv6 dual-stack socket [::]:80  - - - macOS default: IPv6 low-port guard OFF (ip6.lowportreserved = 0) since 2018
            })                    //  1. OSX -->      so DeploY , on OSX, for debugging, works ! Without requiring privileges. But 127.0.0.1 defaults to IPv4  &  blows up
            tcpKeepAlive = true   //  2. Linux -->    keeps both guards on  ( so we end up setting root on systemd to allow low-ports )
            responseWriteTimeoutSeconds = 0   // disable idle-write timeout
        },
        module = Application::module
    ).start(wait = true)
}

// ---[ ModuleS ]----- //
fun Application.module() {
    val runtime = BackendRuntime()
    // Native event loops and clients follow the Ktor application, including hot/test restarts.
    monitor.subscribe(ApplicationStopped) { runtime.close() }
    runtime.requestEvents.init()
    cfg(runtime.requestEvents, runtime.recovery)
    routes(runtime)
}

// ------------[ Routes ]--------------
private fun Application.routes(runtime: BackendRuntime) = routing {
    // Host-aware reverse proxy targets. Add more domains by extending this list.
    val hostRouter = HostRouter(
        httpClient = runtime.proxyHttp,
        requestEvents = runtime.requestEvents,
        rules = listOf(
            HostRule(
                hosts = setOf("x.sdfgsdfg.net"),
                target = Url("http://127.0.0.1:3300"),
                name = "grafana"
            ),
            HostRule(
                hosts = setOf("leospecial.com", "www.leospecial.com"),
                target = Url("http://localhost:3001"),
                name = "leospecial"
            ),
            HostRule(
                hosts = setOf("sdfgsdfg.net", "www.sdfgsdfg.net", "localhost", "127.0.0.1"),
                target = Url("http://localhost:3000")
            )
        ),
        defaultTarget = Url("http://localhost:3000")
    )
    val cvStaticDir = Paths.get(System.getProperty("user.home"), "Desktop", "cv", "out", "sydney", "android").toFile()
    val syntheticProbeToken = System.getenv("Q_SYNTHETIC_PROBE_TOKEN")?.trim()?.takeIf { it.isNotBlank() }
    val syntheticProbeHeader = System.getenv("Q_SYNTHETIC_PROBE_HEADER")?.trim()?.takeIf { it.isNotBlank() }
        ?: "X-Q-Synthetic-Probe"

    get("/admin/ip/blacklist") {
        val requesterIp = call.clientInfo().clientIp
        if (!isOwnerNetworkIp(requesterIp)) {
            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
            return@get
        }
        val ip = call.request.queryParameters["ip"]?.trim()
        if (ip.isNullOrBlank()) {
            call.respondText("Missing ip", status = HttpStatusCode.BadRequest)
            return@get
        }
        val reason = call.request.queryParameters["reason"]?.trim()?.take(200)
        val country = call.request.queryParameters["country"]?.trim()?.take(2)?.uppercase()
        runtime.requestEvents.blacklist(ip, reason ?: "manual", country, async = false)
        call.respondText("OK")
    }

    get("/admin/ip/allowlist") {
        val requesterIp = call.clientInfo().clientIp
        if (!isOwnerNetworkIp(requesterIp)) {
            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
            return@get
        }
        val ip = call.request.queryParameters["ip"]?.trim()
        if (ip.isNullOrBlank()) {
            call.respondText("Missing ip", status = HttpStatusCode.BadRequest)
            return@get
        }
        val note = call.request.queryParameters["note"]?.trim()?.take(200)
        runtime.requestEvents.allowlist(ip, note)
        call.respondText("OK")
    }

    get("/test") { call.respondText(" 🥰  [ OK ]") }

    get("/_fleet/ready") {
        if (!call.clientInfo().isLocal && (syntheticProbeToken == null || call.request.headers[syntheticProbeHeader]?.trim() != syntheticProbeToken)) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        val ready = runtime.requestEvents.isReady() && runCatching {
            kotlinx.coroutines.withTimeout(1_500) { runtime.serverPy.pacingProfile() }
        }.isSuccess
        System.getenv("FLEET_NODE_ID")?.let { call.response.headers.append("X-Fleet-Node", it) }
        call.respondText(if (ready) "ready" else "starting", status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable)
    }

    // [ Ops API ] --> public on ops.sdfgsdfg.net; local preview only when deploy stamps BACKEND_ENV=local.
    opsRoutes(voiceBridge = runtime.serverPy, enablePeerSnapshots = true, opsSocketHub = runtime.opsSocket, opsHttp = runtime.opsHttp)

    get("/_q/probe") {
        val token = syntheticProbeToken
        if (token == null || call.request.headers[syntheticProbeHeader]?.trim() != token) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        call.respondText("", ContentType.Text.Plain, HttpStatusCode.NoContent)
    }

    get("/metrics/security") {
        if (!call.clientInfo().isLocal) {
            call.respondText("Not Found", status = HttpStatusCode.NotFound)
            return@get
        }
        call.respondText(runtime.requestEvents.prometheusMetrics(), ContentType.Text.Plain)
    }

    // [ WS ]
    ws()

    // [ gRPC ]
    grpc(runtime.serverPy, runtime.opsSocket)

    // [ Webhooks ]
    githubWebhookRoute(runtime.opsSocket)

    host(listOf("kaanos.com", "www.kaanos.com")) {
        staticFiles("/", cvStaticDir, index = "index.html")
    }

    // [ Ops Dashboard ] --> public control-plane UI; exact API routes stay ahead of the SPA fallback.
    host("ops.sdfgsdfg.net") {
        route("/{...}") {
            handle {
                call.respondOpsDashboard()
            }
        }
    }

    // [ Reverse Proxy ] -->  Next.js @ :3000
    recoveringWebSocket("/api/live/ws") {
        if (call.request.host().lowercase() != "x.sdfgsdfg.net") {
            close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "host not allowed"))
            return@recoveringWebSocket
        }

        val requestUri = call.request.uri
        val targetUrl = "ws://127.0.0.1:3300$requestUri"
        val remoteIp = call.clientInfo().clientIp

        val serverCall = call
        val clientSession = this
        val trusted = isGrafanaViewerIp(remoteIp)
        runtime.proxyWebSocket.webSocket(urlString = targetUrl, request = {
            headers {
                listOf("Cookie", "Authorization", "Origin", "User-Agent").forEach { header ->
                    call.request.headers[header]?.let { value ->
                        append(header, value)
                    }
                }
                call.request.headers["Sec-WebSocket-Protocol"]?.let { value ->
                    append("Sec-WebSocket-Protocol", value)
                }
                append("Host", call.request.host())
                append("X-Forwarded-Host", call.request.host())
                append("X-Forwarded-Proto", if (call.request.origin.scheme == "https") "https" else "http")
                append("X-Forwarded-For", remoteIp)
                append("X-Real-IP", remoteIp)
                if (trusted) {
                    append("X-WEBAUTH-USER", "x")
                }
            }
        }) {
            serverCall.application.log.info("Grafana WS connected: remote={} trusted={}", remoteIp, trusted)
            val upstream = this

            val toUpstream = launch {
                for (frame in clientSession.incoming) {
                    upstream.send(frame)
                }
            }
            val toClient = launch {
                for (frame in upstream.incoming) {
                    clientSession.send(frame)
                }
            }

            try {
                joinAll(toUpstream, toClient)
            } finally {
                toUpstream.cancelAndJoin()
                toClient.cancelAndJoin()
            }
        }
    }

    route("/{...}") {
        handle {
            hostRouter.proxy(call)
        }
    }
}
