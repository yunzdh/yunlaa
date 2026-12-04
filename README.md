# Cloud浏览器 (CloudBrowser)
轻量 Android 浏览器（Kotlin + WebView），天空渐变 + 云朵主题。

## 构建

**Android Studio**：直接打开本目录，Sync 后 Run。

**命令行**：
```bash
./gradlew assembleDebug
```

**GitHub Actions**：推上去就自动出 APK（见 `.github/workflows/build.yml`），
在 Actions 页面下载 `CloudBrowser-debug` artifact。

环境要求：JDK 17、Android SDK 34、Gradle 8.9（wrapper 已内置）。最低支持 Android 8.0（API 26）。

## v1.1 更新

**修复**
- UA 去掉 `; wv` / `Version/4.0`，Google 等站点的账号登录不再被拒；桌面 UA 的 Chrome 版本跟随系统
- 渲染进程崩溃 / 被系统回收不再带崩整个 App，自动换新 WebView 重新加载
- 支持 HTTP 认证弹窗（路由器、内网设备、Basic Auth 站点）
- 长按「带链接的图片」现在能正确拿到链接
- 地址栏：支持 `localhost:3000`、`192.168.x.x:8080`，局域网地址补 http；`3.14` 这类不再被当域名；scheme 不分大小写
- 单页应用的路由跳转会同步更新地址栏和历史
- 后台标签：切走即 `onPause`，退到后台暂停 JS 定时器（正在播放音频时不动），内存紧张 / 标签过多时自动回收最久未用的标签
- 标签持久化保存完整页面状态（回退栈、表单、滚动位置），不再只存 URL
- 移除会破坏部分网站的 `googletagmanager.com` 拦截；`allowBackup` 关闭；Release 开启 R8

**新功能**
- 无痕标签（独立 Profile，不记历史，关闭全部无痕标签后数据清除；需要较新的系统 WebView）
- 地址栏联想（书签优先 + 历史）、https 锁 / http 开锁 / 证书异常警告图标、聚焦全选
- 历史与书签改为 SQLite（自动迁移旧数据，历史上限 5000 条）；书签导入 / 导出（Netscape HTML）
- 广告拦截：在线规则订阅（默认 anti-AD，启用后每周自动更新，支持 hosts / 纯域名 / `||domain^` 格式）、站点放行、通用广告位隐藏
- 夜间模式与用户脚本支持 document-start 注入（夜间模式不再先闪白）；用户脚本支持 `// @match 域名`、`// @run-at document-start`
- 摄像头 / 麦克风授权可记住；DRM 视频权限自动放行
- 打印 / 存为 PDF
- 阅读模式：若 `assets/Readability.js`（Mozilla Readability，Apache-2.0）存在则优先使用，否则退回启发式提取

## 功能

### 浏览
- 多标签页（底部角标显示数量，点按进入网格视图）
- 地址栏/搜索，支持切换搜索引擎（百度 / 必应 / Google / DuckDuckGo / 搜狗）
- 前进、后退、刷新、主页
- 进度条、下载、打开新窗口（仅限用户手势触发）

### 手势
- 左边缘右滑 → 后退
- 右边缘左滑 → 前进
- 页面顶部下拉 → 刷新（带 `↻` 指示器）

### 内容处理
- 广告拦截（内置规则 + 支持追加自定义域名）
- 夜间模式（算法暗化 + CSS 反色双层）
- 无图模式
- 网页内查找
- 桌面模式（User-Agent 切换）
- 全屏视频
- **设置**（底部工具面板）：一键申请设为默认浏览器，失败时可跳系统默认应用设置
- 错误页：没网 / 域名解析失败 / 超时 / 证书异常都有中文提示和重试按钮；证书异常可「仍然继续」（仅本次运行有效）
- 外部入口：分享文字或链接、语音 / 系统网页搜索、选中文字菜单「用 Cloud 浏览器搜索」、文件管理器打开本地 html
- 没网造成的错误页，联网后自动重试
- 设置里可开关第三方 Cookie、按项目清除浏览数据（缓存 / Cookie / 网站存储 / 历史）
- 下载：点已完成条目直接打开；支持网页内 data: / blob: 保存；请求带 Referer
- 阅读模式改为按段落评分选正文，再点一次退出；支持 window.close()
- 启动时只加载上次停留的标签，其余标签切过去才加载
- 网页文件上传、摄像头 / 麦克风 / 定位授权、`tel:` `mailto:` `intent://` 等外部协议跳转（App 跳转会先确认）
- **阅读模式**（启发式提取正文重排）
- **用户脚本**（页面载完后执行自定义 JS）

### 记录
- 书签（点击打开，长按删除，可清空）
- 历史（保留最近 200 条，同上）
- **标签页持久化**（退出后重新打开恢复）

### 下载
- 接入系统 DownloadManager，支持断点续传和系统通知
- 下载管理面板，可查看进度、取消任务

## 目录

```
app/src/main/java/com/example/cloudbrowser/
├── MainActivity.kt          主界面、标签页、菜单、各项功能装配
├── GestureFrameLayout.kt    手势容器（边缘滑动 + 下拉刷新）
├── DownloadHelper.kt        系统下载器封装
├── Store.kt                 历史 / 书签（SQLite）
└── AdBlocker.kt             域名拦截器
app/src/main/assets/
├── home.html                新标签页主页
└── adblock.txt              内置拦截规则
```

## 自定义

- **底部工具面板**：`MainActivity.kt` 的 `toolItems()`，按 5 列网格自动排布
- **搜索引擎**：`MainActivity.kt` 的 `ENGINES` 常量
- **主页**：`app/src/main/assets/home.html`
- **配色**：`res/drawable/bg_sky.xml`、`res/values/themes.xml`
- **拦截规则**：追加到 `app/src/main/assets/adblock.txt`，或用菜单之外的
  `AdBlocker.addUserRule()` 动态添加

## 已知限制

- 广告拦截基于域名黑名单 + 少量通用 CSS 隐藏，不处理第一方广告和 JS 注入式广告
- WebView 内核限制：Passkey / WebAuthn、Web Push、PWA 安装、浏览器扩展均不支持
- 下载走系统单连接，不支持多线程分段加速
- 阅读模式是启发式提取，对单页应用和图文混排效果一般
- 用户脚本无沙箱，脚本错误不影响浏览但会静默失败
