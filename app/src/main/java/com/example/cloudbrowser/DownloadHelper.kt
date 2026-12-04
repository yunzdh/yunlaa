package com.example.cloudbrowser

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.webkit.URLUtil

/**
 * 基于系统 DownloadManager 的下载封装。
 *
 * 选它而不是自己写流式下载的理由：
 *  - 断点续传、失败重试、系统通知都是现成的；
 *  - 下载在系统进程里进行，App 被杀也不会中断；
 *  - 兼容 Android 10+ 的分区存储，落盘位置由系统处理。
 *
 * 代价是没法做多线程分段下载，速度受单连接限制。
 */
object DownloadHelper {

    data class Item(
        val id: Long,
        val title: String,
        val downloaded: Long,
        val total: Long,
        val status: Int
    ) {
        val isRunning: Boolean
            get() = status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_PAUSED

        val isDone: Boolean get() = status == DownloadManager.STATUS_SUCCESSFUL

        val percent: Int
            get() = when {
                total <= 0L -> 0
                isDone -> 100
                else -> ((downloaded * 100) / total).toInt().coerceIn(0, 100)
            }

        val sizeText: String
            get() = if (total > 0) "${fmt(downloaded)} / ${fmt(total)}" else fmt(downloaded)

        private fun fmt(b: Long): String = when {
            b >= 1L shl 30 -> String.format("%.1f GB", b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> String.format("%.1f MB", b / (1L shl 20).toDouble())
            b >= 1L shl 10 -> String.format("%.1f KB", b / (1L shl 10).toDouble())
            else -> "$b B"
        }
    }

    /** 发起下载，返回 requestId；失败返回 -1 */
    fun enqueue(
        ctx: Context,
        url: String,
        userAgent: String?,
        cookie: String?,
        mime: String?,
        contentDisposition: String?,
        referer: String? = null
    ): Long {
        return try {
            val name = guessName(url, mime, contentDisposition)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                setDescription("来自 Cloud 浏览器")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                // 不少站点会校验来源页，缺了 Referer 会直接返回 403
                if (!referer.isNullOrBlank()) addRequestHeader("Referer", referer)
                if (!mime.isNullOrBlank()) setMimeType(mime)
            }
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
        } catch (e: Exception) {
            -1L
        }
    }

    private val GENERIC_MIME = setOf(
        "application/octet-stream", "binary/octet-stream",
        "application/force-download", "application/download",
        "application/x-download", "application/unknown"
    )

    private fun cleanName(n: String): String =
        n.trim().replace('/', '_').replace('\\', '_')

