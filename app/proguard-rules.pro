# Safe keep rules if minifyEnabled is turned on in the future
-keep class com.usman.uspdfreader.** { *; }
-keep class com.tom_roush.** { *; }
-dontwarn com.tom_roush.**
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn okhttp3.**
-dontwarn okio.**
