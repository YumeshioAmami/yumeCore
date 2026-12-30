package com.yume.core.host

import com.yume.core.AssetListResponse
import com.yume.core.LanPeers
import com.yume.core.lanAddresses
import com.yume.core.PeerFailure
import com.yume.core.PeerInfo
import com.yume.core.SyncRunner
import com.yume.core.GrantRequest
import com.yume.core.PairRequest
import com.yume.core.PeerRecord
import com.yume.core.ReadRequest
import com.yume.core.SyncPullRequest
import com.yume.core.SyncPushRequest
import com.yume.core.YUME_CORE_VERSION
import com.yume.core.YumeCore
import com.yume.core.manifest.LoadedModule
import com.yume.core.manifest.ManifestLoader
import com.yume.core.storage.openDatabase
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private val LocalCoreAccess = createRouteScopedPlugin("LocalCoreAccess") {
    onCall { call ->
        if (!InetAddress.getByName(call.request.local.remoteAddress).isLoopbackAddress) {
            call.respond(HttpStatusCode.Forbidden, HostError(HostErrorBody("403", "仅允许本机访问")))
        }
    }
}

fun main(args: Array<String>) {
    val options = args.toList().windowed(2, 2, partialWindows = false)
        .associate { it[0] to it[1] }
    val dbPath = options.getValue("--db")
    val modulesDir = options.getValue("--modules")
    val port = options.getValue("--port").toInt()
    val bind = options["--bind"] ?: "0.0.0.0"
    val deviceId = options.getValue("--device-id")
    val productId = options.getValue("--product-id")
    val serverToken = options["--server-token"] ?: System.getenv("YF_SERVER_TOKEN")
    val assets = HostAssets(options["--assets"]?.let(::File))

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
    fun setting(key: String): String? = core.read(
        ReadRequest(
            "settings",
            "settings",
            mapOf(
                "scope" to JsonPrimitive("product"),
                "owner_id" to JsonPrimitive(productId),
                "key" to JsonPrimitive(key),
            ),
            limit = 1,
        ),
    ).items.firstOrNull()?.get("value_json")?.jsonPrimitive?.contentOrNull
        ?.removeSurrounding("\"")

    fun pairingEnabled(): Boolean = setting("sync_pairing_enabled") == "true"

    val lan = LanPeers(core, productId, deviceId, port, assets, ::pairingEnabled, setOf("companion_summary"))

    fun peerFromToken(token: String?): PeerRecord? =
        token?.let { value -> core.peers().find { it.pairSecret == value } }

    fun peerFromCall(call: io.ktor.server.application.ApplicationCall): PeerRecord? =
        peerFromToken(call.request.headers["X-YF-Peer-Token"])

    fun discoveredDevices(): List<DiscoveredDevice> = lan.discovered.value
        .sortedWith(compareBy({ it.productId }, { it.deviceId }))
        .map {
            DiscoveredDevice(
                id = it.deviceId,
                name = it.productId,
                kind = "unknown",
                productId = it.productId,
                host = it.host,
                port = it.port,
            )
        }

    suspend fun error(call: io.ktor.server.application.ApplicationCall, code: HttpStatusCode, message: String) {
        call.respond(code, HostError(HostErrorBody(code.value.toString(), message)))
    }

    suspend fun saveAsset(call: io.ktor.server.application.ApplicationCall, sha: String, assetId: String) {
        val mime = call.request.queryParameters["mime"] ?: "application/octet-stream"
        val data = call.receive<ByteArray>()
        try {
            assets.save(sha, assetId, mime, data)
        } catch (failure: IllegalArgumentException) {
            error(call, HttpStatusCode.BadRequest, failure.message.orEmpty())
            return
        }
        call.respond(HttpStatusCode.NoContent)
    }

    val server = embeddedServer(Netty, host = bind, port = port) {
        install(ContentNegotiation) { json(json) }
        install(WebSockets)
        routing {
            route("/core/v1") {
                install(LocalCoreAccess)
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
                get("/devices") {
                    call.respond(discoveredDevices())
                }
                post("/sync/discover") {
                    call.respond(discoveredDevices())
                }
                get("/peers") {
                    call.respond(core.peers())
                }
                get("/sync/listen") {
                    call.respond(PairingListener(port, lanAddresses().mapNotNull { it.hostAddress }))
                }
                get("/peers/{peer_id}/snapshot/{module_id}") {
                    val peer = call.parameters["peer_id"]?.let(core::peer)
                        ?: return@get error(call, HttpStatusCode.NotFound, "未找到配对软件")
                    try {
                        call.respond(lan.snapshot(peer, call.parameters["module_id"].orEmpty()))
                    } catch (failure: PeerFailure) {
                        error(call, HttpStatusCode.fromValue(failure.status), failure.message.orEmpty())
                    } catch (failure: java.io.IOException) {
                        error(call, HttpStatusCode.BadGateway, "无法连接对端软件：${failure.message}")
                    }
                }
                post("/pair") {
                    val request = call.receive<PairDeviceRequest>()
                    try {
                        call.respond(lan.pairDiscovered(request.productId, request.deviceId))
                    } catch (failure: PeerFailure) {
                        error(call, HttpStatusCode.fromValue(failure.status), failure.message.orEmpty())
                    } catch (failure: java.io.IOException) {
                        error(call, HttpStatusCode.BadGateway, "无法连接对端软件：${failure.message}")
                    }
                }
                post("/pair/address") {
                    val request = call.receive<PairAddressRequest>()
                    try {
                        call.respond(lan.pair(request.host, request.port, request.name, request.kind))
                    } catch (failure: PeerFailure) {
                        error(call, HttpStatusCode.fromValue(failure.status), failure.message.orEmpty())
                    } catch (failure: IllegalArgumentException) {
                        error(call, HttpStatusCode.BadRequest, failure.message.orEmpty())
                    } catch (failure: java.io.IOException) {
                        error(call, HttpStatusCode.BadGateway, "无法连接对端软件：${failure.message}")
                    }
                }
                post("/peers/{peer_id}/grant") {
                    val peerId = call.parameters["peer_id"]!!
                    val request = call.receive<GrantRequest>()
                    try {
                        core.grant(peerId, request)
                    } catch (failure: IllegalArgumentException) {
                        return@post error(call, HttpStatusCode.BadRequest, failure.message.orEmpty())
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/peers/{peer_id}/grants") {
                    call.respond(core.grants(call.parameters["peer_id"]!!))
                }
                post("/peers/{peer_id}/revoke") {
                    val peerId = call.parameters["peer_id"]!!
                    val request = call.receive<GrantRequest>()
                    core.revokeGrant(peerId, request.moduleId, request.resourceId)
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/sync/conflicts") {
                    call.respond(core.syncConflicts())
                }
                post("/sync/run") {
                    try {
                        val request = call.receive<SyncRunRequest>()
                        val result = if (request.channel == "server") {
                            SyncRunner(core, deviceId, productId, assets, null, serverToken).runServer(request.direction)
                        } else {
                            val peer = request.peerId?.let(core::peer)
                                ?: return@post error(call, HttpStatusCode.BadRequest, "缺少 peer_id")
                            lan.run(peer, request.direction)
                        }
                        call.respond(result)
                    } catch (failure: PeerFailure) {
                        error(call, HttpStatusCode.fromValue(failure.status), failure.message.orEmpty())
                    } catch (error: Exception) {
                        error(call, HttpStatusCode.InternalServerError, error.message ?: "同步失败")
                    }
                }
            }

            route("/peer/v1") {
                get("/info") {
                    call.respond(PeerInfo(productId, deviceId))
                }
                post("/pair/request") {
                    val request = call.receive<PairRequest>()
                    try {
                        call.respond(lan.accept(request, call.request.local.remoteAddress))
                    } catch (failure: PeerFailure) {
                        error(call, HttpStatusCode.fromValue(failure.status), failure.message.orEmpty())
                    }
                }
                get("/grants") {
                    val peer = peerFromCall(call)
                        ?: return@get error(call, HttpStatusCode.Unauthorized, "token 无效")
                    call.respond(core.grants(peer.id))
                }
                post("/pull") {
                    val peer = peerFromCall(call)
                        ?: return@post error(call, HttpStatusCode.Unauthorized, "token 无效")
                    val request = call.receive<SyncPullRequest>()
                    if (request.deviceId != peer.deviceId) {
                        return@post error(call, HttpStatusCode.Forbidden, "device_id 不匹配")
                    }
                    call.respond(core.pullForPeer(peer.id, request))
                }
                post("/push") {
                    val peer = peerFromCall(call)
                        ?: return@post error(call, HttpStatusCode.Unauthorized, "token 无效")
                    val request = call.receive<SyncPushRequest>()
                    if (request.deviceId != peer.deviceId) {
                        return@post error(call, HttpStatusCode.Forbidden, "device_id 不匹配")
                    }
                    call.respond(core.pushFromPeer(peer.id, request))
                }
                post("/call") {
                    error(call, HttpStatusCode.NotFound, "未声明可调用能力")
                }
                get("/assets") {
                    val peer = peerFromCall(call)
                        ?: return@get error(call, HttpStatusCode.Unauthorized, "token 无效")
                    call.respond(
                        AssetListResponse(
                            assets.list().filter { asset ->
                                core.peerCanAccessAsset(peer.id, asset.assetId, write = false)
                            },
                        ),
                    )
                }
                get("/assets/{sha256}") {
                    val peer = peerFromCall(call)
                        ?: return@get error(call, HttpStatusCode.Unauthorized, "token 无效")
                    val sha = call.parameters["sha256"]!!
                    val matching = assets.list().filter { it.sha256 == sha }
                    if (matching.isEmpty()) return@get error(call, HttpStatusCode.NotFound, "附件不存在")
                    if (matching.none { core.peerCanAccessAsset(peer.id, it.assetId, write = false) }) {
                        return@get error(call, HttpStatusCode.Forbidden, "附件未授权")
                    }
                    val file = assets.file(sha)
                        ?: return@get error(call, HttpStatusCode.NotFound, "附件不存在")
                    call.respondBytes(file.readBytes(), ContentType.Application.OctetStream)
                }
                post("/assets/{sha256}") {
                    val peer = peerFromCall(call)
                        ?: return@post error(call, HttpStatusCode.Unauthorized, "token 无效")
                    val sha = call.parameters["sha256"]!!
                    val assetId = call.request.queryParameters["asset_id"]
                        ?: return@post error(call, HttpStatusCode.BadRequest, "缺少 asset_id")
                    if (!core.peerCanAccessAsset(peer.id, assetId, write = true)) {
                        return@post error(call, HttpStatusCode.Forbidden, "附件未授权")
                    }
                    saveAsset(call, sha, assetId)
                }
            }

            if (!serverToken.isNullOrBlank()) {
                route("/server-sync/v1") {
                    post("/pull") {
                        if (call.request.headers["X-YF-Server-Token"] != serverToken) {
                            return@post error(call, HttpStatusCode.Unauthorized, "server token 无效")
                        }
                        val request = call.receive<SyncPullRequest>()
                        call.respond(core.pull(request))
                    }
                    post("/push") {
                        if (call.request.headers["X-YF-Server-Token"] != serverToken) {
                            return@post error(call, HttpStatusCode.Unauthorized, "server token 无效")
                        }
                        call.respond(core.push(call.receive<SyncPushRequest>(), rebroadcast = true))
                    }
                    get("/assets") {
                        if (call.request.headers["X-YF-Server-Token"] != serverToken) {
                            return@get error(call, HttpStatusCode.Unauthorized, "server token 无效")
                        }
                        call.respond(AssetListResponse(assets.list()))
                    }
                    get("/assets/{sha256}") {
                        if (call.request.headers["X-YF-Server-Token"] != serverToken) {
                            return@get error(call, HttpStatusCode.Unauthorized, "server token 无效")
                        }
                        val file = assets.file(call.parameters["sha256"]!!)
                            ?: return@get error(call, HttpStatusCode.NotFound, "附件不存在")
                        call.respondBytes(file.readBytes(), ContentType.Application.OctetStream)
                    }
                    post("/assets/{sha256}") {
                        if (call.request.headers["X-YF-Server-Token"] != serverToken) {
                            return@post error(call, HttpStatusCode.Unauthorized, "server token 无效")
                        }
                        val sha = call.parameters["sha256"]!!
                        val assetId = call.request.queryParameters["asset_id"]
                            ?: return@post error(call, HttpStatusCode.BadRequest, "缺少 asset_id")
                        saveAsset(call, sha, assetId)
                    }
                }
            }
        }
    }

    server.start(wait = false)
    if (!InetAddress.getByName(bind).isLoopbackAddress) {
        runCatching { lan.start() }.onFailure { System.err.println("yumeCore mDNS: ${it.message}") }
    }
    Runtime.getRuntime().addShutdownHook(
        Thread {
            lan.stop()
            core.close()
            runCatching { server.stop(500, 1_000) }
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
