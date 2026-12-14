package com.signaldesk.companion

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ApiResult(
    val ok: Boolean,
    val statusCode: Int,
    val json: JSONObject? = null,
    val errorHinglish: String? = null
)

object ApiClient {

    private fun normalizeBaseUrl(raw: String): String {
        return raw.trim().trimEnd('/')
    }

    private fun parseJsonStrictly(statusCode: Int, contentType: String?, body: String): ApiResult {
        val trimmed = body.trim()
        val looksLikeHtml = trimmed.startsWith("<!doctype", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            (contentType?.contains("text/html", ignoreCase = true) == true)

        if (looksLikeHtml) {
            return ApiResult(
                ok = false,
                statusCode = statusCode,
                errorHinglish = "Server ne JSON ki jagah HTML page bheja (HTTP $statusCode). Kripya sahi public SignalDesk Server URL check karein (login wall ya galat URL ho sakta hai)."
            )
        }

        return try {
            val json = JSONObject(if (trimmed.isEmpty()) "{}" else trimmed)
            val isOk = statusCode in 200..299 && json.optBoolean("ok", true)
            if (isOk) {
                ApiResult(ok = true, statusCode = statusCode, json = json)
            } else {
                val msg = json.optString("error", "Server error (HTTP $statusCode).")
                ApiResult(ok = false, statusCode = statusCode, json = json, errorHinglish = msg)
            }
        } catch (e: Exception) {
            ApiResult(
                ok = false,
                statusCode = statusCode,
                errorHinglish = "Server ka response valid JSON nahi tha (HTTP $statusCode). Sahi Server URL daalein."
            )
        }
    }

    fun pair(baseUrl: String, pairingCode: String, deviceName: String): ApiResult {
        val payload = JSONObject().apply {
            put("pairingCode", pairingCode.trim().uppercase())
            put("deviceName", deviceName)
        }
        return postJson("${normalizeBaseUrl(baseUrl)}/api/companion/pair", pairingCode, payload)
    }

    fun sendFrameRaw(
        baseUrl: String,
        pairingCode: String,
        imageBytes: ByteArray,
        mimeType: String = "image/jpeg",
        sharingState: String = "sharing",
        sessionId: String = "",
        companionToken: String = ""
    ): ApiResult {
        val urlStr = "${normalizeBaseUrl(baseUrl)}/api/companion/frame-raw"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(imageBytes.size)
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("Content-Type", mimeType)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Pairing-Code", pairingCode.trim().uppercase())
                setRequestProperty("X-Sharing-State", sharingState)
                if (sessionId.isNotBlank()) setRequestProperty("X-Session-Id", sessionId.trim())
                if (companionToken.isNotBlank()) setRequestProperty("X-Companion-Token", companionToken.trim())
            }
            conn.outputStream.use { os ->
                os.write(imageBytes)
                os.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } } ?: ""
            parseJsonStrictly(code, conn.contentType, body)
        } catch (e: Exception) {
            ApiResult(
                ok = false,
                statusCode = 0,
                errorHinglish = "Frame upload fail hui: ${e.message ?: "Network error"}"
            )
        } finally {
            conn?.disconnect()
        }
    }

    fun sendFrame(
        baseUrl: String,
        pairingCode: String,
        frameBase64Jpeg: String,
        sharingState: String = "sharing",
        sessionId: String = "",
        companionToken: String = ""
    ): ApiResult {
        val payload = JSONObject().apply {
            put("pairingCode", pairingCode.trim().uppercase())
            if (sessionId.isNotBlank()) put("sessionId", sessionId.trim())
            if (companionToken.isNotBlank()) put("companionToken", companionToken.trim())
            put("imageBase64", frameBase64Jpeg)
            put("mimeType", "image/jpeg")
            put("sharingState", sharingState)
        }
        return postJson("${normalizeBaseUrl(baseUrl)}/api/companion/frame", pairingCode, payload)
    }

    fun updateState(
        baseUrl: String,
        pairingCode: String,
        sharingState: String,
        sessionId: String = "",
        companionToken: String = ""
    ): ApiResult {
        val payload = JSONObject().apply {
            put("pairingCode", pairingCode.trim().uppercase())
            if (sessionId.isNotBlank()) put("sessionId", sessionId.trim())
            if (companionToken.isNotBlank()) put("companionToken", companionToken.trim())
            put("sharingState", sharingState)
            put("stateOnly", true)
        }
        return postJson("${normalizeBaseUrl(baseUrl)}/api/companion/frame", pairingCode, payload)
    }

    fun getStatus(baseUrl: String, pairingCode: String): ApiResult {
        val urlStr = "${normalizeBaseUrl(baseUrl)}/api/companion/status?code=${pairingCode.trim().uppercase()}"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Pairing-Code", pairingCode.trim().uppercase())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } } ?: ""
            parseJsonStrictly(code, conn.contentType, body)
        } catch (e: Exception) {
            ApiResult(
                ok = false,
                statusCode = 0,
                errorHinglish = "Server se connect nahi ho paaya: ${e.message ?: "Network error"}"
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun postJson(urlStr: String, pairingCode: String, payload: JSONObject): ApiResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Pairing-Code", pairingCode.trim().uppercase())
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } } ?: ""
            parseJsonStrictly(code, conn.contentType, body)
        } catch (e: Exception) {
            ApiResult(
                ok = false,
                statusCode = 0,
                errorHinglish = "Request fail hui: ${e.message ?: "Network error"}"
            )
        } finally {
            conn?.disconnect()
        }
    }
}
