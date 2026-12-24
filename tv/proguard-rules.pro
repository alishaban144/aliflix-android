# Keep Aliflix TV protocol, BouncyCastle TLS cert generation, Media3, OkHttp, and ZXing.
-keep class com.aliflix.tvlink.** { *; }
-keep class com.aliflix.app.player.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class com.google.zxing.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
