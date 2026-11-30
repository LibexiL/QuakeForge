# OkHttp / Okio
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# WebView JavaScript bridge
-keepclassmembers class com.libexil.quakeforge.ui.MapBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
