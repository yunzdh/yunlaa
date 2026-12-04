package com.example.cloudbrowser

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 域名拦截器。
 *
 * 规则来源（命中任意一个即拦截）：
 *  1. 内置 assets/adblock.txt（每行一个域名，# 开头为注释，支持 hosts 格式）
 *  2. 在线订阅（filesDir/adblock_sub.txt）：支持 hosts、纯域名列表、AdGuard / ABP 的 ||domain^ 写法
 *  3. SharedPreferences 里的用户附加规则（key = adblock_extra，换行分隔）
 *
 * 另有「站点放行」名单（adblock_allow）：在这些站点上不拦截子资源。
 *
 * 匹配方式：精确命中 + 后缀命中（example.com 同时拦 sub.example.com）。
 *
 * 线程模型：WebView 的 shouldInterceptRequest 会在多个后台线程**并发**调用，
 * 所以规则集一律是「加载完成后才发布的不可变 Set」+ @Volatile，
 * 读取路径完全无锁；只有加载和写规则时才会加锁。
 */
object AdBlocker {

    /** 默认订阅源：anti-AD 的纯域名列表，可在设置里改 */
    const val DEFAULT_SUB_URL = "https://anti-ad.net/domains.txt"

    private const val SUB_FILE = "adblock_sub.txt"
    private const val MAX_SUB_BYTES = 30L * 1024 * 1024
    private const val WEEK_MS = 7L * 24 * 3600 * 1000

    @Volatile
    private var builtin: Set<String>? = null

    @Volatile
    private var userCache: Set<String>? = null

    @Volatile
    private var subCache: Set<String>? = null

    @Volatile
    private var allowCache: Set<String>? = null

    private val lock = Any()

    private val DOMAIN_OK = Regex("^[a-z0-9._-]+$")
    private val WHITESPACE = Regex("\\s+")

    /** 建议在 Activity.onCreate 里丢到后台线程预热，避免首个请求被加载卡住 */
    fun preload(ctx: Context) {
        val app = ctx.applicationContext
        builtinRules(app)
        userRules(app)
        subRules(app)
        allowRules(app)
    }

    /** 解析一行规则，不是有效「纯域名拦截规则」就返回 null */
    private fun parseRule(raw: String): String? {
        var line = raw.trim()
        if (line.isEmpty()) return null
        val c = line[0]
        if (c == '#' || c == '!' || c == '[' || c == '@') return null

        if (line.startsWith("||")) {
            // ABP / AdGuard：||example.com^ 、||example.com^$third-party
            line = line.substring(2)
            val end = line.indexOfFirst { it == '^' || it == '/' || it == '$' || it == '*' || it == ':' }
            val domain = if (end < 0) line else line.substring(0, end)
            val rest = if (end < 0) "" else line.substring(end)
            if (rest.isNotEmpty() && !rest.startsWith("^")) return null
            if (rest.contains("domain=") || rest.contains("/")) return null
            return validDomain(domain)
        }

        // hosts 格式（0.0.0.0 example.com）/ 纯域名；去掉行内注释
        val hash = line.indexOf('#')
        if (hash >= 0) line = line.substring(0, hash).trim()
        if (line.isEmpty()) return null
        return validDomain(line.split(WHITESPACE).last())
    }

    private fun validDomain(d: String): String? {
        val h = d.trim().lowercase()
        if (h.isEmpty() || !h.contains('.') || !DOMAIN_OK.matches(h)) return null
        if (h == "0.0.0.0" || h == "127.0.0.1") return null
        return h
    }

    private fun parseLines(lines: Sequence<String>, into: MutableSet<String>) {
        lines.forEach { raw -> parseRule(raw)?.let { into.add(it) } }
    }

    private fun builtinRules(ctx: Context): Set<String> {
        builtin?.let { return it }
        synchronized(lock) {
            builtin?.let { return it }
            val set = HashSet<String>(512)
            try {
                ctx.applicationContext.assets.open("adblock.txt").bufferedReader()
                    .useLines { parseLines(it, set) }
            } catch (_: Exception) {
            }
            // 加载完整后才发布，其他线程永远看不到半成品
            builtin = set
            return set
        }
    }

    private fun subRules(ctx: Context): Set<String> {
        subCache?.let { return it }
        synchronized(lock) {
            subCache?.let { return it }
            val set = HashSet<String>()
            try {
                val f = File(ctx.applicationContext.filesDir, SUB_FILE)
                if (f.exists()) f.bufferedReader().useLines { parseLines(it, set) }
            } catch (_: Exception) {
            }
            subCache = set
            return set
        }
    }

    private fun userRules(ctx: Context): Set<String> {
        userCache?.let { return it }
        synchronized(lock) {
            userCache?.let { return it }
            val raw = ctx.applicationContext
                .getSharedPreferences("cloud", Context.MODE_PRIVATE)
                .getString("adblock_extra", "") ?: ""
            val set = raw.split("\n")
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
            userCache = set
            return set
        }
    }

