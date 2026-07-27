# wireguard-go is reached through JNI; keep the bridge classes intact.
-keep class com.wireguard.android.backend.** { *; }
-keep class com.wireguard.crypto.** { *; }
