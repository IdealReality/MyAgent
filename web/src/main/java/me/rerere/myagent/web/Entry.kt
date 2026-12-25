package me.rerere.myagent.web

import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import kotlin.time.Duration.Companion.seconds

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    module: suspend Application.() -> Unit
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    return embeddedServer(CIO, port = port, host = host, module = {
        install(Compression)
        install(CORS) {
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Authorization)
            allowNonSimpleContentTypes = true
            allowOrigins { origin -> origin != "null" }
            // The default allowSameOrigin preserves local/LAN UI access without allowing
            // arbitrary websites to read or mutate the device API.
            anyMethod()
        }
        install(SSE)
        // SSH host management socket. Ping every 20s so a phone that loses Wi-Fi stops
        // holding half-open connections, and drop a peer that goes silent for 60s.
        install(WebSockets) {
            pingPeriod = 20.seconds
            timeout = 60.seconds
            // A host record is small even with a PEM key; 256 KiB is far above any real
            // payload while keeping a hostile client from forcing an unbounded allocation.
            maxFrameSize = 256L * 1024
            masking = false
        }
        install(DefaultHeaders)
        routing {
            staticResources("/", "static") {
                default("index.html")
                enableAutoHeadResponse()
                singlePageApplication()
            }
        }
        module()
    })
}