    private fun allowRules(ctx: Context): Set<String> {
        allowCache?.let { return it }
        synchronized(lock) {
            allowCache?.let { return it }
            val raw = ctx.applicationContext
                .getSharedPreferences("cloud", Context.MODE_PRIVATE)
                .getString("adblock_allow", "") ?: ""
            val set = raw.split("\n").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            allowCache = set
            return set
        }
    }

    private fun suffixHit(host: String, vararg sets: Set<String>): Boolean {
        var cur = host.lowercase()
        // 先查完整主机名，再逐级去掉最左侧标签
        while (true) {
            for (s in sets) if (s.contains(cur)) return true
            val dot = cur.indexOf('.')
            if (dot < 0 || dot >= cur.length - 1) return false
            cur = cur.substring(dot + 1)
        }
    }

    fun isBlocked(ctx: Context, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return suffixHit(host, builtinRules(ctx), userRules(ctx), subRules(ctx))
    }

    // ───────────── 站点放行 ─────────────

    fun isSiteAllowed(ctx: Context, pageHost: String?): Boolean {
        if (pageHost.isNullOrBlank()) return false
        val allow = allowRules(ctx)
        if (allow.isEmpty()) return false
        return suffixHit(pageHost, allow)
    }

    /** 切换某站点的放行状态，返回切换后是否「放行」 */
    fun toggleSiteAllow(ctx: Context, host: String): Boolean {
        val h = host.trim().lowercase()
        synchronized(lock) {
            val prefs = ctx.applicationContext.getSharedPreferences("cloud", Context.MODE_PRIVATE)
            val set = (prefs.getString("adblock_allow", "") ?: "").split("\n")
                .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toMutableSet()
            val nowAllowed = if (set.contains(h)) {
                set.remove(h); false
            } else {
                set.add(h); true
            }
            prefs.edit().putString("adblock_allow", set.joinToString("\n")).apply()
            allowCache = set
            return nowAllowed
        }
    }

    // ───────────── 用户规则 ─────────────

    fun addUserRule(ctx: Context, host: String) {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return
        synchronized(lock) {
            val prefs = ctx.applicationContext.getSharedPreferences("cloud", Context.MODE_PRIVATE)
            val cur = prefs.getString("adblock_extra", "") ?: ""
            val set = cur.split("\n")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableSet()
            set.add(h)
            prefs.edit().putString("adblock_extra", set.joinToString("\n")).apply()
            userCache = null
        }
    }

    fun userRuleCount(ctx: Context): Int = userRules(ctx).size

    // ───────────── 在线订阅 ─────────────

    fun subscriptionCount(ctx: Context): Int = subRules(ctx).size

    fun lastUpdate(ctx: Context): Long =
        ctx.applicationContext.getSharedPreferences("cloud", Context.MODE_PRIVATE)
            .getLong("adblock_sub_time", 0L)

    fun subscriptionUrl(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences("cloud", Context.MODE_PRIVATE)
            .getString("adblock_sub_url", DEFAULT_SUB_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_SUB_URL

    /** 用户启用过订阅（至少成功更新过一次）后，每周自动更新一次 */
    fun shouldAutoUpdate(ctx: Context): Boolean {
        val t = lastUpdate(ctx)
        return t > 0 && System.currentTimeMillis() - t > WEEK_MS
    }

    /**
     * 下载并解析订阅，成功后原子替换。**在后台线程调用**；onDone 也在该线程回调。
     * 失败时旧规则保持不变。
     */
    fun updateSubscription(ctx: Context, url: String?, onDone: (Result<Int>) -> Unit) {
        val app = ctx.applicationContext
        val target = url?.takeIf { it.isNotBlank() } ?: subscriptionUrl(app)
        Thread {
            val result = runCatching {
                val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "CloudBrowser")
                }
                try {
                    if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                    val len = conn.contentLengthLong
                    if (len > MAX_SUB_BYTES) throw IllegalStateException("too big")
                    val set = HashSet<String>(1 shl 16)
                    var total = 0L
                    conn.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { raw ->
                            total += raw.length + 1
                            if (total > MAX_SUB_BYTES) throw IllegalStateException("too big")
                            parseRule(raw)?.let { set.add(it) }
                        }
                    }
                    // 空列表才失败：订阅源里可能本来就是一份很小的自定义规则集，
                    // 强制 ≥100 条会把这类合法源全部拒掉
                    if (set.isEmpty()) throw IllegalStateException("empty list")
                    // 先写临时文件再改名，避免写一半被读到
                    val dir = app.filesDir
                    val tmp = File(dir, "$SUB_FILE.tmp")
                    tmp.bufferedWriter().use { w -> set.forEach { w.write(it); w.write("\n") } }
                    val dst = File(dir, SUB_FILE)
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = true)
                        tmp.delete()
                    }
                    synchronized(lock) { subCache = set }
                    app.getSharedPreferences("cloud", Context.MODE_PRIVATE).edit()
                        .putLong("adblock_sub_time", System.currentTimeMillis())
                        .putString("adblock_sub_url", target)
                        .apply()
                    set.size
                } finally {
                    conn.disconnect()
                }
            }
            onDone(result)
        }.start()
    }
}
