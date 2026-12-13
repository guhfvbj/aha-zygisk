-keep class com.protohub.zygisk.ZygiskEntry { *; }
-keep class com.protohub.zygisk.RuntimeBootstrap { *; }
-keep class com.protohub.zygisk.runtime.** { *; }
-keep class com.protohub.zygisk.sample.** { *; }

-keep class org.json.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontoptimize
