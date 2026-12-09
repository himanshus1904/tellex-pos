# SQLCipher
-keep class net.zetetic.database.** { *; }
-keep class net.zetetic.database.sqlcipher.** { *; }
# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keep,includedescriptorclasses class com.tellex.pos.**$$serializer { *; }
-keepclassmembers class com.tellex.pos.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }
# Strip debug/verbose logging in release
-assumenosideeffects class android.util.Log { public static *** d(...); public static *** v(...); public static *** i(...); }
# Ktor (LAN server/client): desktop-only JVM classes referenced by its debugger detector
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
