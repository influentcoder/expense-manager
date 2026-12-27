package com.influentcoder.expenses.mcp

import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * MCP over Streamable HTTP, tools only. Serves both the stateless 2026-07-28 revision, where every
 * request carries its version, and clients that still open with the older `initialize` handshake.
 * Needs no session in either case, so a restart of the app is invisible to the client.
 */
class McpHandler(private val tools: Tools, private val version: String, private val token: () -> String) {

    fun handle(req: HttpRequest): HttpResponse {
        // Browsers always send Origin on cross-site POSTs; nothing but a local page has business here.
        if (req.headers["origin"]?.let(::isLocal) == false) return HttpResponse(403)
        if (req.path != "/mcp") return HttpResponse(404)
        if (!authorized(req.headers["authorization"])) return HttpResponse(401)
        if (req.method != "POST") return HttpResponse(405)

        val msg = runCatching { Json.parseToJsonElement(req.body.decodeToString()) as JsonObject }.getOrNull()
            ?: return error(400, JsonNull, PARSE_ERROR, "Body must be a single JSON-RPC object")
        val method = msg["method"].text() ?: return error(400, msg["id"] ?: JsonNull, INVALID_REQUEST, "Missing method")
        val id = msg["id"] ?: return HttpResponse(202)
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())

        val declared = (params["_meta"] as? JsonObject)?.get(VERSION_KEY).text()
        val header = req.headers["mcp-protocol-version"]
        val modern = method != "initialize" && (declared != null || (header != null && header !in LEGACY))
        if (modern) {
            if (header != (declared ?: header)) return error(400, id, HEADER_MISMATCH, "MCP-Protocol-Version header does not match _meta")
            val requested = declared ?: header
            if (requested != MODERN) return error(400, id, UNSUPPORTED_VERSION, "Unsupported protocol version") {
                putJsonArray("supported") { (listOf(MODERN) + LEGACY).forEach { add(it) } }
                put("requested", requested)
            }
            if (declared == null) return error(400, id, INVALID_PARAMS, "Missing $VERSION_KEY in _meta")
            if (req.headers["mcp-method"] != method) return error(400, id, HEADER_MISMATCH, "Mcp-Method header does not match body")
            if (method == "tools/call" && req.headers["mcp-name"]?.let(::decode) != params["name"].text()) {
                return error(400, id, HEADER_MISMATCH, "Mcp-Name header does not match body")
            }
        }

        val result: JsonObject = when (method) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", params["protocolVersion"].text().takeIf { it in LEGACY } ?: LEGACY.first())
                put("capabilities", CAPABILITIES)
                put("serverInfo", serverInfo())
                put("instructions", tools.instructions)
            }
            "server/discover" -> buildJsonObject {
                putJsonArray("supportedVersions") { (listOf(MODERN) + LEGACY).forEach { add(it) } }
                put("capabilities", CAPABILITIES)
                putJsonObject("_meta") { put("io.modelcontextprotocol/serverInfo", serverInfo()) }
                put("instructions", tools.instructions)
                cacheable()
            }
            "ping" -> JsonObject(emptyMap())
            "tools/list" -> buildJsonObject {
                put("tools", tools.definitions)
                if (modern) cacheable()
            }
            "tools/call" -> {
                val name = params["name"].text()
                val tool = tools.find(name) ?: return error(if (modern) 400 else 200, id, INVALID_PARAMS, "Unknown tool: $name")
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                call(tool, args)
            }
            else -> return error(if (modern) 404 else 200, id, METHOD_NOT_FOUND, "Method not found: $method")
        }
        return reply(200, id) { put("result", if (modern) JsonObject(result + ("resultType" to JsonPrimitive("complete"))) else result) }
    }

    /** Failures go back as tool results, not protocol errors, so the model can read them and retry. */
    private fun call(tool: Tool, args: JsonObject): JsonObject {
        val result = runCatching { runBlocking { tool.run(args) } }
        val failure = result.exceptionOrNull()
        val text = result.getOrNull()?.toString() ?: failure?.message ?: failure!!.javaClass.simpleName
        return buildJsonObject {
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
            put("isError", failure != null)
        }
    }

    private fun authorized(header: String?): Boolean =
        header != null && MessageDigest.isEqual(header.toByteArray(), "Bearer ${token()}".toByteArray())

    private fun isLocal(origin: String): Boolean =
        runCatching { URI(origin).host }.getOrNull() in setOf("localhost", "127.0.0.1", "[::1]")

    private fun decode(header: String): String =
        if (header.startsWith("=?base64?") && header.endsWith("?=")) {
            runCatching { Base64.getDecoder().decode(header.removePrefix("=?base64?").removeSuffix("?=")).decodeToString() }.getOrDefault(header)
        } else {
            header
        }

    private fun serverInfo() = buildJsonObject { put("name", "expenses"); put("version", version) }

    private fun kotlinx.serialization.json.JsonObjectBuilder.cacheable() {
        put("ttlMs", 3_600_000)
        put("cacheScope", "private")
    }

    private fun error(
        status: Int, id: JsonElement, code: Int, message: String,
        data: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null,
    ) = reply(status, id) {
        putJsonObject("error") {
            put("code", code)
            put("message", message)
            data?.let { putJsonObject("data", it) }
        }
    }

    private fun reply(status: Int, id: JsonElement, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        HttpResponse(status, buildJsonObject { put("jsonrpc", "2.0"); put("id", id); body() }.toString())

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        const val MODERN = "2026-07-28"
        val LEGACY = listOf("2025-11-25", "2025-06-18", "2025-03-26")
        const val VERSION_KEY = "io.modelcontextprotocol/protocolVersion"
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val HEADER_MISMATCH = -32020
        const val UNSUPPORTED_VERSION = -32022
        private val CAPABILITIES = buildJsonObject { putJsonObject("tools") {} }
    }
}
