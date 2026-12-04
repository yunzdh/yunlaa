package com.example.cloudbrowser

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.text.Html
import android.text.TextUtils
import java.util.concurrent.Executors

/**
 * 历史 / 书签的 SQLite 存储（替代原来塞在 SharedPreferences 里的长字符串）。
 *
 *  - 历史按 url 去重，保留最近 [HISTORY_MAX] 条；
 *  - 写历史走单线程后台队列，不阻塞页面加载回调；
 *  - 提供地址栏联想查询、书签导入 / 导出（Netscape HTML，各大浏览器通用）。
 */
class Store private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "cloud.db", null, 1) {

    data class Entry(val title: String, val url: String, val time: Long)

    private val io = Executors.newSingleThreadExecutor()
    private var writes = 0

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE history(url TEXT PRIMARY KEY, title TEXT NOT NULL, ts INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX idx_history_ts ON history(ts DESC)")
        db.execSQL("CREATE TABLE bookmarks(url TEXT PRIMARY KEY, title TEXT NOT NULL, ts INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    companion object {
        const val HISTORY_MAX = 5000

        @Volatile
        private var inst: Store? = null

        fun get(ctx: Context): Store =
            inst ?: synchronized(this) {
                inst ?: Store(ctx.applicationContext).also { inst = it }
            }
    }

    // ───────────── 历史 ─────────────

    fun addHistory(title: String, url: String) {
        val now = System.currentTimeMillis()
        io.execute {
            try {
                val cv = ContentValues().apply {
                    put("url", url)
                    put("title", title)
                    put("ts", now)
                }
                writableDatabase.insertWithOnConflict("history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                if (++writes % 50 == 0) {
                    writableDatabase.execSQL(
                        "DELETE FROM history WHERE url NOT IN " +
                            "(SELECT url FROM history ORDER BY ts DESC LIMIT $HISTORY_MAX)"
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    /** 页面标题往往比 onPageFinished 更晚才确定，到了再补上 */
    fun updateTitle(title: String, url: String) {
        io.execute {
            try {
                val cv = ContentValues().apply { put("title", title) }
                writableDatabase.update("history", cv, "url=?", arrayOf(url))
            } catch (_: Exception) {
            }
        }
    }

    fun history(limit: Int): List<Entry> = query("history", limit)

    fun clearHistory() {
        try {
            writableDatabase.delete("history", null, null)
        } catch (_: Exception) {
        }
    }

    // ───────────── 书签 ─────────────

    fun bookmarks(): List<Entry> = query("bookmarks", 2000)

    /** 地址栏星标用：O(1) 主键查找，避免为判断「是否已收藏」把整表读出来 */
    fun hasBookmark(url: String): Boolean = try {
        readableDatabase.rawQuery(
            "SELECT 1 FROM bookmarks WHERE url=? LIMIT 1", arrayOf(url)
        ).use { c -> c.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    fun removeBookmark(url: String) = remove("bookmarks", url)

    fun addBookmark(title: String, url: String) {
        try {
            val cv = ContentValues().apply {
                put("url", url)
                put("title", title)
                put("ts", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {
        }
    }

    // ───────────── 通用 ─────────────

    /** table 只能是 "history" 或 "bookmarks" */
    fun remove(table: String, url: String) {
        if (table != "history" && table != "bookmarks") return
        try {
            writableDatabase.delete(table, "url=?", arrayOf(url))
        } catch (_: Exception) {
        }
    }

    fun clear(table: String) {
        if (table != "history" && table != "bookmarks") return
        try {
            writableDatabase.delete(table, null, null)
        } catch (_: Exception) {
        }
    }

    private fun query(table: String, limit: Int): List<Entry> {
        val out = ArrayList<Entry>()
        try {
            readableDatabase.rawQuery(
                "SELECT title, url, ts FROM $table ORDER BY ts DESC LIMIT $limit", null
            ).use { c ->
                while (c.moveToNext()) out.add(Entry(c.getString(0), c.getString(1), c.getLong(2)))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 地址栏联想：书签优先，其次按最近访问时间的历史；url 或标题包含关键词即命中 */
    fun suggest(q: String, limit: Int): List<Entry> {
        val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val seen = LinkedHashMap<String, Entry>()
        try {
            readableDatabase.rawQuery(
                "SELECT title, url, ts, 1 AS b FROM bookmarks " +
                    "WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' " +
                    "UNION ALL " +
                    "SELECT title, url, ts, 0 AS b FROM history " +
                    "WHERE url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' " +
                    "ORDER BY b DESC, ts DESC LIMIT ${limit * 3}",
                arrayOf(like, like, like, like)
            ).use { c ->
                while (c.moveToNext() && seen.size < limit) {
                    val url = c.getString(1)
                    if (!seen.containsKey(url)) seen[url] = Entry(c.getString(0), url, c.getLong(2))
                }
            }
        } catch (_: Exception) {
        }
        return seen.values.toList()
    }

    // ───────────── 旧数据迁移 ─────────────

    /** 把早期版本存在 SharedPreferences 里的历史 / 书签搬进数据库（只会执行一次） */
    fun migrateLegacy(prefs: SharedPreferences) {
        try {
            for (key in arrayOf("bookmarks", "history")) {
                val raw = prefs.getString(key, null) ?: continue
                val db = writableDatabase
                db.beginTransaction()
                try {
                    var ts = System.currentTimeMillis()
                    raw.split("\n").filter { it.contains("\t") }.forEach { line ->
                        val title = line.substringBeforeLast("\t")
                        val url = line.substringAfterLast("\t")
                        val cv = ContentValues().apply {
                            put("url", url)
                            put("title", title)
                            put("ts", ts--)
                        }
                        db.insertWithOnConflict(key, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                prefs.edit().remove(key).apply()
            }
        } catch (_: Exception) {
        }
    }

    // ───────────── 书签导入 / 导出 ─────────────

    fun exportBookmarksHtml(): String {
        val sb = StringBuilder()
        sb.append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n")
        sb.append("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
        sb.append("<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n")
        bookmarks().forEach {
            sb.append("    <DT><A HREF=\"").append(TextUtils.htmlEncode(it.url))
                .append("\" ADD_DATE=\"").append(it.time / 1000).append("\">")
                .append(TextUtils.htmlEncode(it.title.ifBlank { it.url }))
                .append("</A>\n")
        }
        sb.append("</DL><p>\n")
        return sb.toString()
    }

    /** 解析 Netscape 书签 HTML（Chrome / Firefox / Edge 导出的都是这个格式），返回导入条数 */
    fun importBookmarksHtml(html: String): Int {
        val re = Regex(
            "<A\\s[^>]*?HREF=\"([^\"]+)\"[^>]*>(.*?)</A>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        var n = 0
        var ts = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            re.findAll(html).forEach { m ->
                val url = Html.fromHtml(m.groupValues[1], Html.FROM_HTML_MODE_LEGACY).toString().trim()
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return@forEach
                val title = Html.fromHtml(m.groupValues[2], Html.FROM_HTML_MODE_LEGACY).toString()
                    .replace(Regex("[\\t\\r\\n]+"), " ").trim()
                val cv = ContentValues().apply {
                    put("url", url)
                    put("title", title.ifBlank { url })
                    put("ts", ts--)
                }
                if (db.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) n++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }
}
