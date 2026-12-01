# Keep WireGuard native JNI bindings
-keep class com.wireguard.** { *; }

# Keep Shizuku provider, binder interfaces, and NetForge AIDL UserService
-keep class rikka.shizuku.** { *; }
-keep class com.netforge.booster.turbo.IShellService** { *; }
-keep class com.netforge.booster.turbo.NetForgeShellUserService { *; }

# Keep kotlinx.serialization @Serializable classes and generated serializers
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class com.netforge.booster.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.netforge.booster.** {
    *** Companion;
}
-keepclasseswithmembers @kotlinx.serialization.Serializable class com.netforge.booster.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
