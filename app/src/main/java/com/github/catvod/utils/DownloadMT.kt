package com.github.catvod.utils

import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.*
import kotlin.math.min

object DownloadMT {
    private val THREAD_NUM: Int = 16

    fun proxyMultiThread(url: String, headers: Map<String, String>): Array<out Any?>? {
        return try {
            runBlocking { proxyAsync(url, headers) }
        } catch (e: Exception) {
            // 多线程层任何失败都回退单线程代理，不能把 null/400 丢给播放器：
            // 直链能播时，代理至少应以单连接速度能播。
            SpiderDebug.log("proxyMultiThread fallback single: " + e.message)
            try {
                ProxyVideo.proxy(url, normalize(headers))
            } catch (e2: Exception) {
                SpiderDebug.log("proxyMultiThread single fallback failed: " + e2.message)
                null
            }
        }
    }

    /** 去掉大小写重复与逐跳头，只保留一份 Range。重复 Range 头会被严格的 CDN 拒绝。 */
    private fun normalize(headers: Map<String, String>): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val seen = HashSet<String>()
        for ((key, value) in headers) {
            val lower = key.lowercase(Locale.ROOT)
            if (lower in setOf("host", "content-length", "connection", "accept-encoding", "transfer-encoding")) continue
            if (!seen.add(lower)) continue
            out[if (lower == "range") "Range" else key] = value
        }
        return out
    }

    private suspend fun proxyAsync(url: String, headers: Map<String, String>): Array<out Any?>? {
        val base = normalize(headers)
        val playerRange = base.remove("Range")

        // 探活：1MB Range，只取状态码与响应头，流必须关掉，否则连接被缓存占住。
        val probeHeaders = HashMap(base)
        probeHeaders["Range"] = "bytes=0-" + (1024 * 1024 - 1)
        val info = ProxyVideo.proxy(url, probeHeaders)
        val code = info[0] as Int
        (info[2] as? InputStream)?.close()
        SpiderDebug.log("proxyMultiThread probe code=$code playerRange=$playerRange")
        if (code != 206) return singleWithRange(url, base, playerRange)

        @Suppress("UNCHECKED_CAST")
        val resHeader = HashMap(info[3] as Map<String, String>)
        val contentRange = resHeader["Content-Range"] ?: resHeader["content-range"]
        val total = contentRange?.substringAfterLast("/")?.toLongOrNull()
        if (total == null || total <= 0) return singleWithRange(url, base, playerRange)

        // 解析播放器 Range：无 Range / 开放式 / 显式区间 / 后缀式 bytes=-N
        var start = 0L
        var end: Long
        val chunk = if (total > 1024L * 1024 * 1024 * 10) 1024L * 1024 * 32 else 1024L * 1024 * 16
        val rangeText = playerRange?.trim()?.removePrefix("bytes=")
        if (rangeText.isNullOrBlank()) {
            end = min(total - 1, chunk - 1)
        } else if (rangeText.startsWith("-")) {
            val suffix = rangeText.substring(1).toLongOrNull() ?: 0L
            if (suffix <= 0) return singleWithRange(url, base, playerRange)
            start = maxOf(0L, total - suffix)
            end = total - 1
        } else {
            val parts = rangeText.split("-", limit = 2)
            start = parts[0].toLongOrNull() ?: return singleWithRange(url, base, playerRange)
            if (start < 0 || start >= total) return singleWithRange(url, base, playerRange)
            val explicitEnd = if (parts.size > 1) parts[1].toLongOrNull() else null
            end = if (explicitEnd != null) min(explicitEnd, total - 1) else min(total - 1, start + chunk - 1)
            if (end < start) return singleWithRange(url, base, playerRange)
        }

        val length = end - start + 1
        // 小区间（探活/头部读取）单连接直达，不开 16 条连接，也不踩分片生成边界。
        if (length <= 1024L * 1024 * 2) return singleWithRange(url, base, "bytes=$start-$end")

        val partList = generatePart(start, end)
        val jobs = mutableListOf<Deferred<InputStream>>()
        for (part in partList) {
            val headerNew = HashMap(base)
            headerNew["Range"] = "bytes=" + part[0] + "-" + part[1]
            jobs += CoroutineScope(Dispatchers.IO).async {
                val res = OkHttp.newCall(url, headerNew)
                val partCode = res.code()
                if (partCode != 206) {
                    res.body()?.close()
                    throw IllegalStateException("part range ${part[0]}-${part[1]} upstream code=$partCode")
                }
                res.body()!!.byteStream()
            }
        }
        val inputStreams: List<InputStream> = try {
            jobs.awaitAll()
        } catch (e: Exception) {
            jobs.forEach { it.cancel() }
            throw e
        }

        var contentType = resHeader["Content-Type"] ?: resHeader["content-type"]
        if (contentType.isNullOrBlank() || contentType.contains("octet-stream")) {
            // 代理 URL 无扩展名，octet-stream 会让播放器当下载流；按直链扩展名给视频类型。
            contentType = mimeFromUrl(url) ?: contentType
        }
        if (contentType.isNullOrBlank()) contentType = "application/octet-stream"

        // 清逐跳/会误导播放器的响应头，再写本次区间的长度与范围。
        val clean = HashMap<String, String>()
        for ((key, value) in resHeader) {
            val lower = key.lowercase(Locale.ROOT)
            if (lower in setOf(
                    "content-length", "content-range", "content-type", "content-disposition",
                    "content-encoding", "transfer-encoding", "connection", "set-cookie"
                )
            ) continue
            clean[key] = value
        }
        clean["Accept-Ranges"] = "bytes"
        clean["Content-Length"] = length.toString()
        val full = start == 0L && end == total - 1 && playerRange.isNullOrBlank()
        if (!full) clean["Content-Range"] = "bytes $start-$end/$total"
        SpiderDebug.log("proxyMultiThread ok total=$total range=$start-$end parts=${partList.size} type=$contentType")
        return arrayOf(
            if (full) 200 else 206,
            contentType,
            SequenceInputStream(Vector(inputStreams).elements()),
            clean
        )
    }

    private fun singleWithRange(url: String, base: Map<String, String>, range: String?): Array<out Any?> {
        val single = HashMap(base)
        if (!range.isNullOrBlank()) single["Range"] = range
        return ProxyVideo.proxy(url, single)
    }

    fun generatePart(start: Long, end: Long): List<LongArray> {
        val length = end - start + 1
        val partCount = min(THREAD_NUM.toLong(), maxOf(1L, length / (512L * 1024))).toInt()
        val size = (length + partCount - 1) / partCount
        val partList = mutableListOf<LongArray>()
        var cursor = start
        while (cursor <= end) {
            val partEnd = min(cursor + size - 1, end)
            partList.add(longArrayOf(cursor, partEnd))
            cursor = partEnd + 1
        }
        return partList
    }

    private fun mimeFromUrl(url: String): String? {
        val path = url.substringBefore("?").lowercase(Locale.ROOT)
        return when (path.substringAfterLast(".", "")) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "flv" -> "video/x-flv"
            "ts" -> "video/MP2T"
            "wmv" -> "video/x-ms-wmv"
            "mpg", "mpeg" -> "video/mpeg"
            "3gp" -> "video/3gpp"
            else -> null
        }
    }
}
