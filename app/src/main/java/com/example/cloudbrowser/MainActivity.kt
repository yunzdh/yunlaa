package com.example.cloudbrowser

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.provider.Settings
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.ValueCallback
import android.webkit.WebStorage
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONObject
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.io.File
import android.content.ComponentCallbacks2
import android.media.AudioManager
import android.os.Parcel
import android.print.PrintAttributes
import android.print.PrintManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.widget.ListPopupWindow
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat

class MainActivity : AppCompatActivity() {

    private lateinit var container: GestureFrameLayout
    private lateinit var urlBar: EditText
    private lateinit var starBtn: ImageView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var progress: ProgressBar
    private lateinit var tabCount: TextView
    private lateinit var pullHint: TextView
    private lateinit var fullscreenContainer: FrameLayout

    private val tabs = mutableListOf<WebView>()
    private lateinit var web: WebView

    private val prefs by lazy { getSharedPreferences("cloud", MODE_PRIVATE) }
    private val home = "file:///android_asset/home.html"

    private var pulling = false
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    /**
     * 去掉 WebView 特有的 "; wv" 和 "Version/4.0"：
     * 带这两个标记的 UA 会被 Google 等站点判定为「内嵌浏览器」，直接拒绝登录（disallowed_useragent）。
     */
    private val defaultUa: String by lazy {
        WebSettings.getDefaultUserAgent(this)
            .replace("; wv", "")
            .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
    }

    /** 桌面 UA 的 Chrome 版本号跟随系统 WebView，不再写死 */
    private val desktopUa: String by lazy {
        val v = Regex("Chrome/([\\d.]+)").find(defaultUa)?.groupValues?.get(1) ?: "125.0.0.0"
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$v Safari/537.36"
    }

