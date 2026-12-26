package com.sonora.car.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLDecoder

/**
 * Lightweight local LAN companion server so the driver can scan a QR code on the car screen
 * and submit their QQ Music Cookie from their phone browser without typing on the car screen.
 */
class QQLanCompanionServer(
    private val scope: CoroutineScope,
    private val onCookieReceived: (String) -> Unit,
    private val pageTitle: String = "Sonora 车机 · QQ 音乐配对",
    private val pageHint: String = "粘贴 y.qq.com 的 Cookie（含 uin 和 qm_keyst）一键发送到车机：",
    private val placeholder: String = "uin=...; qm_keyst=..."
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start(): String? {
        stop()
        val ip = findLanIp() ?: return null
        return runCatching {
            val ss = ServerSocket(0)
            serverSocket = ss
            val port = ss.localPort
            acceptJob = scope.launch(Dispatchers.IO) {
                while (isActive && !ss.isClosed) {
                    runCatching {
                        ss.accept().use { sock ->
                            sock.soTimeout = 5000
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                            val reqLine = reader.readLine() ?: return@use
                            var contentLen = 0
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isBlank()) break
                                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                    contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                                }
                            }
                            if (reqLine.startsWith("POST")) {
                                val buf = CharArray(contentLen.coerceIn(0, 16384))
                                var read = 0
                                while (read < buf.size) {
                                    val n = reader.read(buf, read, buf.size - read)
                                    if (n <= 0) break
                                    read += n
                                }
                                val body = String(buf, 0, read)
                                val rawCookie = body.substringAfter("cookie=", "")
                                val decoded = URLDecoder.decode(rawCookie, "UTF-8")
                                onCookieReceived(decoded)
                                writeHttp(sock.getOutputStream(), "<h3>已发送到 Sonora 车机，请在车机屏幕查看同步状态。</h3>")
                            } else {
                                writeHttp(sock.getOutputStream(), buildFormHtml())
                            }
                        }
                    }
                }
            }
            "http://$ip:$port/"
        }.getOrNull()
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun writeHttp(out: java.io.OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun findLanIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nif ->
            if (!nif.isUp || nif.isLoopback) return@forEach
            nif.inetAddresses?.toList()?.forEach { addr ->
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    return@runCatching addr.hostAddress
                }
            }
        }
        null
    }.getOrNull()

    private fun buildFormHtml(): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$pageTitle</title>
        <style>body{font-family:sans-serif;padding:24px;background:#0b0d11;color:#f3f5f8}textarea{width:100%;height:140px;border-radius:12px;padding:12px;background:#1a202c;color:#fff;border:1px solid #334155}button{margin-top:14px;width:100%;height:48px;border-radius:12px;border:none;background:#1db954;color:#fff;font-size:16px;font-weight:bold}</style>
        </head><body><h2>$pageTitle</h2><p>$pageHint</p>
        <form method="POST"><textarea name="cookie" placeholder="$placeholder"></textarea><button type="submit">发送到车机</button></form></body></html>
    """.trimIndent()
}
