# R8 rules for the release build.
# kotlinx.serialization, Compose and Conscrypt ship their own consumer rules.

# libadb: small, and it loads the Conscrypt provider and TLS helpers by name.
-keep class io.github.muntashirakon.adb.** { *; }

# Conscrypt: JNI calls back into these classes by name (its own rules keep them too).
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

# BouncyCastle: used only to build Q2I's self-signed certificate and by libadb's pairing code.
# Everything is referenced directly, so R8 may shrink it; it must not rename classes that
# BouncyCastle looks up by name for algorithm names and OIDs.
-keepnames class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# Readable stack traces in logs.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
