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
