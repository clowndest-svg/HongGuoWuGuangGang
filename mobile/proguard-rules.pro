-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn javax.mail.**
-dontwarn javax.activation.**

# Media3 通过反射创建视频特效处理器和视频图工厂。
-keep class androidx.media3.effect.DefaultVideoFrameProcessor$Factory { *; }
-keep class androidx.media3.effect.DefaultVideoFrameProcessor$Factory$Builder { *; }
-keep class androidx.media3.effect.SingleInputVideoGraph$Factory { *; }
-keep class androidx.media3.effect.PreviewingSingleInputVideoGraph$Factory { *; }
-keep class androidx.media3.common.VideoFrameProcessor$Factory { *; }
-keep class androidx.media3.common.PreviewingVideoGraph$Factory { *; }
-keep class com.hongguotv.mobile.MobileFrameModePlayerView { public <init>(...); }
