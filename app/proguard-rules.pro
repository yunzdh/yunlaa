# WebView JS 桥：R8 不能改名 / 删除带 @JavascriptInterface 的方法
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
