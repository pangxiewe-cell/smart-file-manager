# ==============================================================================
# InSitu (me.insitu.files) Production R8 / ProGuard Rules
# Beta1 Release Hardening: keep serialization, Room/SQLite JNI, Hilt, parsers & net.
# ==============================================================================

# ------------------------------------------------------------------------------
# General Android / Kotlin / R8 hardening
# ------------------------------------------------------------------------------
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature, Exceptions
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

-dontwarn java.lang.invoke.**
-dontwarn java.nio.file.**
-dontwarn sun.misc.Unsafe

# Kotlin metadata & coroutines (standard kotlinx rules subset)
-keepclassmembers class kotlin.Metadata { *; }
-keepclasseswithmembers class * {
    @kotlin.coroutines.jvm.internal.DebugMetadata <fields>;
}
-keepclasseswithmembers class * {
    @kotlin.jvm.JvmName <methods>;
}
-dontwarn kotlinx.coroutines.**
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# ------------------------------------------------------------------------------
# kotlinx.serialization (plugin-generated $$serializer, Companion, KSerializer)
# ------------------------------------------------------------------------------
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <methods>;
}
-keepclasseswithmembers class * {
    @kotlinx.serialization.Serializable <init>(...);
}
# Generated serializer classes ($$serializer / $serializer)
-keepclasseswithmembers class * {
    static **$serializer Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer();
}
-keepclasseswithmembers class *$$serializer {
    <init>();
}
# Keep @Serializable classes' serializers and companions from being stripped/renamed
-keep @kotlinx.serialization.Serializable class * {
    *;
}
-keepclassmembers @kotlinx.serialization.Serializable class * {
    *** Companion;
}
-keepclasseswithmembernames class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers class * implements kotlinx.serialization.KSerializer {
    *;
}
-dontwarn kotlinx.serialization.**

# InSitu core-ai serialization models & enums (explicit belt-and-braces)
-keep class me.insitu.files.core.ai.** {
    @kotlinx.serialization.Serializable *;
}
-keep @kotlinx.serialization.Serializable class me.insitu.files.core.ai.** { *; }
-keepclassmembers enum me.insitu.files.core.ai.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ------------------------------------------------------------------------------
# Bundled SQLite driver / JNI native methods (androidx.sqlite.driver.bundled)
# ------------------------------------------------------------------------------
-keep class androidx.sqlite.driver.bundled.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn androidx.sqlite.driver.bundled.**

# ------------------------------------------------------------------------------
# Room (2.7 SQLiteDriver + generated impls / DAOs / Entities / TypeConverters)
# ------------------------------------------------------------------------------
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep @androidx.room.TypeConverters class * { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase {
    *** create*(...);
}
-keepclassmembers class * implements androidx.room.RoomDatabase {
    *;
}
-keep @interface androidx.room.** { *; }
-keepclasseswithmembers class * {
    @androidx.room.* <methods>;
}
-keepclasseswithmembers class * {
    @androidx.room.* <fields>;
}
-dontwarn androidx.room.paging.**
-dontwarn androidx.room.multiprocess.**

# ------------------------------------------------------------------------------
# Hilt / Dagger generated components, modules, factories & entry points
# ------------------------------------------------------------------------------
-keep class dagger.hilt.** { *; }
-keep interface dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }
-keep class * extends dagger.internal.SetFactory { *; }
-keep class * extends dagger.internal.MapFactory { *; }
-keep class * extends dagger.internal.Factory { *; }
-keep @dagger.Module class * { *; }
-keep @dagger.hilt.InstallIn class * { *; }
-keep @dagger.hilt.EntryPoint class * { *; }
-keep @dagger.hilt.android.AndroidEntryPoint class * { *; }
-keep @dagger.hilt.android.HiltAndroidApp class * { *; }
-keep @dagger.hilt.EntryPointInstall class * { *; }
-keepclasseswithmembernames class * {
    @dagger.* <methods>;
    @javax.inject.* <methods>;
    @dagger.hilt.* <methods>;
}
-keepclasseswithmembers class * {
    @dagger.hilt.EntryPointInstall *;
}
# Generated Hilt components & modules must keep their class names for reflection
-keepnames class * implements dagger.hilt.internal.GeneratedComponent { *; }
-keepnames class **Hilt_** { *; }
-keepnames class **_Factory { *; }
-keepnames class **_MembersInjector { *; }
-dontwarn dagger.hilt.**
-dontwarn dagger.internal.**

# ------------------------------------------------------------------------------
# pdfbox-android (+ BouncyCastle optional crypto warnings)
# ------------------------------------------------------------------------------
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.crypto.**

# ------------------------------------------------------------------------------
# zip4j (ZIP/AES/ZIPX header & stream models)
# ------------------------------------------------------------------------------
-keep class net.lingala.zip4j.** { *; }
-dontwarn net.lingala.zip4j.**

# ------------------------------------------------------------------------------
# androidx.exifinterface & OkHttp / Okio
# ------------------------------------------------------------------------------
-keep class androidx.exifinterface.** { *; }
-dontwarn androidx.exifinterface.**
-dontwarn java.nio.channels.Channels

-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.platform.** { *; }
