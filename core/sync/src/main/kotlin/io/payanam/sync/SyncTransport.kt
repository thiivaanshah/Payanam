//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** One row change on the wire (docs/sync/DESIGN.md "Protocol"). `d` is the encrypted row, null for a delete. */
data class WireChange(
    val t: String,
    val k: String,
    val op: String,
    val at: Long,
    val d: String?,
    val seq: Long = 0,
    val dev: String = "",
)

data class PullPage(val changes: List<WireChange>, val more: Boolean)

interface SyncTransport {
    /** Returns the server's key-derivation salt. */
    fun hello(): String

    fun push(device: String, changes: List<WireChange>)

    fun pull(since: Long, limit: Int): PullPage
}

class SyncHttpException(val status: Int, message: String) : IOException(message)

/** Plain HttpURLConnection: available on Android and the JVM, no new dependency. */
class HttpSyncTransport(baseUrl: String, private val token: String) : SyncTransport {
    private val base = baseUrl.trimEnd('/')

    init {
        val uri = URI(base)
        // Bearer token and blobs only ever travel over TLS, or to a loopback dev server.
        require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost"))) {
            "sync server must be https:// (http only for localhost)"
        }
    }

    override fun hello(): String {
        val body = request("GET", "/api/hello", null)
        val v = body["v"]!!.jsonPrimitive.int
        if (v != 1) throw IOException("unsupported sync protocol v$v")
        return body["salt"]!!.jsonPrimitive.content
    }

    override fun push(device: String, changes: List<WireChange>) {
        val payload = buildJsonObject {
            put("device", device)
            put(
                "changes",
                JsonArray(
                    changes.map { c ->
                        buildJsonObject {
                            put("t", c.t)
                            put("k", c.k)
                            put("op", c.op)
                            put("at", c.at)
                            put("d", c.d?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    },
                ),
            )
        }
        request("POST", "/api/push", payload.toString())
    }

    override fun pull(since: Long, limit: Int): PullPage {
        val body = request("GET", "/api/pull?since=$since&limit=$limit", null)
        val changes = body["changes"]!!.jsonArray.map { e ->
            val o = e.jsonObject
            WireChange(
                t = o["t"]!!.jsonPrimitive.content,
                k = o["k"]!!.jsonPrimitive.content,
                op = o["op"]!!.jsonPrimitive.content,
                at = o["at"]!!.jsonPrimitive.long,
                d = (o["d"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                seq = o["seq"]!!.jsonPrimitive.long,
                dev = o["dev"]!!.jsonPrimitive.content,
            )
        }
        return PullPage(changes, body["more"]!!.jsonPrimitive.boolean)
    }

    private fun request(method: String, path: String, body: String?): JsonObject {
        val conn = URI(base + path).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            if (status !in 200..299) throw SyncHttpException(status, "sync server said $status: ${text.take(200)}")
            return Json.parseToJsonElement(text).jsonObject
        } finally {
            conn.disconnect()
        }
    }
}
