# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.

# For more details, see
#   https://developer.android.com/studio/build/shrink-code.html

# If you are using Jetpack, keep the following:
-keep class androidx.** { *; }

# Keep Material Components
-keep class com.google.android.material.** { *; }

# Keep ADB and scrcpy classes
-keep class com.example.scrcpyviewer.** { *; }

# Keep MediaCodec classes
-keep class android.media.MediaCodec { *; }
-keep class android.media.MediaFormat { *; }

# Keep WebView and JavaScript interfaces if needed
# -keep class com.example.scrcpyviewer.web.** { *; }

-dontwarn androidx.**
-dontwarn com.google.android.material.**