    private val docStartSupported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    }

    /** 系统深色（跟随系统模式用） */
    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** 夜间模式最终状态：手动开关，或「跟随系统」且系统当前是深色 */
    private fun nightOn(): Boolean =
        prefs.getBoolean("night", false) ||
            (prefs.getBoolean("night_auto", false) && isSystemDark())

    /** WebView 108+ 有原生算法暗色（对图片的处理是正确的）；
     *  反色滤镜只作为老 WebView 的兜底——两者同时生效会把图片反成负片 */
    private val algoDarkSupported: Boolean by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
    }

    /** 每个标签的附加状态，挂在 WebView.tag 上 */
    private class TabState {
        /** 启动时恢复但尚未真正加载的地址（切到该标签时才加载） */
        var pendingUrl: String? = null

        /** 已决定要显示错误页、但错误页还没开始加载 */
        var errorLoading = false
        var onErrorPage = false
        var failedUrl: String? = null
        var sslProceedUrl: String? = null

        /** 这个错误页是因为「没有网络」出的，联网后可自动重试 */
        var offlineError = false

        /** shouldInterceptRequest 在后台线程读它，所以必须 @Volatile */
        @Volatile
        var loadingHost: String? = null
        var sslHost: String? = null
        var sslMsg: String? = null

        /** 无痕标签：独立 Profile、不记历史、不写入标签持久化 */
        var incognito = false

        /** 被回收 / 从磁盘恢复的标签，切过去时用它还原回退栈、表单、滚动位置 */
        var pendingState: Bundle? = null
        var lastUsed = 0L

        /** 当前页面是否已加载完成（用来区分「页内路由跳转」与「正常加载」） */
        var loaded = false
        var lastRecorded: String? = null

        /** 已注册的 document-start 脚本，开关变化时要先移除再重建 */
        val scripts = ArrayList<ScriptHandler>()
    }

    private fun st(w: WebView): TabState = (w.tag as? TabState) ?: TabState().also { w.tag = it }

    /** 标签当前的地址；还没加载的懒标签返回待加载地址 */
    private fun urlOf(w: WebView): String? = w.url ?: st(w).pendingUrl

    /** 本次运行期间用户选择「仍然继续」的证书异常主机（不持久化） */
    private val sslAllowedHosts = HashSet<String>()

    // 网页内 blob: 下载：令牌 → 请求 的映射，支持多个 blob 下载并发（单槽位会互相顶掉）
    private class BlobReq(val token: String, val name: String, val mime: String)

    private val pendingBlob = java.util.concurrent.ConcurrentHashMap<String, BlobReq>()

    private val blobBridge = object {
        @JavascriptInterface
        fun save(token: String, base64: String) {
            val req = pendingBlob.remove(token) ?: return
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val uri = DownloadHelper.saveBytes(applicationContext, req.name, req.mime, bytes)
                runOnUiThread { toast(if (uri != null) "已保存到「下载」：${req.name}" else "保存失败") }
            } catch (_: Exception) {
                runOnUiThread { toast("保存失败") }
            }
        }

        @JavascriptInterface
        fun fail(token: String, why: String) {
            pendingBlob.remove(token) ?: return
            runOnUiThread { toast(if (why == "too_big") "文件太大，暂不支持从网页内保存" else "保存失败") }
        }
    }

    // 联网后自动重试「没有网络」的错误页
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                tabs.filter { st(it).onErrorPage && st(it).offlineError }.forEach { reloadTab(it) }
            }
        }
    }
    private var netCallbackRegistered = false

    // 定位授权：同一个网站只问一次，选择会被记住
    /** 本次运行内「仅本次允许」的站点，退出应用后失效 */
    private val geoSession = HashSet<String>()

    /** 正在等用户回答的站点 → 同一站点并发的多次请求合并成一个弹窗 */
    private val geoPending = HashMap<String, MutableList<GeolocationPermissions.Callback>>()

    /** 广告拦截开关的内存副本：shouldInterceptRequest 在后台线程高频调用，不要每次都读 prefs */
    @Volatile
    private var adblockOn = true

    private var externalDialogShowing = false
    private var authDialogShowing = false

    /** 本次运行内「仅本次允许」的摄像头 / 麦克风授权，key = 站点|权限 */
    private val permSession = HashSet<String>()

    private var suggestPopup: ListPopupWindow? = null

    /** 标签状态落盘池：onStop 时序列化写盘在后台跑，避免主线程卡顿 */
    private val tabSavePool = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var activityDestroyed = false

    /** 可选：把 Mozilla Readability.js 放进 assets，阅读模式会优先用它 */
    private val readabilitySrc: String? by lazy {
        try {
            assets.open("Readability.js").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    // 书签导入 / 导出
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
            if (uri != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(Store.get(this).exportBookmarksHtml().toByteArray(Charsets.UTF_8))
                    }
                    toast("书签已导出")
                } catch (_: Exception) {
                    toast("导出失败")
                }
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    val text = contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    val n = Store.get(this).importBookmarksHtml(text)
                    toast(if (n > 0) "已导入 $n 个书签" else "没有找到可导入的书签")
                } catch (_: Exception) {
                    toast("导入失败")
                }
            }
        }

    // 文件选择
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val cb = fileCallback
            fileCallback = null
            cb?.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)
            )
        }

    // 运行时权限（摄像头 / 麦克风 / 定位）
    private var permCallback: ((Boolean) -> Unit)? = null
    private var permNeedAll = true
    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            val cb = permCallback
            permCallback = null
            val ok = res.isNotEmpty() &&
                (if (permNeedAll) res.values.all { it } else res.values.any { it })
            cb?.invoke(ok)
        }

    // 默认浏览器申请
    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            toast(if (isDefaultBrowser()) "已设为默认浏览器 ☁" else "还没有设为默认浏览器")
        }

    private companion object {
        val ENGINES = linkedMapOf(
            "baidu" to ("百度" to "https://www.baidu.com/s?wd=%s"),
            "bing" to ("必应" to "https://www.bing.com/search?q=%s"),
            "google" to ("Google" to "https://www.google.com/search?q=%s"),
            "ddg" to ("DuckDuckGo" to "https://duckduckgo.com/?q=%s"),
            "sogou" to ("搜狗" to "https://www.sogou.com/web?query=%s")
        )

        const val DARK_ON_JS =
            "(function(){var d=document.getElementById('__cbdark');" +
                "if(!d){d=document.createElement('style');d.id='__cbdark';" +
                "d.textContent='html{background:#fff !important;filter:invert(1) hue-rotate(180deg)}" +
                "img,video,picture,canvas,svg,iframe{filter:invert(1) hue-rotate(180deg)}';" +
                "document.documentElement.appendChild(d);}})()"

        const val DARK_OFF_JS =
            "(function(){var d=document.getElementById('__cbdark');if(d)d.remove();})()"

        /**
         * 阅读模式：给每个「够长的段落」的上三层祖先加分（越近权重越高），
         * 再按链接密度和 class/id 关键词修正，得分最高的容器当正文。
         * 已在阅读模式时再点一次 = 刷新页面退出。
         */
        val READER_JS = """
            (function(){
              if(document.getElementById('__cbread')){location.reload();return 'ok';}
              var W=[1,0.85,0.6];
              var scores=new Map();
              var ps=document.querySelectorAll('p');
              for(var i=0;i<ps.length;i++){
                var tx=(ps[i].innerText||'').trim();
                if(tx.length<25)continue;
                var base=tx.length+tx.split(/[，,。.;；]/).length*10;
                var el=ps[i].parentElement,d=0;
                while(el&&el!==document.body&&d<3){
                  scores.set(el,(scores.get(el)||0)+base*W[d]);
                  el=el.parentElement;d++;
                }
              }
              var best=null,bestScore=0;
              scores.forEach(function(sc,el){
                var tl=(el.innerText||'').length||1;
                var linkLen=0,as=el.querySelectorAll('a');
                for(var j=0;j<as.length;j++)linkLen+=(as[j].innerText||'').length;
                var key=((el.className&&el.className.toString()||'')+' '+(el.id||'')).toLowerCase();
                if(/comment|footer|sidebar|related|recommend|advert|share|login|menu|breadcrumb/.test(key))sc*=0.3;
                if(/article|content|post|entry|main|detail|text/.test(key)||el.tagName==='ARTICLE'||el.tagName==='MAIN')sc*=1.5;
                sc*=(1-Math.min(linkLen/tl,0.9));
                if(sc>bestScore){bestScore=sc;best=el;}
              });
              if(!best||bestScore<150)return 'none';
              var c=best.cloneNode(true);
              c.querySelectorAll('script,style,iframe,form,nav,aside,footer,button,noscript,[class*=comment],[class*=share],[class*=advert],[id*=comment]').forEach(function(n){n.remove();});
              c.querySelectorAll('img').forEach(function(img){
                var ds=img.getAttribute('data-src')||img.getAttribute('data-original')||img.getAttribute('data-lazy-src');
                if(ds)img.setAttribute('src',ds);
                img.removeAttribute('srcset');img.removeAttribute('loading');
              });
              c.querySelectorAll('*').forEach(function(n){
                for(var k=n.attributes.length-1;k>=0;k--){
                  if(n.attributes[k].name.indexOf('on')===0)n.removeAttribute(n.attributes[k].name);
                }
              });
              var box=document.createElement('div');
              box.id='__cbread';
              box.setAttribute('style','max-width:760px;margin:0 auto;padding:22px 18px 60px;font-size:18px;line-height:1.85;color:#222;font-family:serif;word-break:break-word');
              var h=document.createElement('h1');
              h.setAttribute('style','font-size:22px;line-height:1.5;margin:0 0 18px');
              h.textContent=document.title||'';
              box.appendChild(h);
              box.appendChild(c);
              var st=document.createElement('style');
              st.textContent='body{background:#fff !important;margin:0}img{max-width:100%;height:auto}';
              document.head.appendChild(st);
              document.body.innerHTML='';
              document.body.appendChild(box);
              document.body.style.background='#fff';
              window.scrollTo(0,0);
              return 'ok';
            })()
        """.trimIndent()

        const val INCOGNITO_PROFILE = "incognito"

        /** 同时保持「已加载」状态的标签上限，超出的最久未用标签会被回收成待加载 */
        const val MAX_LOADED_TABS = 6

        /** 域名 / IP / localhost，可带端口和路径；用来判断地址栏输入是不是网址 */
        val HOST_LIKE = Regex(
            "^(localhost|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:.]+\\]|" +
                "([\\p{L}\\p{N}][\\p{L}\\p{N}-]*\\.)+\\p{L}{2,})(:\\d{1,5})?([/?#].*)?$",
            RegexOption.IGNORE_CASE
        )
        val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        /** document-start 版夜间模式：页面一创建就反色，避免先闪一下白 */
        val DARK_START_JS = """
            (function(){if(window.top!==window)return;
            function a(){if(document.getElementById('__cbdark'))return;
            var d=document.createElement('style');d.id='__cbdark';
            d.textContent='html{background:#fff !important;filter:invert(1) hue-rotate(180deg)}img,video,picture,canvas,svg,iframe{filter:invert(1) hue-rotate(180deg)}';
            document.documentElement.appendChild(d);}
            if(document.documentElement)a();else document.addEventListener('readystatechange',a);})()
        """.trimIndent()

        /** 通用广告位隐藏（域名拦截挡不住的占位框） */
        val COSMETIC_JS = """
            (function(){if(window.top!==window)return;
            var css='.adsbygoogle,ins.adsbygoogle,[id^="google_ads_"],[id^="div-gpt-ad"],iframe[src*="doubleclick.net"],iframe[src*="googlesyndication"]{display:none !important}';
            function a(){var d=document.createElement('style');d.id='__cbcos';d.textContent=css;(document.head||document.documentElement).appendChild(d);}
            if(document.documentElement)a();else document.addEventListener('readystatechange',a);})()
        """.trimIndent()

        /** 用 Readability.js 提取正文；失败返回 'none'，由调用方退回启发式提取 */
        val READER_LIB_JS = """
            (function(){
              if(document.getElementById('__cbread')){location.reload();return 'ok';}
              if(typeof Readability==='undefined')return 'none';
              var art;
              try{art=new Readability(document.cloneNode(true)).parse();}catch(e){return 'none';}
              if(!art||!art.content||(art.textContent||'').length<200)return 'none';
              var box=document.createElement('div');box.id='__cbread';
              box.setAttribute('style','max-width:760px;margin:0 auto;padding:22px 18px 60px;font-size:18px;line-height:1.85;color:#222;font-family:serif;word-break:break-word');
              var h=document.createElement('h1');
              h.setAttribute('style','font-size:22px;line-height:1.5;margin:0 0 18px');
              h.textContent=art.title||document.title||'';
              var body=document.createElement('div');body.innerHTML=art.content;
              body.querySelectorAll('script,style,iframe,form,button,noscript').forEach(function(n){n.remove();});
              body.querySelectorAll('*').forEach(function(n){
                for(var k=n.attributes.length-1;k>=0;k--){
                  if(n.attributes[k].name.indexOf('on')===0)n.removeAttribute(n.attributes[k].name);
                }
              });
              box.appendChild(h);box.appendChild(body);
              var st=document.createElement('style');
              st.textContent='body{background:#fff !important;margin:0}img{max-width:100%;height:auto}';
              document.head.appendChild(st);
              document.body.innerHTML='';document.body.appendChild(box);
              document.body.style.background='#fff';window.scrollTo(0,0);
              return 'ok';
            })()
        """.trimIndent()

        /** 交给 WebView 自己处理的协议 */
        val WEB_SCHEMES = setOf(
            "http", "https", "about", "file", "data", "blob", "javascript", "content", "ws", "wss"
        )

        /** 这些协议系统自带应用处理，无需弹确认 */
        val DIRECT_SCHEMES = setOf("tel", "mailto", "sms", "smsto", "geo")

        /** 网页（含主页桥）不允许让浏览器去加载的协议 */
        val PAGE_BLOCKED_PREFIXES =
            listOf("file:", "javascript:", "content:", "about:", "data:", "intent:")

        /** 从分享 / 选中文字里抠网址：遇到中日韩文字或常见中文标点就截断 */
        /** 网页内 blob: 保存的体积上限（经 base64 过桥，太大会撑爆内存） */
        const val BLOB_MAX = 25L * 1024 * 1024

        val URL_REGEX = Regex("https?://[^\\s\\u3000\\u4e00-\\u9fa5，。！？）)”\"'<>]+")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        container = findViewById(R.id.webContainer)
        urlBar = findViewById(R.id.urlBar)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        progress = findViewById(R.id.progress)
        tabCount = findViewById(R.id.tabCount)
        pullHint = findViewById(R.id.pullHint)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        starBtn = findViewById(R.id.btnStar)

        // 地址栏星标：单击快速收藏 / 取消，长按弹出完整对话框（可同时放主页）
        starBtn.setOnClickListener { toggleStarFromBar() }
        starBtn.setOnLongClickListener {
            addBookmark()
            true
        }

        urlBar.setOnEditorActionListener { _, id, e ->
            if (id == EditorInfo.IME_ACTION_GO ||
                (e != null && e.keyCode == KeyEvent.KEYCODE_ENTER && e.action == KeyEvent.ACTION_DOWN)
            ) {
                open(urlBar.text.toString()); hideKeyboard(); true
            } else false
        }
        findViewById<View>(R.id.btnBack).setOnClickListener { goBack() }
        findViewById<View>(R.id.btnForward).setOnClickListener { if (web.canGoForward()) web.goForward() }
        findViewById<View>(R.id.btnHome).setOnClickListener { web.loadUrl(home) }
        findViewById<View>(R.id.btnLogo).setOnClickListener { web.loadUrl(home) }
        findViewById<View>(R.id.btnReload).setOnClickListener { reloadTab(web) }
        findViewById<View>(R.id.btnTabs).setOnClickListener { showTabsGrid() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showToolSheet() }

        adblockOn = prefs.getBoolean("adblock", true)
        Thread {
            AdBlocker.preload(applicationContext)
            Store.get(applicationContext).migrateLegacy(prefs)
            // 用户启用过规则订阅的，每周自动更新一次
            if (AdBlocker.shouldAutoUpdate(applicationContext)) {
                AdBlocker.updateSubscription(applicationContext, null) {}
            }
        }.start()

        // 上次异常退出可能残留无痕数据，此时还没有任何 WebView，可以安全删除
        deleteIncognitoProfile()
        setupSuggestions()

        applyChrome()

        container.listener = object : GestureFrameLayout.Listener {
            override fun onSwipeBack() = goBack()

            override fun onSwipeForward() {
                if (web.canGoForward()) web.goForward()
            }

            override fun onPullRefresh() {
                pulling = true
                pullHint.animate().alpha(0.4f).setDuration(120).start()
                reloadTab(web)
                pullHint.postDelayed({ if (pulling) hidePullHint() }, 2500)
            }

            override fun onPullProgress(fraction: Float) {
                if (fraction <= 0f) {
                    pullHint.visibility = View.GONE
                    return
                }
                pulling = false
                pullHint.visibility = View.VISIBLE
                pullHint.alpha = fraction
                pullHint.rotation = fraction * 180f
                pullHint.translationY = fraction * 12f
            }

            override fun onGestureCancelled() = hidePullHint()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideCustomView()
                    web.canGoBack() -> web.goBack()
                    tabs.size > 1 -> closeTab(web)
                    else -> finish()
                }
            }
        })

        // 先恢复上次的标签，再追加外部传入的链接，避免外部打开时把旧标签覆盖掉。
        // savedInstanceState != null 说明是旋转/重建，intent 里的链接早处理过了。
        val restored = restoreTabs()
        // 从「最近任务」恢复时系统会把当初的 intent 原样再给一次，不能当成新链接再开一遍
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val fromIntent =
            if (savedInstanceState == null && !fromHistory) urlFromIntent(intent) else null
        when {
            fromIntent != null -> addTab(fromIntent)
            !restored -> addTab(home)
        }
    }

    /** 已在运行时又被别的 App 用「默认浏览器」拉起：新开标签即可 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        urlFromIntent(intent)?.let { addTab(it) }
    }

    /** 跟随系统的夜间模式：系统深浅切换时实时重配色（manifest 已声明处理 uiMode） */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::web.isInitialized) return
        applyChrome()
        tabs.forEach { w ->
            applyNight(w, nightOn())
            if (!algoDarkSupported && nightOn()) w.evaluateJavascript(DARK_ON_JS, null)
        }
    }

    private fun isWebUrl(u: String): Boolean =
        u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)

    // ───────────── 标签页持久化 ─────────────

    private fun stateFile(i: Int) = File(filesDir, "tab_$i.state")

    private fun marshal(b: Bundle): ByteArray? = try {
        val p = Parcel.obtain()
        try {
            p.writeBundle(b)
            p.marshall()
        } finally {
            p.recycle()
        }
    } catch (_: Exception) {
        null
    }

    private fun unmarshal(bytes: ByteArray): Bundle? = try {
        val p = Parcel.obtain()
        try {
            p.unmarshall(bytes, 0, bytes.size)
            p.setDataPosition(0)
            p.readBundle(MainActivity::class.java.classLoader)
        } finally {
            p.recycle()
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 保存标签：地址列表放 prefs，每个标签的完整页面状态（回退栈 / 表单 / 滚动位置）放 filesDir。
     * 无痕标签一律不保存。
     */
    private fun saveTabs() {
        val persist = tabs.filter { !st(it).incognito }
        if (persist.isEmpty()) {
            // 只剩无痕标签：把旧记录清掉，否则下次启动会「复活」已经关掉的标签
            prefs.edit().remove("tabs").remove("tabs_current").apply()
            var k = 0
            while (stateFile(k).exists()) {
                stateFile(k).delete()
                k++
            }
            return
        }
        // 带着原下标过滤，保证「当前标签」的序号在过滤后依然对得上
        val cur = persist.indexOf(web)
        val kept = persist.mapIndexedNotNull { i, t ->
            urlOf(t)?.takeIf { it.isNotBlank() && it != "about:blank" }?.let { Triple(i, it, t) }
        }
        if (kept.isEmpty()) return
        prefs.edit()
            .putString("tabs", kept.joinToString("\n") { it.second })
            .putInt("tabs_current", kept.indexOfFirst { it.first == cur }.coerceAtLeast(0))
            .apply()

        kept.forEachIndexed { n, item ->
            val t = item.third
            val s = st(t)
            val bundle: Bundle? = when {
                s.pendingUrl != null -> s.pendingState
                s.onErrorPage -> null
                else -> Bundle().takeIf { t.saveState(it) != null }
            }
            val bytes = bundle?.let { marshal(it) }
            try {
                if (bytes != null) stateFile(n).writeBytes(bytes) else stateFile(n).delete()
            } catch (_: Exception) {
            }
        }
        // 清掉多余的旧状态文件
        var n = kept.size
        while (stateFile(n).exists()) {
            stateFile(n).delete()
            n++
        }
    }

    private fun restoreTabs(): Boolean {
        val raw = prefs.getString("tabs", "") ?: ""
        val urls = raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (urls.isEmpty()) return false
        // 启动优化：只加载上次停留的那个标签，其余先挂起，切过去再加载。
        urls.forEachIndexed { i, u ->
            val w = addTab(u, lazy = true)
            val f = stateFile(i)
            if (f.exists()) {
                try {
                    st(w).pendingState = unmarshal(f.readBytes())
                } catch (_: Exception) {
                }
            }
        }
        val cur = prefs.getInt("tabs_current", 0)
        switchTo(tabs[if (cur in tabs.indices) cur else tabs.lastIndex])
        return true
    }

    private fun isMusicActive(): Boolean = try {
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive
    } catch (_: Exception) {
        false
    }

    override fun onStart() {
        super.onStart()
        if (::web.isInitialized) web.resumeTimers()
        if (!netCallbackRegistered) {
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .registerDefaultNetworkCallback(netCallback)
                netCallbackRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (netCallbackRegistered) {
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(netCallback)
            } catch (_: Exception) {
            }
            netCallbackRegistered = false
        }
        // 序列化 + 写盘挪到后台线程：多标签时主线程一次性 marshal 全部状态会卡顿
        tabSavePool.execute {
            if (!activityDestroyed) runCatching { saveTabs() }
        }
        // 退到后台：暂停所有页面的 JS 定时器省电；正在放音乐 / 视频时不动，避免打断播放
        if (::web.isInitialized && !isMusicActive()) web.pauseTimers()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val low = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (low && !isMusicActive()) {
            tabs.filter { it !== web }.forEach { discardTab(it) }
        }
    }

    override fun onDestroy() {
        activityDestroyed = true
        tabSavePool.shutdown()
        tabs.forEach { it.destroy() }
        tabs.clear()
        deleteIncognitoProfile()
        super.onDestroy()
    }

    // ───────────── 无痕 / 渲染进程 / 标签回收 ─────────────

    private fun deleteIncognitoProfile() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        try {
            ProfileStore.getInstance().deleteProfile(INCOGNITO_PROFILE)
        } catch (_: Exception) {
            // 仍在使用中（或不存在）：忽略，下次启动再清
        }
    }

    private fun cleanupIncognitoLater() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (tabs.none { st(it).incognito }) deleteIncognitoProfile()
        }, 600)
    }

    private fun newIncognitoTab() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            toast("当前系统 WebView 版本过低，不支持无痕模式（请更新 Android System WebView）")
            return
        }
        addTab(home, incognito = true)
        toast("无痕标签：不记历史，关闭所有无痕标签后数据自动清除")
    }

    private fun cookieMgr(w: WebView): CookieManager =
        if (st(w).incognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                WebViewCompat.getProfile(w).cookieManager
            } catch (_: Exception) {
                CookieManager.getInstance()
            }
        } else CookieManager.getInstance()

    /**
     * 用一个全新的 WebView 顶替旧的（渲染进程崩溃 / 内存回收共用）。
     * 新标签处于「待加载」状态，切到它时才真正请求；有 state 时会还原回退栈和滚动位置。
     */
    private fun replaceWebView(w: WebView, url: String, state: Bundle?): WebView? {
        val i = tabs.indexOf(w)
        if (i < 0) return null
        val old = st(w)
        val nw = createWebView(old.incognito)
        tabs[i] = nw
        container.removeView(w)
        try {
            w.destroy()
        } catch (_: Exception) {
        }
        container.addView(nw)
        pullHint.bringToFront()
        val ns = st(nw)
        ns.pendingUrl = url
        ns.pendingState = state
        ns.lastUsed = old.lastUsed
        nw.visibility = View.GONE
        return nw
    }

    /** 渲染进程崩溃 / 被系统杀掉：不让整个 App 跟着死，换一个新的 WebView 继续 */
    private fun handleRenderGone(w: WebView, crashed: Boolean) {
        if (!tabs.contains(w)) return
        val s = st(w)
        val url = (if (s.onErrorPage) s.failedUrl else null) ?: w.url ?: s.pendingUrl ?: home
        val wasCurrent = w === web
        val nw = replaceWebView(w, url, null) ?: return
        if (wasCurrent) {
            switchTo(nw)
            toast(if (crashed) "页面崩溃了，已重新加载" else "内存不足，页面被系统回收，已重新加载")
        }
    }

    /** 把后台标签回收成「待加载」：释放整个 WebView，保留回退栈等状态，切回来时还原 */
    private fun discardTab(w: WebView) {
        val s = st(w)
        if (w === web || s.pendingUrl != null || w.progress in 1..99) return
        val url = (if (s.onErrorPage) s.failedUrl else w.url) ?: return
        if (url == "about:blank") return
        val b = Bundle()
        val ok = !s.onErrorPage && w.saveState(b) != null
        replaceWebView(w, url, if (ok) b else null)
    }

    /** 已加载的标签太多时，回收最久没用过的 */
    private fun trimTabs() {
        if (isMusicActive()) return
        val loaded = tabs.filter { st(it).pendingUrl == null }
        if (loaded.size <= MAX_LOADED_TABS) return
        loaded.filter { it !== web }
            .sortedBy { st(it).lastUsed }
            .take(loaded.size - MAX_LOADED_TABS)
            .forEach { discardTab(it) }
    }

    // ───────────── 手势辅助 ─────────────

    private fun goBack() {
        if (web.canGoBack()) web.goBack()
    }

    private fun syncGestureState() {
        container.canSwipeBack = web.canGoBack()
        container.canSwipeForward = web.canGoForward()
    }

    private fun hidePullHint() {
        pulling = false
        pullHint.animate().alpha(0f).setDuration(120).withEndAction {
            pullHint.visibility = View.GONE
            pullHint.alpha = 1f
            pullHint.rotation = 0f
            pullHint.translationY = 0f
        }.start()
    }

    // ───────────── 全屏视频 ─────────────

    private fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) {
            callback.onCustomViewHidden()
            return
        }
        customView = view
        customCallback = callback

        fullscreenContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        fullscreenContainer.visibility = View.VISIBLE
        topBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
        progress.visibility = View.GONE

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun hideCustomView() {
        val v = customView ?: return
        fullscreenContainer.removeView(v)
        fullscreenContainer.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateChrome(web.url)
        bottomBar.visibility = View.VISIBLE
    }

    // ───────────── 外部协议 / 权限 ─────────────

    /**
     * 处理 tel: / mailto: / intent:// / weixin:// 之类 WebView 自己打不开的链接。
     * 返回 true 表示已处理（WebView 不再加载），false 表示交还给 WebView。
     */
    private fun handleExternalUrl(v: WebView, req: WebResourceRequest): Boolean {
        val uri = req.url
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme in WEB_SCHEMES) return false
        if (scheme == "cloudbrowser") return handleInternalLink(v, req)

        // 没有用户手势、也不是点击后的重定向链：多半是网页自动拉起 App，直接拦掉
        if (!req.hasGesture() && !req.isRedirect) return true
        // 后台标签不弹窗
        if (v !== web) return true

        if (scheme == "intent") {
            val intent = try {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } catch (_: Exception) {
                return true
            }
            val fallback = intent.getStringExtra("browser_fallback_url")
            // 清掉可能被滥用的字段，只允许拉起声明了 BROWSABLE 的 Activity
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.component = null
            intent.selector = null
            confirmLaunch(intent, fallback, v)
            return true
        }

        if (scheme in DIRECT_SCHEMES) {
            launchExternal(Intent(Intent.ACTION_VIEW, uri), null, v)
        } else {
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            confirmLaunch(intent, null, v)
        }
        return true
    }

    private fun confirmLaunch(intent: Intent, fallback: String?, v: WebView) {
        if (externalDialogShowing) return
        externalDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("打开其他应用？")
            .setMessage("网页想跳转到其他应用（${intent.scheme ?: "未知"}）")
            .setPositiveButton("打开") { _, _ -> launchExternal(intent, fallback, v) }
            .setNegativeButton("取消", null)
            .setOnDismissListener { externalDialogShowing = false }
            .show()
    }

    private fun launchExternal(intent: Intent, fallback: String?, v: WebView) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            if (!fallback.isNullOrBlank() && isWebUrl(fallback)) v.loadUrl(fallback)
            else toast("没有安装对应的应用")
        } catch (_: Exception) {
            toast("无法打开")
        }
    }

    /** 先确认系统运行时权限，再回调结果；requireAll=false 时只要授予任意一项即可（定位用） */
    private fun ensurePermissions(perms: Array<String>, requireAll: Boolean, cb: (Boolean) -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        val needed = if (requireAll) missing else if (missing.size < perms.size) emptyList() else missing
        if (needed.isEmpty()) {
            cb(true)
            return
        }
        permCallback?.invoke(false)
        permCallback = cb
        permNeedAll = requireAll
        permLauncher.launch(missing.toTypedArray())
    }

    // ───────────── 错误页 ─────────────

    private fun isOffline(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        false
    }

    private fun describeError(code: Int, desc: String, offline: Boolean): Pair<String, String> {
        if (offline) return "没有网络连接" to "请检查 Wi-Fi 或移动数据是否打开，然后重试。"
        return when (code) {
            WebViewClient.ERROR_HOST_LOOKUP ->
                "找不到服务器" to "网址可能输错了，或者当前网络无法解析这个域名。"
            WebViewClient.ERROR_CONNECT ->
                "无法连接到服务器" to "服务器可能暂时不可用，或者被当前网络拦截。"
            WebViewClient.ERROR_TIMEOUT ->
                "连接超时" to "网络较慢或服务器没有响应，稍后再试。"
            WebViewClient.ERROR_IO ->
                "网络传输中断" to "连接在传输过程中断开了，请重试。"
            WebViewClient.ERROR_REDIRECT_LOOP ->
                "重定向次数过多" to "这个网站的跳转陷入了循环，清除它的 Cookie 后再试可能有效。"
            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE ->
                "安全连接失败" to "无法与这个网站建立加密连接，请检查手机日期和时间是否正确。"
            WebViewClient.ERROR_BAD_URL ->
                "网址无效" to "请检查网址是否输入正确。"
            WebViewClient.ERROR_TOO_MANY_REQUESTS ->
                "请求过于频繁" to "请稍等一会儿再试。"
            else ->
                "无法打开网页" to "错误信息：$desc"
        }
    }

    private fun sslMessage(e: SslError): String = when (e.primaryError) {
        SslError.SSL_EXPIRED -> "该网站的安全证书已过期"
        SslError.SSL_NOTYETVALID -> "该网站的安全证书尚未生效（也可能是手机日期不对）"
        SslError.SSL_IDMISMATCH -> "安全证书与网站域名不匹配"
        SslError.SSL_UNTRUSTED -> "安全证书不是由受信任的机构签发的"
        SslError.SSL_DATE_INVALID -> "安全证书的日期无效（请检查手机日期）"
        else -> "安全证书无效"
    }

    private fun showErrorPage(
        w: WebView, url: String, title: String, hint: String, ssl: Boolean = false
    ) {
        val s = st(w)
        if (w === web) setLockIcon(if (ssl) R.drawable.ic_lock_warn else 0)
        s.errorLoading = true
        s.failedUrl = url
        s.sslProceedUrl = if (ssl) url else null
        val html = buildErrorHtml(url, title, hint, ssl)
        w.post {
            if (tabs.contains(w)) w.loadDataWithBaseURL(url, html, "text/html", "utf-8", url)
        }
    }

    private fun buildErrorHtml(url: String, title: String, hint: String, ssl: Boolean): String {
        val night = nightOn()
        val bg = if (night) "#0e1621" else "#eaf6ff"
        val fg = if (night) "#e6edf3" else "#1f4e79"
        val acc = if (night) "#5aa7e8" else "#2f7fd0"
        val icon = if (ssl) "⚠️" else "☁️"
        val u = android.text.TextUtils.htmlEncode(url)
        val t = android.text.TextUtils.htmlEncode(title)
        val h = android.text.TextUtils.htmlEncode(hint)
        val proceed = if (ssl)
            """<a class="btn alt" href="cloudbrowser://ssl-proceed">仍然继续（不安全）</a>"""
        else ""
        return """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>$t</title>
<style>
html,body{margin:0;min-height:100%;background:$bg;color:$fg;font-family:sans-serif}
body{display:flex;align-items:center;justify-content:center;min-height:100vh}
.box{max-width:420px;padding:28px 24px;text-align:center}
.ico{font-size:56px}
h1{font-size:20px;margin:14px 0 8px}
p{font-size:14px;line-height:1.7;opacity:.8;margin:6px 0}
.url{word-break:break-all;font-size:12px;opacity:.5;margin-top:16px}
.btn{display:inline-block;margin:20px 6px 0;padding:11px 26px;border-radius:24px;
  background:$acc;color:#fff;text-decoration:none;font-size:15px;border:1px solid $acc}
.btn.alt{background:transparent;color:$acc}
</style></head><body><div class="box">
<div class="ico">$icon</div>
<h1>$t</h1>
<p>$h</p>
<div class="url">$u</div>
<a class="btn" href="$u">重新加载</a>
<a class="btn alt" href="cloudbrowser://home">主页</a>
$proceed
</div></body></html>"""
    }

    /** 错误页里的 cloudbrowser:// 链接。只在当前标签确实停在错误页时才生效，且必须是用户点击。 */
    private fun handleInternalLink(v: WebView, req: WebResourceRequest): Boolean {
        if (!req.hasGesture()) return true
        val s = st(v)
        if (!s.onErrorPage) return true
        when (req.url.host) {
            "home" -> v.loadUrl(home)
            "ssl-proceed" -> {
                val target = s.sslProceedUrl ?: return true
                Uri.parse(target).host?.let { sslAllowedHosts.add(it) }
                s.sslProceedUrl = null
                v.loadUrl(target)
            }
        }
        return true
    }

    /** 刷新：停在错误页时要重新请求出错的网址，而不是把错误页再渲染一遍 */
    private fun reloadTab(w: WebView) {
        val s = st(w)
        if (s.pendingUrl != null) return
        val failed = s.failedUrl
        if (s.onErrorPage && failed != null) w.loadUrl(failed) else w.reload()
    }

    private fun applyThirdPartyCookies(w: WebView) {
        try {
            cookieMgr(w)
                .setAcceptThirdPartyCookies(w, prefs.getBoolean("tp_cookies", true))
        } catch (_: Exception) {
        }
    }

    // ───────────── 外部入口（分享 / 搜索 / 选中文字 / 本地网页） ─────────────

    /** 一段文字 → 网址：优先抠出文字里的链接，其次像域名就补 https，否则当搜索词 */
    private fun textToUrl(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        URL_REGEX.find(t)?.value?.let { return it }
        return fixHostLike(t) ?: searchUrl(t)
    }

    private fun isHtmlType(type: String?): Boolean =
        type != null && (type.startsWith("text/html") || type == "application/xhtml+xml")

    /** 从各种外部 intent 里取出要打开的地址；拿不到返回 null */
    private fun urlFromIntent(i: Intent?): String? {
        i ?: return null
        return when (i.action) {
            Intent.ACTION_VIEW -> {
                val d = i.data ?: return null
                val str = d.toString()
                when {
                    isWebUrl(str) -> str
                    // 文件管理器打开本地 html：只接受带 html 类型的 content://
                    d.scheme == "content" && isHtmlType(i.type) -> str
                    else -> null
                }
            }
            Intent.ACTION_SEND ->
                i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let { textToUrl(it) }
            Intent.ACTION_WEB_SEARCH ->
                i.getStringExtra(android.app.SearchManager.QUERY)?.let { textToUrl(it) }
            Intent.ACTION_PROCESS_TEXT ->
                i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.let { textToUrl(it) }
            else -> null
        }
    }

    // ───────────── 定位授权记忆 ─────────────

    private val geoPerms = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private fun geoSet(key: String): MutableSet<String> =
        (prefs.getString(key, "") ?: "").split("\n").filter { it.isNotBlank() }.toMutableSet()

    private fun geoAdd(key: String, origin: String) {
        val set = geoSet(key)
        set.add(origin)
        prefs.edit().putString(key, set.joinToString("\n")).apply()
    }

    private fun geoAnswer(origin: String, allow: Boolean) {
        val list = geoPending.remove(origin) ?: return
        // retain 一律传 false：记忆全部由我们自己的名单管理，「清除」才能真正清干净
        list.forEach { it.invoke(origin, allow, false) }
    }

    private fun geoGrant(origin: String) {
        ensurePermissions(geoPerms, false) { ok -> geoAnswer(origin, ok) }
    }

    private fun handleGeoPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        // 以前选过「拒绝」：不再打扰
        if (origin in geoSet("geo_deny")) {
            callback.invoke(origin, false, false)
            return
        }
        // 以前选过「始终允许」或本次运行已允许：静默放行（系统权限已授予时没有任何弹窗）
        if (origin in geoSet("geo_allow") || origin in geoSession) {
            ensurePermissions(geoPerms, false) { ok -> callback.invoke(origin, ok, false) }
            return
        }
        // 同一站点已经有弹窗在问了：排队，等同一个答案
        val waiting = geoPending[origin]
        if (waiting != null) {
            waiting.add(callback)
            return
        }
        geoPending[origin] = mutableListOf(callback)
        AlertDialog.Builder(this)
            .setTitle("位置权限")
            .setMessage("$origin 想获取你的位置")
            .setPositiveButton("始终允许") { _, _ ->
                geoAdd("geo_allow", origin)
                geoGrant(origin)
            }
            .setNeutralButton("本次运行允许") { _, _ ->
                geoSession.add(origin)
                geoGrant(origin)
            }
            .setNegativeButton("拒绝") { _, _ ->
                geoAdd("geo_deny", origin)
                geoAnswer(origin, false)
            }
            // 点空白处 / 返回键：只回答这一次，不记住
            .setOnCancelListener { geoAnswer(origin, false) }
            .show()
    }

    private fun geoMemoryCount(): Int =
        geoSet("geo_allow").size + geoSet("geo_deny").size +
            geoSet("perm_allow").size + geoSet("perm_deny").size

    private fun clearGeoMemory() {
        prefs.edit().remove("geo_allow").remove("geo_deny")
            .remove("perm_allow").remove("perm_deny").apply()
        geoSession.clear()
        permSession.clear()
        GeolocationPermissions.getInstance().clearAll()
        toast("已清除站点的权限记录")
    }

    // ───────────── 设置 / 默认浏览器 ─────────────

    private fun isDefaultBrowser(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_BROWSER)) {
                return rm.isRoleHeld(RoleManager.ROLE_BROWSER)
            }
        }
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("http://www.example.com"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val ri = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        return ri?.activityInfo?.packageName == packageName
    }

    private fun requestDefaultBrowser() {
        if (isDefaultBrowser()) return toast("已经是默认浏览器了")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_BROWSER)) {
                try {
                    roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER))
                    return
                } catch (_: Exception) {
                    // 个别系统不支持角色申请，退回到系统设置页
                }
            }
        }
        openDefaultAppsSettings()
    }

    private fun openDefaultAppsSettings() {
        val targets = listOf(
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in targets) {
            try {
                startActivity(i)
                toast("请在「默认浏览器应用」里选择 Cloud 浏览器")
                return
            } catch (_: Exception) {
            }
        }
        toast("无法打开系统设置")
    }

    private fun showSettings() {
        val tp = prefs.getBoolean("tp_cookies", true)
        val subCount = AdBlocker.subscriptionCount(this)
        val subTime = AdBlocker.lastUpdate(this)
        val subText = if (subTime == 0L) "未启用 · 点击下载并启用（anti-AD，几 MB）"
        else "已启用 $subCount 条 · 更新于 " +
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(subTime)) + " · 点击立即更新"
        val rows = listOf(
            "设为默认浏览器" to
                (if (isDefaultBrowser()) "当前已是默认浏览器 ✓" else "当前不是默认，点击设置"),
            "夜间模式" to nightModeState() + " · 点击在 关闭 / 跟随系统 / 常开 之间切换",
            "系统默认应用设置" to "手动到系统里选择默认浏览器",
            "第三方 Cookie" to
                (if (tp) "已允许（部分网站登录需要）· 点击关闭" else "已禁止（更私密，可能影响登录）· 点击开启"),
            "清除浏览数据" to "缓存 / Cookie / 网站存储 / 历史记录，可选择",
            "网站权限" to
                (if (geoMemoryCount() > 0) "已记住 ${geoMemoryCount()} 项位置 / 摄像头 / 麦克风选择 · 点击清除"
                else "还没有记住任何站点"),
            "广告规则订阅" to subText,
            "导出书签" to "保存为 HTML 文件（Chrome / Firefox 通用格式）",
            "导入书签" to "从浏览器导出的书签 HTML 文件导入"
        )
        val adapter = object : ArrayAdapter<Pair<String, String>>(
            this, android.R.layout.simple_list_item_2, android.R.id.text1, rows
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                v.findViewById<TextView>(android.R.id.text1).text = rows[position].first
                v.findViewById<TextView>(android.R.id.text2).text = rows[position].second
                return v
            }
        }
        AlertDialog.Builder(this)
            .setTitle("设置")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> requestDefaultBrowser()
                    1 -> cycleNightMode()
                    2 -> openDefaultAppsSettings()
                    3 -> {
                        prefs.edit().putBoolean("tp_cookies", !tp).apply()
                        tabs.forEach { applyThirdPartyCookies(it) }
                        toast(if (tp) "已禁止第三方 Cookie，刷新页面后生效" else "已允许第三方 Cookie")
                        showSettings()
                    }
                    4 -> showClearDataDialog()
                    5 -> if (geoMemoryCount() > 0) {
                        AlertDialog.Builder(this)
                            .setMessage("清除所有站点的权限记录？之后这些网站再请求位置 / 摄像头 / 麦克风会重新询问。")
                            .setPositiveButton("清除") { _, _ -> clearGeoMemory() }
                            .setNegativeButton("取消", null)
                            .show()
                    } else {
                        toast("没有需要清除的记录")
                    }
                    6 -> {
                        toast("正在下载规则…")
                        AdBlocker.updateSubscription(this, null) { r ->
                            runOnUiThread {
                                r.onSuccess { toast("已更新，共 $it 条规则，刷新页面后生效") }
                                    .onFailure { toast("更新失败，请检查网络后重试") }
                            }
                        }
                    }
                    7 -> exportLauncher.launch("cloud-bookmarks.html")
                    8 -> importLauncher.launch(arrayOf("text/html", "*/*"))
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ───────────── 标签页 ─────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(incognito: Boolean = false): WebView {
        val w = WebView(this)
        // setProfile 必须在对 WebView 做任何其他操作之前调用
        var isIncognito = false
        if (incognito) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE)
                WebViewCompat.setProfile(w, INCOGNITO_PROFILE)
                isIncognito = true
            } catch (_: Exception) {
                // 不支持就退回普通标签，但不能假装它是无痕的
            }
        }
        val state = TabState().also { it.incognito = isIncognito }
        w.tag = state
        w.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            blockNetworkImage = prefs.getBoolean("noimage", false)
        }
        applyNight(w, nightOn())
        applyUA(w)
        applyThirdPartyCookies(w)
        applyDocStartScripts(w)

        // 只有「当前停在本地主页」的标签才能用这个桥。
        // 其他网页 / 广告 iframe 即使拿到了 window.Android，调用也会被丢掉。
        // 标志位在 onPageStarted 里随导航更新；真正执行动作前还会在 UI 线程再核对一次 w.url。
        val onHome = java.util.concurrent.atomic.AtomicBoolean(false)
        w.addJavascriptInterface(blobBridge, "CloudBlob")

        w.addJavascriptInterface(object {
            @JavascriptInterface
            fun search(q: String) {
                if (!onHome.get()) return
                runOnUiThread { if (w.url == home) open(q, fromPage = true, target = w) }
            }

            @JavascriptInterface
            fun openUrl(url: String) {
                if (!onHome.get() || !isWebUrl(url)) return
                runOnUiThread { if (w.url == home) w.loadUrl(url) }
            }

            @JavascriptInterface
            fun getShortcuts(): String = if (onHome.get()) shortcutsJson() else "[]"

            @JavascriptInterface
            fun removeShortcut(url: String) {
                if (!onHome.get()) return
                runOnUiThread { if (w.url == home) confirmRemoveShortcut(url) }
            }
        }, "Android")

        w.webViewClient = object : WebViewClient() {

            override fun shouldInterceptRequest(
                v: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (request.isForMainFrame) {
                    // 含服务器重定向：随时跟踪当前页面所属站点，供「站点放行」判断
                    state.loadingHost = request.url.host
                } else if (adblockOn) {
                    if (AdBlocker.isBlocked(this@MainActivity, request.url.host) &&
                        !AdBlocker.isSiteAllowed(this@MainActivity, state.loadingHost)
                    ) {
                        return WebResourceResponse(
                            "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                        )
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(
                v: WebView,
                request: WebResourceRequest
            ): Boolean = handleExternalUrl(v, request)

            override fun onPageStarted(v: WebView, url: String, f: Bitmap?) {
                onHome.set(url == home)
                state.loaded = false
                if (state.errorLoading) {
                    // 这是我们自己加载的错误页，地址栏保持显示出错的网址即可
                    state.errorLoading = false
                    state.onErrorPage = true
                    return
                }
                state.onErrorPage = false
                state.offlineError = false
                state.loadingHost = try { Uri.parse(url).host } catch (_: Exception) { null }
                state.sslHost = null
                state.sslMsg = null
                if (v === web) {
                    progress.visibility = View.VISIBLE
                    urlBar.setText(if (url == home) "" else url)
                    updateChrome(url)
                    syncGestureState()
                }
            }

            override fun onPageFinished(v: WebView, url: String) {
                onHome.set(url == home)
                if (v === web) {
                    progress.visibility = View.GONE
                    hidePullHint()
                    syncGestureState()
                }
                // 错误页（以及刚失败、即将换成错误页的那一次加载）不记历史、不跑脚本、不反色
                if (state.onErrorPage || state.errorLoading) return
                state.loaded = true
                if (v === web) updateStarIcon()
                if (nightOn() && !algoDarkSupported) v.evaluateJavascript(DARK_ON_JS, null)
                if (url != home) {
                    val us = parseUserScript()
                    // 支持 document-start 的系统上，@run-at document-start 的脚本已在页面创建时注入
                    if (us != null && !(us.atStart && docStartSupported)) {
                        v.evaluateJavascript(wrapUserScript(us), null)
                    }
                    recordHistory(v, v.title ?: url, url)
                }
            }

            /**
             * 页内路由（pushState / hash）不会触发 onPageStarted / onPageFinished，
             * 单页应用里地址栏和历史都靠这个回调才跟得上。
             */
            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) {
                if (!state.loaded || state.onErrorPage || state.errorLoading) return
                if (url == home || url == state.lastRecorded) return
                recordHistory(v, v.title ?: url, url)
                if (v === web && !urlBar.hasFocus()) {
                    urlBar.setText(url)
                    updateChrome(url)
                    updateStarIcon()
                    syncGestureState()
                }
            }

            /** P0：渲染进程崩溃 / 被杀时如果不处理，整个 App 会跟着崩 */
            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                handleRenderGone(v, detail.didCrash())
                return true
            }

            /** P0：路由器 / 内网设备 / 带 Basic 认证的站点需要登录框 */
            override fun onReceivedHttpAuthRequest(
                v: WebView, handler: HttpAuthHandler, host: String, realm: String
            ) {
                if (v !== web || isFinishing || authDialogShowing) {
                    handler.cancel()
                    return
                }
                showHttpAuthDialog(handler, host, realm)
            }

            override fun onReceivedError(
                v: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                val scheme = request.url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") return
                val desc = error.description?.toString() ?: ""
                // 被我们主动中止的加载（外部协议、下载）不算错误
                if (error.errorCode == WebViewClient.ERROR_UNSUPPORTED_SCHEME ||
                    desc.contains("ERR_ABORTED")
                ) return

                val failing = request.url.toString()
                val host = request.url.host
                val sslMsg = state.sslMsg
                if (sslMsg != null && host != null && host == state.sslHost) {
                    state.sslMsg = null
                    state.sslHost = null
                    showErrorPage(v, failing, "连接不安全", "$sslMsg，已阻止访问以保护你的信息。", ssl = true)
                } else {
                    val off = isOffline()
                    state.offlineError = off
                    val (t, h) = describeError(error.errorCode, desc, off)
                    showErrorPage(v, failing, t, h)
                }
            }

            override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                val host = try { Uri.parse(error.url).host } catch (_: Exception) { null }
                if (host != null && host in sslAllowedHosts) {
                    handler.proceed()
                    return
                }
                handler.cancel()
                state.sslHost = host
                state.sslMsg = sslMessage(error)

                // 正常情况下取消后会走 onReceivedError；个别系统不回调，这里延迟兜底一次。
                // 只有证书错误属于当前主页面的主机时才会显示整页错误，子资源的证书问题只静默取消。
                val failing = error.url
                v.postDelayed({
                    val msg = state.sslMsg
                    if (msg != null && state.sslHost == state.loadingHost &&
                        !state.onErrorPage && !state.errorLoading && tabs.contains(v)
                    ) {
                        state.sslMsg = null
                        state.sslHost = null
                        showErrorPage(v, failing, "连接不安全", "$msg，已阻止访问以保护你的信息。", ssl = true)
                    }
                }, 800)
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) {
                if (v === web) progress.progress = p
            }

            override fun onReceivedTitle(v: WebView, title: String?) {
                val s = st(v)
                if (s.incognito || s.onErrorPage || title.isNullOrBlank()) return
                val u = v.url ?: return
                if (u != home && isWebUrl(u)) Store.get(this@MainActivity).updateTitle(clean(title), u)
            }

            override fun onCreateWindow(
                view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
            ): Boolean {
                if (!isUserGesture) return false
                val nw = addTab(null, incognito = st(view).incognito)
                (resultMsg.obj as WebView.WebViewTransport).webView = nw
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (tabs.contains(window)) closeTab(window)
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                // 上一次没收尾的回调必须先取消，否则 WebView 之后再也弹不出选择器
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    fileChooserLauncher.launch(params.createIntent())
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    callback.onReceiveValue(null)
                    toast("没有可用的文件选择器")
                    true
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val perms = ArrayList<String>()
                val allowed = ArrayList<String>()
                val names = ArrayList<String>()
                request.resources.forEach { r ->
                    when (r) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                            perms.add(Manifest.permission.CAMERA); allowed.add(r); names.add("摄像头")
                        }
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                            perms.add(Manifest.permission.RECORD_AUDIO); allowed.add(r); names.add("麦克风")
                        }
                        // DRM 受保护内容（Netflix / 部分视频站）：无需系统权限，直接放行
                        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> allowed.add(r)
                    }
                }
                if (allowed.isEmpty()) {
                    request.deny()
                    return
                }
                if (perms.isEmpty()) {
                    request.grant(allowed.toTypedArray())
                    return
                }
                val host = request.origin?.host ?: ""
                val key = host + "|" + names.sorted().joinToString(",")
                if (key in geoSet("perm_deny")) {
                    request.deny()
                    return
                }
                val grant = {
                    ensurePermissions(perms.toTypedArray(), true) { ok ->
                        if (ok) request.grant(allowed.toTypedArray()) else request.deny()
                    }
                }
                if (key in geoSet("perm_allow") || key in permSession) {
                    grant()
                    return
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("权限请求")
                    .setMessage("$host 想使用你的${names.joinToString("和")}")
                    .setPositiveButton("始终允许") { _, _ ->
                        geoAdd("perm_allow", key)
                        grant()
                    }
                    .setNeutralButton("本次运行允许") { _, _ ->
                        permSession.add(key)
                        grant()
                    }
                    .setNegativeButton("拒绝") { _, _ ->
                        geoAdd("perm_deny", key)
                        request.deny()
                    }
                    .setOnCancelListener { request.deny() }
                    .show()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                handleGeoPrompt(origin, callback)
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback?) {
                if (callback != null) showCustomView(view, callback)
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }

        w.setDownloadListener { url, userAgent, disposition, mime, _ ->
            downloadFile(url, userAgent, disposition, mime, w)
        }

        w.setOnLongClickListener {
            val r = w.hitTestResult ?: return@setOnLongClickListener false
            when (r.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    val link = r.extra ?: return@setOnLongClickListener false
                    showLinkMenu(link)
                    true
                }

                // 带链接的图片：extra 是「图片地址」而不是链接，链接要另外向 WebView 要
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    val img = r.extra
                    val h = object : Handler(Looper.getMainLooper()) {
                        override fun handleMessage(msg: Message) {
                            val href = msg.data?.getString("url")
                            if (!href.isNullOrBlank()) {
                                showImageLinkMenu(href, img ?: msg.data?.getString("src"))
                            } else if (img != null) {
                                showImageMenu(img)
                            }
                        }
                    }
                    w.requestFocusNodeHref(h.obtainMessage())
                    true
                }

                WebView.HitTestResult.IMAGE_TYPE -> {
                    val img = r.extra ?: return@setOnLongClickListener false
                    showImageMenu(img)
                    true
                }

                else -> false
            }
        }

        w.viewTreeObserver.addOnScrollChangedListener { if (w === web) syncGestureState() }
        return w
    }

    private fun addTab(url: String?, lazy: Boolean = false, incognito: Boolean = false): WebView {
        val w = createWebView(incognito)
        tabs.add(w)
        container.addView(w)
        pullHint.bringToFront()
        if (lazy && url != null) {
            // 先不加载、不切换，等 switchTo 到它时再真正请求
            st(w).pendingUrl = url
            w.visibility = View.GONE
        } else {
            switchTo(w)
            if (url != null) w.loadUrl(url)
        }
        return w
    }

    private fun switchTo(w: WebView) {
        web = w
        val s = st(w)
        s.lastUsed = System.currentTimeMillis()
        tabs.forEach {
            if (it === w) {
                it.visibility = View.VISIBLE
                it.onResume()
            } else {
                it.visibility = View.GONE
                it.onPause()
            }
        }
        val pending = s.pendingUrl
        if (pending != null) {
            s.pendingUrl = null
            val ps = s.pendingState
            s.pendingState = null
            // 有保存的页面状态就整体还原（回退栈 / 表单 / 滚动位置），还原失败再按地址加载
            if (ps == null || w.restoreState(ps) == null) w.loadUrl(pending)
        }
        val u = w.url ?: pending
        urlBar.setText(if (u == null || u == home) "" else u)
        updateStarIcon()
        progress.visibility = if (w.progress in 1..99) View.VISIBLE else View.GONE
        tabCount.text = tabs.size.toString()
        applyChrome()
        updateChrome(u)
        syncGestureState()
        trimTabs()
    }

    private fun updateChrome(url: String?) {
        if (customView != null) return
        updateLockIcon(url)
        val isHome = url == null || url == home
        topBar.visibility = if (isHome) View.GONE else View.VISIBLE
        bottomBar.visibility = View.VISIBLE
    }

    private fun closeTab(w: WebView) {
        val i = tabs.indexOf(w)
        if (i < 0) return
        val wasIncognito = st(w).incognito
        tabs.removeAt(i)
        container.removeView(w)
        w.destroy()
        when {
            tabs.isEmpty() -> addTab(home)
            w === web -> switchTo(tabs[minOf(i, tabs.size - 1)])
            else -> tabCount.text = tabs.size.toString()
        }
        // 最后一个无痕标签关掉后，清除整个无痕 Profile（Cookie / 缓存 / 网站存储）
        if (wasIncognito && tabs.none { st(it).incognito }) cleanupIncognitoLater()
    }

    /** 网格视图切换标签页：点选切换，长按关闭 */
    private fun showTabsGrid() {
        val ctx = this
        val grid = GridView(ctx).apply {
            numColumns = 2
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val adapter = object : BaseAdapter() {
            override fun getCount() = tabs.size
            override fun getItem(position: Int): Any = tabs[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val current = tabs[position]
                val cell = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setBackgroundColor(
                        if (current === web) 0xFFD6ECFF.toInt() else 0xFFF4F9FF.toInt()
                    )
                    layoutParams = android.widget.AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(96)
                    )
                }

                val title = TextView(ctx).apply {
                    text = (if (st(current).incognito) "🕶 " else "") +
                        (current.title?.takeIf { it.isNotBlank() } ?: (urlOf(current) ?: "新标签页"))
                    textSize = 13f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(0xFF1F4E79.toInt())
                }

                val sub = TextView(ctx).apply {
                    text = urlOf(current) ?: ""
                    textSize = 10f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(0xFF6B93B8.toInt())
                    setPadding(0, dp(4), 0, 0)
                }

                val close = TextView(ctx).apply {
                    text = "✕"
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTextColor(0xFF2F7FD0.toInt())
                    setPadding(dp(6), 0, dp(6), 0)
                    setOnClickListener {
                        closeTab(current)
                        notifyDataSetChanged()
                    }
                }

                val head = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                head.addView(
                    title,
                    android.widget.LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                )
                head.addView(
                    close,
                    android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )

                cell.addView(head)
                cell.addView(sub)
                return cell
            }
        }

        grid.adapter = adapter
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("标签页 (${tabs.size})")
            .setView(grid)
            .setPositiveButton("新标签页") { _, _ -> addTab(home, incognito = st(web).incognito) }
            .setNegativeButton("关闭", null)
            .create()

        grid.setOnItemClickListener { _, _, position, _ ->
            switchTo(tabs[position])
            dialog.dismiss()
        }
        grid.setOnItemLongClickListener { _, _, position, _ ->
            AlertDialog.Builder(ctx)
                .setMessage("关闭这个标签页？")
                .setPositiveButton("关闭") { _, _ ->
                    closeTab(tabs[position])
                    adapter.notifyDataSetChanged()
                    if (tabs.size <= 1) dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }
        dialog.show()
    }

    // ───────────── 长按菜单 ─────────────

    private fun openInNewTab(url: String) {
        if (isWebUrl(url)) addTab(url, incognito = st(web).incognito) else toast("不支持打开这类链接")
    }

    private fun showLinkMenu(link: String) {
        val items = arrayOf("在新标签页打开", "复制链接", "下载链接", "分享链接")
        AlertDialog.Builder(this)
            .setTitle(link.take(60))
            .setItems(items) { _, i ->
                when (i) {
                    0 -> openInNewTab(link)
                    1 -> copyText(link)
                    2 -> downloadFile(link, null, null, null)
                    3 -> shareText(link)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 带链接的图片：链接和图片两套操作都给 */
    private fun showImageLinkMenu(link: String, img: String?) {
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        labels.add("在新标签页打开链接"); acts.add { openInNewTab(link) }
        labels.add("复制链接"); acts.add { copyText(link) }
        if (img != null) {
            labels.add("查看图片"); acts.add { addTab(img, incognito = st(web).incognito) }
            labels.add("下载图片"); acts.add { downloadFile(img, null, null, null) }
        }
        labels.add("分享链接"); acts.add { shareText(link) }
        AlertDialog.Builder(this)
            .setTitle(link.take(60))
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showImageMenu(img: String) {
        val items = arrayOf("查看图片", "复制图片地址", "保存图片到相册", "下载图片", "分享图片地址")
        AlertDialog.Builder(this)
            .setItems(items) { _, i ->
                when (i) {
                    0 -> addTab(img, incognito = st(web).incognito)
                    1 -> copyText(img)
                    2 -> saveImageToGallery(img)
                    3 -> downloadFile(img, null, null, null)
                    4 -> shareText(img)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 长按图片 → 存相册（Pictures/CloudBrowser，图库可见）。data: 直接解码；http(s) 带 Cookie 拉取 */
    private fun saveImageToGallery(url: String) {
        toast("正在保存图片…")
        Thread {
            val ok = runCatching {
                when {
                    url.startsWith("data:", true) -> {
                        val d = DownloadHelper.decodeDataUrl(url) ?: error("bad data url")
                        val name = "img_${System.currentTimeMillis()}.${extFor(d.first)}"
                        DownloadHelper.saveMedia(applicationContext, name, d.first, d.second, "image") != null
                    }
                    isWebUrl(url) -> {
                        val cookie = try { cookieMgr(web).getCookie(url) } catch (_: Exception) { null }
                        val bytes = DownloadHelper.fetch(url, web.settings.userAgentString, cookie)
                            ?: error("拉取失败")
                        val mime = sniffImageMime(bytes)
                        val name = "img_${System.currentTimeMillis()}.${extFor(mime)}"
                        DownloadHelper.saveMedia(applicationContext, name, mime, bytes, "image") != null
                    }
                    else -> error("不支持的链接")
                }
            }.isSuccess
            runOnUiThread { toast(if (ok) "已保存到相册" else "保存失败") }
        }.start()
    }

    private fun extFor(mime: String): String = when (mime) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpg"
    }

    /** 服务器不报 MIME 时按魔数嗅探 */
    private fun sniffImageMime(b: ByteArray): String = when {
        b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
        b.size > 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() -> "image/png"
        b.size > 5 && String(b, 0, 4, Charsets.US_ASCII) == "GIF8" -> "image/gif"
        b.size > 11 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun copyText(text: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("link", text))
        toast("已复制")
    }

    private fun shareText(text: String) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(i, "分享"))
    }

    private fun sharePage() {
        val url = web.url ?: return
        if (url == home) return toast("首页无需分享")
        shareText("${web.title ?: ""}\n$url")
    }

    // ───────────── 下载 ─────────────

    private fun downloadFile(
        url: String, ua: String?, disposition: String?, mime: String?, w: WebView = web
    ) {
        runOnUiThread {
            when {
                url.startsWith("data:", ignoreCase = true) -> saveDataUrl(url, disposition, mime)
                url.startsWith("blob:", ignoreCase = true) -> downloadBlob(w, url, disposition, mime)
                // Android 9 及以下：系统下载器写公共「下载」目录需要先拿到存储权限
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                    ContextCompat.checkSelfPermission(
                        this, Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED ->
                    ensurePermissions(
                        arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), true
                    ) { ok ->
                        if (ok) startHttpDownload(url, ua, disposition, mime, w)
                        else toast("需要存储权限才能下载文件")
                    }

                else -> startHttpDownload(url, ua, disposition, mime, w)
            }
        }
    }

    private fun startHttpDownload(
        url: String, ua: String?, disposition: String?, mime: String?, w: WebView
    ) {
        val cookie = try {
            cookieMgr(w).getCookie(url)
        } catch (_: Exception) {
            null
        }
        val id = DownloadHelper.enqueue(
            this,
            url,
            ua ?: w.settings.userAgentString,
            cookie,
            mime,
            disposition,
            w.url?.takeIf { isWebUrl(it) }
        )
        toast(if (id > 0) "已加入下载" else "下载启动失败，请检查链接")
    }

    /** data: 链接自己就带着数据，直接解码写盘 */
    private fun saveDataUrl(url: String, disposition: String?, mime: String?) {
        Thread {
            val decoded = DownloadHelper.decodeDataUrl(url)
            val ok = if (decoded == null) {
                false
            } else {
                val (m, bytes) = decoded
                val name = DownloadHelper.nameFor(disposition, mime?.takeIf { it.isNotBlank() } ?: m, url)
                DownloadHelper.saveBytes(applicationContext, name, m, bytes) != null
            }
            runOnUiThread { toast(if (ok) "已保存到「下载」文件夹" else "保存失败") }
        }.start()
    }

    /** blob: 只存在于网页内存里，必须让网页自己把内容读出来交给 CloudBlob 桥 */
    private fun downloadBlob(w: WebView, url: String, disposition: String?, mime: String?) {
        val m = mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val token = java.util.UUID.randomUUID().toString()
        pendingBlob[token] = BlobReq(token, DownloadHelper.nameFor(disposition, m, url), m)
        val js = """
            (function(){
              var T='$token';
              fetch(${JSONObject.quote(url)}).then(function(r){return r.blob();}).then(function(b){
                if(b.size>$BLOB_MAX){CloudBlob.fail(T,'too_big');return;}
                var fr=new FileReader();
                fr.onload=function(){var s=String(fr.result);CloudBlob.save(T,s.substring(s.indexOf(',')+1));};
                fr.onerror=function(){CloudBlob.fail(T,'read');};
                fr.readAsDataURL(b);
              }).catch(function(){CloudBlob.fail(T,'fetch');});
            })();
        """.trimIndent()
        toast("正在保存…")
        w.evaluateJavascript(js, null)
    }

    private fun showDownloads() {
        val data = ArrayList<String>()
        var ids: List<Long> = emptyList()
        var current: List<DownloadHelper.Item> = emptyList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, data)
        val listView = ListView(this).apply { this.adapter = adapter }
        val handler = Handler(Looper.getMainLooper())

        val dialog = AlertDialog.Builder(this)
            .setTitle("下载")
            .setView(listView)
            .setNegativeButton("关闭", null)
            .create()

        val refresh = object : Runnable {
            override fun run() {
                val items = DownloadHelper.list(this@MainActivity)
                current = items
                ids = items.map { it.id }
                data.clear()
                if (items.isEmpty()) {
                    data.add("暂无下载任务")
                } else {
                    items.forEach {
                        data.add(
                            "${it.title}\n${it.sizeText} · ${DownloadHelper.statusText(it.status)}" +
                                if (it.isRunning) "  ${it.percent}%" else ""
                        )
                    }
                }
                adapter.notifyDataSetChanged()
                if (items.any { it.isRunning }) handler.postDelayed(this, 1000)
            }
        }

        listView.setOnItemLongClickListener { _, _, i, _ ->
            if (i in ids.indices) {
                // DownloadManager.remove 对已完成的任务会连文件一起删掉，要讲清楚
                val done = current.getOrNull(i)?.isDone == true
                AlertDialog.Builder(this)
                    .setMessage(if (done) "删除这条记录，并删除已下载的文件？" else "取消这个下载？")
                    .setPositiveButton(if (done) "删除" else "取消下载") { _, _ ->
                        DownloadHelper.cancel(this@MainActivity, ids[i])
                        handler.postDelayed(refresh, 300)
                    }
                    .setNegativeButton("返回", null)
                    .show()
            }
            true
        }

        listView.setOnItemClickListener { _, _, i, _ ->
            if (i in ids.indices && !DownloadHelper.open(this@MainActivity, ids[i])) {
                toast("文件还没下载完，或没有可以打开它的应用")
            }
        }

        dialog.setOnDismissListener { handler.removeCallbacksAndMessages(null) }
        dialog.show()
        handler.post(refresh)
    }

    // ───────────── 查找 ─────────────

    private fun showFindBar() {
        val w = web
        val input = EditText(this).apply {
            hint = "在页面中查找"
            setSingleLine()
        }
        var searched: String? = null
        val dlg = AlertDialog.Builder(this)
            .setTitle("查找")
            .setView(input)
            .setPositiveButton("下一个", null)
            .setNeutralButton("上一个", null)
            .setNegativeButton("关闭", null)
            .create()
        // 自己接管按钮点击，这样点「下一个 / 上一个」不会把对话框关掉
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val q = input.text.toString()
                if (q.isEmpty()) return@setOnClickListener
                if (q != searched) {
                    searched = q
                    w.findAllAsync(q)
                } else {
                    w.findNext(true)
                }
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (searched != null) w.findNext(false)
            }
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dlg.dismiss() }
            input.requestFocus()
            dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dlg.setOnDismissListener {
            w.clearMatches()
            w.setFindListener(null)
        }
        w.setFindListener { ordinal, total, done ->
            if (done) dlg.setTitle(if (total == 0) "没有找到" else "查找 ${ordinal + 1} / $total")
        }
        dlg.show()
    }

    // ───────────── 底部工具面板（Via 式网格） ─────────────

    private class ToolItem(val icon: String, val label: String, val action: () -> Unit)

    private fun toolItems(): List<ToolItem> = listOf(
        ToolItem("🌙", if (nightOn()) "日间" else "夜间") { toggleNight() },
        ToolItem("⭐", "书签") { showList("书签", "bookmarks") },
        ToolItem("🕐", "历史") { showList("历史记录", "history") },
        ToolItem("⬇", "下载") { showDownloads() },
        ToolItem("🖼", if (prefs.getBoolean("noimage", false)) "显示图" else "无图") { toggleNoImage() },
        ToolItem("↗", "分享") { sharePage() },
        ToolItem("☆", "加书签") { addBookmark() },
        ToolItem("🖥", if (prefs.getBoolean("desktop", false)) "手机版" else "电脑版") { toggleDesktop() },
        ToolItem("🛡", if (prefs.getBoolean("adblock", true)) "拦截开" else "拦截关") { toggleAdBlock() },
        ToolItem("📖", "阅读模式") { toggleReader() },
        ToolItem("🔍", "查找") { showFindBar() },
        ToolItem("➕", "新标签") { addTab(home, incognito = st(web).incognito) },
        ToolItem("⚙️", "设置") { showSettings() },
        ToolItem("🔎", "搜索引擎") { chooseEngine() },
        ToolItem("📜", "用户脚本") { editUserScript() },
        ToolItem("🕶", "无痕标签") { newIncognitoTab() },
        ToolItem("🖨", "打印/存PDF") { printPage() },
        ToolItem("✅", siteAllowLabel()) { toggleSiteAllow() }
    )

    private fun showToolSheet() {
        val night = nightOn()
        val items = toolItems()

        val rows = (items.size + 4) / 5
        val grid = GridView(this).apply {
            numColumns = 5
            setPadding(dp(4), dp(12), dp(4), dp(2))
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, rows * dp(74) + dp(16)
            )
        }

        grid.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int): Any = items[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = items[position]
                val cell = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_cell_ripple)
                    layoutParams = android.widget.AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(74)
                    )
                }
                val icon = TextView(this@MainActivity).apply {
                    text = item.icon
                    textSize = 21f
                    gravity = Gravity.CENTER
                }
                val label = TextView(this@MainActivity).apply {
                    text = item.label
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setTextColor(if (night) 0xFFA8C2D8.toInt() else this@MainActivity.getColor(R.color.text_secondary))
                    setPadding(0, dp(5), 0, 0)
                }
                cell.addView(icon)
                cell.addView(label)
                return cell
            }
        }

        val clearBtn = TextView(this).apply {
            text = "清除数据"
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(if (night) 0xFF6E8399.toInt() else this@MainActivity.getColor(R.color.text_muted))
        }
        val chevron = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }

        val bottomRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), 0, dp(22), dp(6))
            addView(
                clearBtn,
                android.widget.LinearLayout.LayoutParams(
                    0, dp(38), 1f
                ).apply { gravity = Gravity.CENTER_VERTICAL }
            )
            addView(
                chevron,
                android.widget.LinearLayout.LayoutParams(dp(64), dp(38))
            )
        }

        val handle = View(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
            }
            setBackgroundResource(
                if (night) R.drawable.bg_handle_dark else R.drawable.bg_handle
            )
        }

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(
                if (night) R.drawable.bg_sheet_dark else R.drawable.bg_sheet
            )
            addView(handle)
            addView(grid)
            addView(bottomRow)
        }

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        grid.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            items[position].action()
        }
        chevron.setOnClickListener { dialog.dismiss() }
        clearBtn.setOnClickListener {
            dialog.dismiss()
            showClearDataDialog()
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun showClearDataDialog() {
        val labels = arrayOf(
            "缓存",
            "Cookie（会退出已登录的网站）",
            "网站存储（localStorage 等）",
            "历史记录"
        )
        val checked = booleanArrayOf(true, false, false, true)
        AlertDialog.Builder(this)
            .setTitle("清除浏览数据")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("清除") { _, _ ->
                clearData(checked[0], checked[1], checked[2], checked[3])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun clearData(cache: Boolean, cookies: Boolean, storage: Boolean, history: Boolean) {
        if (cache) web.clearCache(true)
        if (cookies) {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
        if (storage) WebStorage.getInstance().deleteAllData()
        if (history) {
            tabs.forEach { it.clearHistory() }
            Store.get(this).clearHistory()
        }
        toast("已清除")
    }

    // ───────────── 阅读模式 / 用户脚本 ─────────────

    private fun toggleReader() {
        val lib = readabilitySrc
        if (lib == null) {
            runHeuristicReader()
            return
        }
        val w = web
        // 先把 Readability 注入页面，再跑包装脚本；失败（返回 none）就退回启发式提取
        w.evaluateJavascript(lib) {
            w.evaluateJavascript(READER_LIB_JS) { r ->
                if (r != "\"ok\"") runHeuristicReader()
            }
        }
    }

    private fun runHeuristicReader() {
        web.evaluateJavascript(READER_JS) { result ->
            // evaluateJavascript 返回的是 JSON，字符串带引号
            if (result != "\"ok\"") {
                toast("没找到正文，换个页面试试")
            }
        }
    }

    // ───────────── 打印 / 存为 PDF ─────────────

    private fun printPage() {
        val url = web.url
        if (url == null || url == home) return toast("当前页无法打印")
        try {
            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val name = web.title?.takeIf { it.isNotBlank() } ?: "page"
            // 在系统打印界面里选「保存为 PDF」即可导出
            pm.print(name, web.createPrintDocumentAdapter(name), PrintAttributes.Builder().build())
        } catch (_: Exception) {
            toast("无法打印")
        }
    }

    // ───────────── 站点放行 ─────────────

    private fun currentHost(): String? = try {
        Uri.parse(web.url ?: "").host
    } catch (_: Exception) {
        null
    }

    private fun siteAllowLabel(): String =
        if (AdBlocker.isSiteAllowed(this, currentHost())) "本站拦截" else "本站放行"

    private fun toggleSiteAllow() {
        val host = currentHost()
        if (host.isNullOrBlank() || web.url == home) return toast("当前页面无法设置")
        val allowed = AdBlocker.toggleSiteAllow(this, host)
        reloadTab(web)
        toast(if (allowed) "已对 $host 放行广告拦截" else "已恢复对 $host 的拦截")
    }

    private class UserScript(val code: String, val matches: List<String>, val atStart: Boolean)

    /**
     * 脚本头部可写：
     *   // @match example.com        只在该域名（含子域）执行，可写多行；缺省 = 所有网站
     *   // @run-at document-start    页面创建时就执行（需要系统 WebView 支持），缺省 = 页面加载完成后
     */
    private fun parseUserScript(): UserScript? {
        val raw = prefs.getString("userscript", "") ?: ""
        if (raw.isBlank()) return null
        val matches = ArrayList<String>()
        var atStart = false
        val reMatch = Regex("^//\\s*@match\\s+(\\S+)")
        val reRun = Regex("^//\\s*@run-at\\s+document-start")
        raw.lineSequence().forEach { l ->
            val t = l.trim()
            if (!t.startsWith("//")) return@forEach
            reMatch.find(t)?.let { m ->
                val host = m.groupValues[1].lowercase()
                    .removePrefix("https://").removePrefix("http://").removePrefix("*://")
                    .substringBefore('/').removePrefix("*.")
                if (host.isNotBlank()) matches.add(host)
            }
            if (reRun.containsMatchIn(t)) atStart = true
        }
        return UserScript(raw, matches, atStart)
    }

    /** 外面套一层域名匹配 + 只在顶层页面执行 + 异常隔离 */
    private fun wrapUserScript(us: UserScript): String {
        val arr = us.matches.joinToString(",") { JSONObject.quote(it) }
        return "(function(){if(window.top!==window)return;var m=[$arr],h=location.hostname;" +
            "if(m.length&&!m.some(function(x){return x==='*'||h===x||h.endsWith('.'+x)}))return;" +
            "try{\n${us.code}\n}catch(e){}})();"
    }

    /** 重新注册 document-start 脚本：夜间模式 / 广告位隐藏 / 用户脚本（@run-at document-start） */
    private fun applyDocStartScripts(w: WebView) {
        val s = st(w)
        s.scripts.forEach {
            try {
                it.remove()
            } catch (_: Exception) {
            }
        }
        s.scripts.clear()
        if (!docStartSupported) return
        try {
            val rules = setOf("*")
            if (nightOn() && !algoDarkSupported) {
                s.scripts.add(WebViewCompat.addDocumentStartJavaScript(w, DARK_START_JS, rules))
            }
            if (adblockOn) {
                s.scripts.add(WebViewCompat.addDocumentStartJavaScript(w, COSMETIC_JS, rules))
            }
            val us = parseUserScript()
            if (us != null && us.atStart) {
                s.scripts.add(WebViewCompat.addDocumentStartJavaScript(w, wrapUserScript(us), rules))
            }
        } catch (_: Exception) {
        }
    }

    private fun editUserScript() {
        val edit = EditText(this).apply {
            setText(prefs.getString("userscript", "") ?: "")
            hint = "页面加载完成后执行的 JavaScript\n可选头部：\n// @match example.com\n// @run-at document-start"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            minLines = 8
            gravity = Gravity.TOP
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("用户脚本")
            .setMessage("留空即关闭；改完刷新页面生效")
            .setView(edit)
            .setPositiveButton("保存并刷新") { _, _ ->
                prefs.edit().putString("userscript", edit.text.toString()).apply()
                tabs.forEach { applyDocStartScripts(it) }
                reloadTab(web)
                toast("已保存")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ───────────── 外壳配色（夜间模式） ─────────────

    private fun applyChrome() {
        val night = nightOn()
        // 无痕标签：顶栏、地址栏、状态栏用深色，一眼能看出当前是无痕
        val incog = ::web.isInitialized && st(web).incognito
        val dark = night || incog
        urlBar.hint = if (incog) "无痕浏览 · 搜索或输入网址" else "搜索或输入网址"

        bottomBar.setBackgroundResource(
            if (night) R.drawable.bg_bottom_bar_dark else R.drawable.bg_bottom_bar
        )
        topBar.setBackgroundResource(
            if (dark) R.drawable.bg_sky_dark else R.drawable.bg_sky
        )
        container.setBackgroundColor(if (night) 0xFF0E1621.toInt() else 0xFFFFFFFF.toInt())

        val iconColor = if (night) 0xFF8FB6D9.toInt() else 0xFF2F7FD0.toInt()
        val tint = android.content.res.ColorStateList.valueOf(iconColor)
        intArrayOf(
            R.id.btnBack, R.id.btnForward, R.id.btnHome, R.id.btnReload, R.id.btnMenu
        ).forEach { id ->
            findViewById<android.widget.ImageView>(id).imageTintList = tint
        }

        tabCount.setTextColor(iconColor)
        tabCount.setBackgroundResource(
            if (night) R.drawable.bg_tabcount_dark else R.drawable.bg_tabcount
        )

        urlBar.setBackgroundResource(
            if (dark) R.drawable.bg_urlbar_dark else R.drawable.bg_urlbar
        )
        urlBar.setTextColor(if (dark) 0xFFE6EDF3.toInt() else getColor(R.color.text_primary))
        urlBar.setHintTextColor(if (dark) 0xFF6E8399.toInt() else getColor(R.color.text_muted))

        window.navigationBarColor = if (night) 0xFF1A1F26.toInt() else 0xFFFFFFFF.toInt()
        window.statusBarColor = if (dark) 0xFF0E1621.toInt() else 0xFF7EC8FF.toInt()

        @Suppress("DEPRECATION")
        val flags = window.decorView.systemUiVisibility
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (dark) {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        } else {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
    }

    // ───────────── 主页快捷方式 ─────────────

    private fun loadShortcuts(): MutableList<Pair<String, String>> {
        val raw = prefs.getString("shortcuts", "") ?: ""
        return raw.split("\n")
            .filter { it.contains("\t") }
            .map { it.substringBeforeLast("\t") to it.substringAfterLast("\t") }
            .toMutableList()
    }

    private fun saveShortcuts(list: List<Pair<String, String>>) {
        prefs.edit()
            .putString("shortcuts", list.joinToString("\n") { "${it.first}\t${it.second}" })
            .apply()
    }

    private fun shortcutsJson(): String {
        val sb = StringBuilder("[")
        loadShortcuts().forEachIndexed { i, p ->
            if (i > 0) sb.append(',')
            sb.append("{\"title\":\"").append(jsonEsc(p.first))
                .append("\",\"url\":\"").append(jsonEsc(p.second)).append("\"}")
        }
        sb.append("]")
        return sb.toString()
    }

    private fun jsonEsc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")

    private fun addShortcut(title: String, url: String) {
        if (url.isBlank() || url == home) return
        val list = loadShortcuts()
        list.removeAll { it.second == url }
        list.add(0, (clean(title).ifBlank { url }) to url)
        saveShortcuts(list.take(15))
    }

    private fun confirmRemoveShortcut(url: String) {
        val item = loadShortcuts().firstOrNull { it.second == url } ?: return
        AlertDialog.Builder(this)
            .setMessage("从主页移除「${item.first}」？")
            .setPositiveButton("移除") { _, _ ->
                val list = loadShortcuts()
                list.removeAll { it.second == url }
                saveShortcuts(list)
                reloadHomeTabs()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun reloadHomeTabs() {
        tabs.filter { it.url == home }.forEach { it.reload() }
    }

    // ───────────── 各类开关 ─────────────

    private fun toggleDesktop() {
        val on = !prefs.getBoolean("desktop", false)
        prefs.edit().putBoolean("desktop", on).apply()
        tabs.forEach { applyUA(it); reloadTab(it) }
        toast(if (on) "桌面模式已开" else "桌面模式已关")
    }

    private fun toggleAdBlock() {
        val on = !prefs.getBoolean("adblock", true)
        prefs.edit().putBoolean("adblock", on).apply()
        adblockOn = on
        tabs.forEach { applyDocStartScripts(it); reloadTab(it) }
        toast(if (on) "广告拦截已开" else "广告拦截已关")
    }

    private fun toggleNoImage() {
        val on = !prefs.getBoolean("noimage", false)
        prefs.edit().putBoolean("noimage", on).apply()
        tabs.forEach {
            it.settings.blockNetworkImage = on
            reloadTab(it)
        }
        toast(if (on) "无图模式已开" else "已显示图片")
    }

    private fun nightModeState(): String = when {
        prefs.getBoolean("night", false) -> "已开启"
        prefs.getBoolean("night_auto", false) -> "跟随系统"
        else -> "已关闭"
    }

    /** 设置里循环切换：关闭 → 跟随系统 → 常开 → 关闭 */
    private fun cycleNightMode() {
        when {
            prefs.getBoolean("night", false) ->
                prefs.edit().putBoolean("night", false).putBoolean("night_auto", true).apply()
            prefs.getBoolean("night_auto", false) ->
                prefs.edit().putBoolean("night_auto", false).putBoolean("night", true).apply()
            else -> prefs.edit().putBoolean("night_auto", true).apply()
        }
        applyChrome()
        tabs.forEach { w ->
            applyNight(w, nightOn())
            applyDocStartScripts(w)
            if (!algoDarkSupported) {
                w.evaluateJavascript(if (nightOn()) DARK_ON_JS else DARK_OFF_JS, null)
            }
        }
        toast("夜间模式：${nightModeState()}")
    }

    private fun toggleNight() {
        val on = !prefs.getBoolean("night", false)
        prefs.edit().putBoolean("night", on).apply()
        tabs.forEach { w ->
            applyNight(w, on)
            applyDocStartScripts(w)
            // 原生算法暗色接管时不再叠反色滤镜，否则图片会变负片
            if (!algoDarkSupported) {
                w.evaluateJavascript(if (on) DARK_ON_JS else DARK_OFF_JS, null)
            }
        }
        applyChrome()
        toast(if (on) "夜间模式已开" else "夜间模式已关")
    }

    private fun applyUA(w: WebView) {
        w.settings.userAgentString =
            if (prefs.getBoolean("desktop", false)) desktopUa else defaultUa
    }

    private fun applyNight(w: WebView, on: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, on)
        }
    }

    private fun engineName(): String {
        val k = prefs.getString("engine", "baidu") ?: "baidu"
        return ENGINES[k]?.first ?: "百度"
    }

    private fun chooseEngine() {
        val keys = ENGINES.keys.toList()
        val names = keys.map { ENGINES[it]!!.first }.toTypedArray()
        val current = keys.indexOf(prefs.getString("engine", "baidu"))
        AlertDialog.Builder(this)
            .setTitle("搜索引擎")
            .setSingleChoiceItems(names, current) { d, i ->
                prefs.edit().putString("engine", keys[i]).apply()
                d.dismiss()
                toast("已切换到 ${names[i]}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ───────────── 导航 ─────────────

    private fun searchUrl(q: String): String {
        val k = prefs.getString("engine", "baidu") ?: "baidu"
        val tpl = ENGINES[k]?.second ?: ENGINES["baidu"]!!.second
        return tpl.format(java.net.URLEncoder.encode(q, "UTF-8"))
    }

    /**
     * @param fromPage 来自网页（主页桥）的输入：不允许借此加载 file: / javascript: 等本地协议，
     *                 这类输入一律当作搜索词。
     */
    private fun open(input: String, fromPage: Boolean = false, target: WebView = web) {
        val t = input.trim()
        if (t.isEmpty()) return
        suggestPopup?.dismiss()
        val lower = t.lowercase()
        val url = when {
            lower.startsWith("http://") || lower.startsWith("https://") -> t
            fromPage && PAGE_BLOCKED_PREFIXES.any { lower.startsWith(it) } -> searchUrl(t)
            lower.startsWith("about:") || lower.startsWith("file:") -> t
            else -> fixHostLike(t) ?: searchUrl(t)
        }
        target.loadUrl(url)
    }

    /**
     * 看起来像网址（域名 / IP / localhost，可带端口和路径）就补全协议，否则返回 null。
     * 局域网地址、localhost 补 http（这些地方一般没有 https）。
     */
    private fun fixHostLike(t: String): String? {
        if (t.contains(' ') || t.contains('\n')) return null
        if (!HOST_LIKE.matches(t)) return null
        val hostPart = t.substringBefore('/').substringBefore('?').substringBefore('#')
        val bare = hostPart.substringBefore(':')
        val local = hostPart.startsWith("[") || bare.equals("localhost", true) ||
            IPV4.matches(bare) || bare.endsWith(".local", true)
        return (if (local) "http://" else "https://") + t
    }

    // ───────────── 书签 / 历史 ─────────────

    /** 记录用 \t 分字段、\n 分行的旧格式遗留：标题里的制表 / 换行统一压成空格 */
    private fun clean(s: String): String = s.replace(Regex("[\\t\\r\\n]+"), " ").trim()

    private fun saveBookmark(title: String, url: String) {
        Store.get(this).addBookmark(clean(title), clean(url))
    }

    // ───────────── 地址栏星标 ─────────────

    /** 星标状态跟随当前页面：主页 / 非 http(s) 隐藏，网页显示已收藏（实心金星）或未收藏（空心） */
    private fun updateStarIcon() {
        if (!::web.isInitialized) return
        val u = web.url
        if (u == null || u == home || !isWebUrl(u)) {
            starBtn.visibility = View.GONE
            return
        }
        starBtn.visibility = View.VISIBLE
        Thread {
            val marked = Store.get(this).hasBookmark(u)
            runOnUiThread {
                if (web.url != u) return@runOnUiThread // 标签已切走，丢弃过期结果
                starBtn.setImageResource(if (marked) R.drawable.ic_star_filled else R.drawable.ic_star)
                starBtn.imageTintList = android.content.res.ColorStateList.valueOf(
                    if (marked) 0xFFFFC107.toInt()
                    else if (nightOn()) 0xFF8FB6D9.toInt() else 0xFF2F7FD0.toInt()
                )
            }
        }.start()
    }

    /** 地址栏星标单击：快速收藏 / 取消（仅书签；长按才有「同时放主页」选项） */
    private fun toggleStarFromBar() {
        val u = web.url ?: return
        if (u == home || !isWebUrl(u)) return toast("当前页面无法收藏")
        if (Store.get(this).hasBookmark(u)) {
            Store.get(this).removeBookmark(u)
            toast("已移除书签")
        } else {
            saveBookmark(web.title?.takeIf { it.isNotBlank() } ?: u, u)
            toast("已添加书签 ☁")
        }
        updateStarIcon()
    }

    /** 加书签时询问：是否同时在主页放一个入口 */
    private fun addBookmark() {
        val url = web.url ?: return
        if (url == home) return toast("首页无需收藏")
        val title = web.title?.takeIf { it.isNotBlank() } ?: url

        AlertDialog.Builder(this)
            .setTitle("添加书签")
            .setMessage(title)
            .setPositiveButton("书签 + 主页") { _, _ ->
                saveBookmark(title, url)
                addShortcut(title, url)
                reloadHomeTabs()
                updateStarIcon()
                toast("已加书签并放到主页")
            }
            .setNeutralButton("仅书签") { _, _ ->
                saveBookmark(title, url)
                updateStarIcon()
                toast("已添加书签 ☁")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 无痕标签不记历史 */
    private fun recordHistory(w: WebView, title: String, url: String) {
        val s = st(w)
        if (s.incognito || !isWebUrl(url)) return
        s.lastRecorded = url
        Store.get(this).addHistory(clean(title), url)
    }

    /** key = "bookmarks" 或 "history" */
    private fun showList(title: String, key: String) {
        val store = Store.get(this)
        val entries = (if (key == "bookmarks") store.bookmarks() else store.history(500)).toMutableList()
        if (entries.isEmpty()) return toast("暂无内容")

        fun label(e: Store.Entry) = e.title.ifBlank { e.url } + "\n" + e.url
        val labels = entries.map { label(it) }.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList(labels))
        val listView = ListView(this).apply { this.adapter = adapter }

        val dialog = AlertDialog.Builder(this)
            .setTitle("$title（长按删除）")
            .setView(listView)
            .setNeutralButton("清空全部") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("确定清空全部$title？")
                    .setPositiveButton("清空") { _, _ ->
                        store.clear(key); toast("已清空")
                    }
                    .setNegativeButton("取消", null).show()
            }
            .setNegativeButton("关闭", null)
            .create()

        listView.setOnItemClickListener { _, _, i, _ ->
            web.loadUrl(entries[i].url)
            dialog.dismiss()
        }
        listView.setOnItemLongClickListener { _, _, i, _ ->
            AlertDialog.Builder(this)
                .setMessage("删除「${entries[i].title.ifBlank { entries[i].url }}」？")
                .setPositiveButton("删除") { _, _ ->
                    store.remove(key, entries[i].url)
                    entries.removeAt(i)
                    labels.removeAt(i)
                    adapter.clear()
                    adapter.addAll(labels)
                    adapter.notifyDataSetChanged()
                    if (entries.isEmpty()) dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }
        dialog.show()
    }

    // ───────────── 地址栏：联想 / 锁图标 ─────────────

    private fun setupSuggestions() {
        urlBar.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!urlBar.hasFocus()) return
                // 防抖：停顿 260ms 才查，按键连打不会每键一次查库 + 发请求
                suggestHandler.removeCallbacks(suggestRunnable)
                suggestHandler.postDelayed(suggestRunnable, 260)
            }
        })
        urlBar.setOnFocusChangeListener { _, focused ->
            if (focused) urlBar.post { urlBar.selectAll() } else {
                suggestHandler.removeCallbacks(suggestRunnable)
                suggestPopup?.dismiss()
            }
        }
    }

    private val suggestHandler = Handler(Looper.getMainLooper())
    private val suggestRunnable = object : Runnable {
        override fun run() = doSuggest(urlBar.text.toString().trim())
    }

    /** 联想入口：本地（历史/ bookmark）先出，条数不够再补引擎联想，全部后台线程 */
    private fun doSuggest(q: String) {
        if (q.isEmpty()) {
            suggestPopup?.dismiss()
            return
        }
        val seq = ++suggestSeq
        val engineUrl = engineSuggestUrl(q)
        Thread {
            val local = Store.get(this@MainActivity).suggest(q, 4)
            val extra = if (local.size >= 5 || engineUrl == null) emptyList()
            else fetchEngineSuggest(engineUrl)
            runOnUiThread { renderSuggestions(seq, q, local, engineUrl != null, extra) }
        }.start()
    }

    private var suggestSeq = 0

    private fun renderSuggestions(
        seq: Int, q: String, local: List<Store.Entry>,
        hasEngine: Boolean, extra: List<String>
    ) {
        if (seq != suggestSeq || !urlBar.hasFocus()) return // 过期结果 / 已失焦
        val rows = ArrayList<Pair<String, String>>()
        local.forEach { rows.add((it.title.ifBlank { "" } + "\n") + it.url to it.url) }
        if (hasEngine) {
            extra.forEach { s -> rows.add("$s\n${engineName()} 搜索" to searchUrl(s)) }
        }
        if (rows.isEmpty()) {
            suggestPopup?.dismiss()
            return
        }
        val p = suggestPopup ?: ListPopupWindow(this).also {
            it.setAnchorView(urlBar)
            it.setModal(false)
            it.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NEEDED)
            suggestPopup = it
        }
        p.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, rows.map { it.first })
        )
        p.setOnItemClickListener { _, _, i, _ ->
            p.dismiss()
            hideKeyboard()
            open(rows[i].second)
        }
        p.setWidth(urlBar.width)
        p.show()
    }

    /** 引擎联想接口；不支持的引擎返回 null（渲染时会退回纯本地） */
    private fun engineSuggestUrl(q: String): String? = when (prefs.getString("engine", "baidu")) {
        "baidu" -> "https://suggest.baidu.com/su?wd=${java.net.URLEncoder.encode(q, "UTF-8")}&cb=cb"
        "ddg" -> "https://duckduckgo.com/ac/?q=${java.net.URLEncoder.encode(q, "UTF-8")}&type=list"
        else -> null
    }

    /** 后台拉引擎联想；任何失败都安静地返回空列表，不打扰输入 */
    private fun fetchEngineSuggest(url: String): List<String> = try {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 4000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", defaultUa)
        }
        try {
            if (conn.responseCode != 200) ""
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    } catch (_: Exception) {
        ""
    }.let { parseEngineSuggest(it) }

    /** 百度 JSONP（handleSuggestion(...,"s":["词",...])）/ DuckDuckGo JSON 数组 */
    private fun parseEngineSuggest(text: String): List<String> {
        val out = ArrayList<String>()
        when {
            "handleSuggestion" in text -> {
                val arr = Regex("""(?<="s":\[)(.*?)(?=\])""", RegexOption.DOT_MATCHES_ALL)
                    .find(text)?.value ?: return emptyList()
                Regex(""""([^"]+)"""").findAll(arr).take(5).forEach { out.add(it.groupValues[1]) }
            }
            text.trimStart().startsWith("[") -> {
                Regex("""\[ *"([^"]+)"[^]]*\]""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(text).take(5).forEach { out.add(it.groupValues[1]) }
            }
        }
        return out.filter { it.isNotBlank() }.distinct().take(5)
    }

    private fun setLockIcon(res: Int) {
        urlBar.compoundDrawablePadding = dp(6)
        urlBar.setCompoundDrawablesRelativeWithIntrinsicBounds(res, 0, 0, 0)
    }

    /** 地址栏左侧：https 显示锁，http 显示开锁（不安全），主页 / 其他不显示 */
    private fun updateLockIcon(url: String?) {
        val onErr = ::web.isInitialized && st(web).onErrorPage
        setLockIcon(
            when {
                onErr -> if (st(web).sslProceedUrl != null) R.drawable.ic_lock_warn else 0
                url == null || url == home -> 0
                url.startsWith("https://", true) -> R.drawable.ic_lock
                url.startsWith("http://", true) -> R.drawable.ic_lock_open
                else -> 0
            }
        )
    }

    // ───────────── HTTP 认证 ─────────────

    private fun showHttpAuthDialog(handler: HttpAuthHandler, host: String, realm: String) {
        authDialogShowing = true
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val user = EditText(this).apply {
            hint = "用户名"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val pass = EditText(this).apply {
            hint = "密码"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(user)
        box.addView(pass)
        AlertDialog.Builder(this)
            .setTitle("登录 $host")
            .setMessage(realm.ifBlank { "此网站需要身份验证" })
            .setView(box)
            .setPositiveButton("登录") { _, _ ->
                handler.proceed(user.text.toString(), pass.text.toString())
            }
            .setNegativeButton("取消") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .setOnDismissListener { authDialogShowing = false }
            .show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(urlBar.windowToken, 0)
        urlBar.clearFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
