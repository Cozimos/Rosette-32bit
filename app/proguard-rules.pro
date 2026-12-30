# WebView'e JS köprüsü ile açılan sınıfların isimleri korunmalı.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Küçük APK + hızlı ilk açılış
-repackageclasses
-allowaccessmodification
-optimizationpasses 3

# Uyarı gürültüsünü kes
-dontwarn org.jetbrains.annotations.**

# OkHttp: optional TLS providers that are not on Android
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**


# NewPipeExtractor (YouTube) and its JavaScript engine (Rhino)
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-keep class org.mozilla.javascript.* { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.javascript.engine.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.JavaToJSONConverters
-dontwarn org.mozilla.javascript.tools.**
-keep class javax.script.** { *; }
-dontwarn javax.script.**
-keep class jdk.dynalink.** { *; }
-dontwarn jdk.dynalink.**