    /** 从 URL 路径最后一段取文件名；没有扩展名就返回 null */
    private fun nameFromUrl(url: String): String? {
        return try {
            val seg = Uri.parse(url).lastPathSegment?.let { Uri.decode(it) } ?: return null
            val n = cleanName(seg)
            // 只认「像扩展名」的后缀，避免把 a.php?id=1 这类当成文件
            if (Regex(".+\\.[A-Za-z0-9]{1,8}$").matches(n)) n else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 文件名优先级：Content-Disposition > URL 里自带扩展名的文件名 > 按 MIME 补扩展名。
     * 不再用 URLUtil.guessFileName：服务器把 zip 标成 application/octet-stream 时，
     * 它会把 .zip 强行改成 .bin。
     */
    fun resolveName(url: String, disposition: String?, mime: String?): String {
        parseDispositionName(disposition)?.let { return it }
        nameFromUrl(url)?.let { return it }
        val m = mime?.substringBefore(';')?.trim()?.lowercase()
        val ext = if (m.isNullOrBlank() || m in GENERIC_MIME) null
        else MimeTypeMap.getSingleton().getExtensionFromMimeType(m)
        val base = "cloud_${System.currentTimeMillis()}"
        return if (ext != null) "$base.$ext" else base
    }

    private fun guessName(url: String, mime: String?, disposition: String?): String =
        resolveName(url, disposition, mime)

    fun list(ctx: Context): List<Item> {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val q = DownloadManager.Query().setFilterByStatus(
            DownloadManager.STATUS_RUNNING or
                DownloadManager.STATUS_PENDING or
                DownloadManager.STATUS_PAUSED or
                DownloadManager.STATUS_SUCCESSFUL or
                DownloadManager.STATUS_FAILED
        )
        val out = ArrayList<Item>()
        try {
            dm.query(q)?.use { c ->
                val iId = c.getColumnIndex(DownloadManager.COLUMN_ID)
                val iTitle = c.getColumnIndex(DownloadManager.COLUMN_TITLE)
                val iDone = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val iTotal = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val iStatus = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                while (c.moveToNext()) {
                    out.add(
                        Item(
                            c.getLong(iId),
                            c.getString(iTitle) ?: "未命名",
                            c.getLong(iDone),
                            c.getLong(iTotal),
                            c.getInt(iStatus)
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        // 进行中的排前面
        return out.sortedBy { if (it.isRunning) 0 else 1 }
    }

    fun cancel(ctx: Context, id: Long) {
        try {
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.remove(id)
        } catch (_: Exception) {
        }
    }

    // ───────────── 网页内数据保存（data: / blob:）与打开 ─────────────

    private val DISP_NAME = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)

    private fun parseDispositionName(disposition: String?): String? =
        disposition?.let { DISP_NAME.find(it)?.groupValues?.get(1) }
            ?.let { Uri.decode(it) }
            ?.let { cleanName(it) }
            ?.takeIf { it.isNotBlank() }

    /** 优先用 Content-Disposition 里的文件名，其次 URL，最后按 MIME 类型生成 */
    fun nameFor(disposition: String?, mime: String?, url: String? = null): String =
        resolveName(url ?: "", disposition, mime)

    /** 解析 data:[<mime>][;base64],<数据>，返回 (mime, 字节)；格式不对返回 null */
    fun decodeDataUrl(url: String): Pair<String, ByteArray>? {
        return try {
            val comma = url.indexOf(',')
            if (comma < 0) return null
            val meta = url.substring(5, comma)
            val payload = url.substring(comma + 1)
            val mime = meta.substringBefore(';').trim().ifBlank { "text/plain" }
            val bytes = if (meta.contains(";base64", ignoreCase = true))
                Base64.decode(payload, Base64.DEFAULT)
            else
                Uri.decode(payload).toByteArray(Charsets.UTF_8)
            mime to bytes
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 把字节写进「下载」目录。Android 10+ 走 MediaStore（无需存储权限）；
     * 更老的系统写到应用专属的下载目录，同样不需要权限。
     */
    fun saveBytes(ctx: Context, name: String, mime: String, bytes: ByteArray): Uri? =
        saveMedia(ctx, name, mime, bytes, "download")

    /**
     * 通用媒体写入：kind = "download" 落「下载」目录，"image" 落 Pictures/CloudBrowser（相册可见）。
     * Android 10+ 走 MediaStore 并显式指定 RELATIVE_PATH——不少 ROM（MIUI / OriginOS 等）
     * 不写 RELATIVE_PATH 时插入会失败或把文件丢到集合根目录。
     */
    fun saveMedia(
        ctx: Context, name: String, mime: String, bytes: ByteArray, kind: String
    ): Uri? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val (collection, relPath) = when (kind) {
                    "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/CloudBrowser"
                    else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: return null
                val out = resolver.openOutputStream(uri)
                if (out == null) {
                    resolver.delete(uri, null, null)
                    return null
                }
                out.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } else {
                val dir = ctx.getExternalFilesDir(
                    if (kind == "image") Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
                ) ?: return null
                dir.mkdirs()
                var f = File(dir, name)
                var n = 1
                while (f.exists()) {
                    f = File(dir, "${name.substringBeforeLast('.', name)}($n)" +
                        (if (name.contains('.')) "." + name.substringAfterLast('.') else ""))
                    n++
                }
                f.writeBytes(bytes)
                Uri.fromFile(f)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 拉取一个 http(s) 资源（存图用），带 UA / Cookie / 体积上限；失败返回 null */
    fun fetch(url: String, ua: String?, cookie: String?): ByteArray? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                if (!ua.isNullOrBlank()) setRequestProperty("User-Agent", ua)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (URLUtil.guessContentType(url) == null) setRequestProperty("Accept", "*/*")
            }
            try {
                if (conn.responseCode != 200) return null
                val len = conn.contentLengthLong
                if (len > 40L * 1024 * 1024) return null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 用系统里能处理该类型的应用打开已完成的下载；没完成或没有可用应用返回 false */
    fun open(ctx: Context, id: Long): Boolean {
        return try {
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val uri = dm.getUriForDownloadedFile(id) ?: return false
            val mime = dm.getMimeTypeForDownloadedFile(id) ?: "*/*"
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        } catch (_: Exception) {
            false
        }
    }


    fun statusText(s: Int): String = when (s) {
        DownloadManager.STATUS_RUNNING -> "下载中"
        DownloadManager.STATUS_PENDING -> "等待中"
        DownloadManager.STATUS_PAUSED -> "已暂停"
        DownloadManager.STATUS_SUCCESSFUL -> "已完成"
        DownloadManager.STATUS_FAILED -> "失败"
        else -> "未知"
    }
}
