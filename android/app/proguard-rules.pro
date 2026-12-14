# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.roanyromano.rifflab.data.** { *** Companion; *; }
-keep,includedescriptorclasses class com.roanyromano.rifflab.data.**$$serializer { *; }
# WebView JS bridge
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
