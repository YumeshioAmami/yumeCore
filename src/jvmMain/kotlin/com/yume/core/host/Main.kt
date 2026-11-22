package com.yume.core.host

import com.yume.core.YumeCore
import com.yume.core.manifest.LoadedModule
import com.yume.core.manifest.ManifestLoader
import com.yume.core.storage.openDatabase
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import java.io.File
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json

fun main(args: Array<String>) {
    val options = args.toList().windowed(2, 2, partialWindows = false)
        .associate { it[0] to it[1] }
    val dbPath = options.getValue("--db")
    val modulesDir = options.getValue("--modules")
    val port = options.getValue("--port").toInt()
    val deviceId = options.getValue("--device-id")
    val productId = options.getValue("--product-id")

    File(dbPath).parentFile?.mkdirs()
    val modules = loadModules(File(modulesDir))
    val core = YumeCore(
        modules = modules,
        database = openDatabase(dbPath),
        deviceId = deviceId,
        productId = productId,
    )
    val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    val server = embeddedServer(Netty, host = "127.0.0.1", port = port) {
        install(ContentNegotiation) {
            json(json)
        }
        install(WebSockets)
        routing {
            route("/core/v1") {
                get("/modules") {
                    call.respond(core.modules().map { json.parseToJsonElement(it.rawJson) })
                }
                post("/read") {
                    call.respond(core.read(call.receive()))
                }
                post("/write") {
                    call.respond(core.write(call.receive()))
                }
                get("/events") {
                    call.respond(core.eventHistory(call.request.queryParameters["after"]))
                }
                webSocket("/ws") {
                    core.events().collect { event ->
                        send(Frame.Text(json.encodeToString(event)))
                    }
                }
            }
        }
    }

    server.start(wait = false)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            core.close()
            server.stop(500, 1_000)
        },
    )
    println("YUMECORE_LISTENING $port")
    Thread.currentThread().join()
}

private fun loadModules(directory: File): List<LoadedModule> {
    require(directory.isDirectory) { "modules directory not found: $directory" }
    return directory.listFiles { file -> file.extension == "json" }
        .orEmpty()
        .sortedBy { it.name }
        .map { ManifestLoader.load(it.readText()) }
}
