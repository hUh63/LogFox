-keepattributes SourceFile,LineNumberTable
# -renamesourcefileattribute SourceFile

-keepclassmembers,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}

-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule {
 <init>(...);
}
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** {
  **[] $VALUES;
  public *;
}
-keep class com.bumptech.glide.load.data.ParcelFileDescriptorRewinder$InternalRewinder {
  *** rewind();
}

-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-keepattributes Signature

# ---- Native hot paths (core/nativelib, crate native/logfox-native) ---------------------------
# The JNI symbol a Java method resolves to is derived from its *class* and *method* name
# (Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScan). Renaming either one - or letting
# R8 drop a method it thinks nobody calls, since the caller is in native code - turns the lookup
# into a NoSuchMethodError at the first call, so both names and the object itself are kept. The
# high level members stay visible as well: they are the api every Kotlin caller uses.
-keep class com.f0x1d.logfox.nativebridge.LogFoxNative {
    <methods>;
    <fields>;
}
-keep class com.f0x1d.logfox.nativebridge.LogFoxNative$* { <methods>; <fields>; }
# The library is loaded through System.loadLibrary("logfox_native"); nothing to keep for it, but
# the JNI glue in the crate looks the class up by name only when it needs to, so no warnings.
-dontwarn com.f0x1d.logfox.nativebridge.**

-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

# ---- Wireless ADB (kadb) -------------------------------------------------------------------
# kadb loads the TLSv1.3 provider by name (org.conscrypt.OpenSSLProvider on Android) and uses
# HiddenApiBypass on API < 29; the pairing handshake runs through spake2-java and BouncyCastle.
# All of them are reached reflectively / through provider lookups, which R8 cannot see.
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class com.flyfish233.crypto.** { *; }
-dontwarn com.flyfish233.crypto.**
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**
-keep class com.flyfishxu.kadb.** { *; }
-dontwarn com.flyfishxu.kadb.**
# javax.security.auth.Destroyable is not on every Android release
-dontwarn javax.security.auth.**

# Release builds only plant a Warn/Error Timber tree, so verbose/debug calls do nothing.
# Letting R8 drop them also drops the string concatenation that built their arguments, which
# matters on the logcat hot path of a log viewer.
-assumenosideeffects class timber.log.Timber {
    public static void v(...);
    public static void d(...);
}
