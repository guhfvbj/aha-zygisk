-keep class com.aha.zygisk.ZygiskEntry { *; }
-keep class com.aha.zygisk.RuntimeBootstrap { *; }
-keep class com.aha.zygisk.runtime.** { *; }
-keep class com.aha.zygisk.capture.** { *; }
-keep class com.aha.zygisk.bridge.** { *; }
-keep class com.aha.zygisk.probe.** { *; }
-keep class com.aha.zygisk.sample.** { *; }

-keep class org.json.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontoptimize
