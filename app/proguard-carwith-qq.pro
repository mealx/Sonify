# CarWith Q音伪装通道与 Binder（仅 carwithQq 变体加载）
-keep class yos.music.player.car.** { *; }

# 屏蔽 Media3 自动向 MediaSessionCompat 推送队列（QPlayLegacyQueueBlocker 反射字段保护）
-keepclassmembers class androidx.media3.session.MediaSession {
    androidx.media3.session.MediaSessionImpl impl;
}
-keepclassmembers class androidx.media3.session.MediaSessionImpl {
    androidx.media3.session.MediaSessionLegacyStub sessionLegacyStub;
}
-keepclassmembers class androidx.media3.session.MediaSessionLegacyStub {
    androidx.media3.session.legacy.MediaSessionCompat sessionCompat;
}
# Media3 1.4.0 vendored MediaSessionCompat 的字段叫 mImpl（不是 impl）。
# 之前只 keep 了不存在的 impl，R8 把 mImpl 改名了 → 反射找不到 → 代理从未装上。
-keepclassmembers class androidx.media3.session.legacy.MediaSessionCompat {
    *;
}
# 摘除 MEDIA_URI 时用到 getBundle()（编译期引用）与 Bundle 构造器（反射）；
# keep 住成员名，避免 R8 改名后反射路径失效。
-keep class androidx.media3.session.legacy.MediaMetadataCompat { *; }
-keep interface androidx.media3.session.legacy.MediaSessionCompat$MediaSessionImpl { *; }
