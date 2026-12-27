-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# App entry points, WorkManager Worker, Room DB/DAO/Entities, and ViewModel
-keep class com.example.VeloApp { *; }
-keep class com.example.MainActivity { *; }
-keep class com.example.worker.** { *; }
-keep class com.example.data.local.** { *; }
-keep class com.example.ui.MainViewModel** { *; }

# NewPipeExtractor & Rhino JS engine
-keep class org.schabi.newpipe.extractor.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.** { *; }
-keep class com.grack.nanojson.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.protobuf.** { *; }

# Desktop/JVM-only APIs referenced optionally by Rhino (absent on Android)
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
-dontwarn org.mozilla.javascript.**
-dontwarn org.mozilla.classfile.**
-dontwarn org.schabi.newpipe.extractor.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**

# Media3 muxer
-dontwarn androidx.media3.**

# youtubedl-android (library only — no ffmpeg, no aria2c) + Apache Compress
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**
-keep class org.apache.commons.compress.archivers.zip.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**

# Additional protocol & archive libraries (v8.6.0)
-keep class org.libtorrent4j.** { *; }
-dontwarn org.libtorrent4j.**
-keep class net.schmizz.** { *; }
-keep class com.hierynomus.** { *; }
-dontwarn net.schmizz.**
-dontwarn com.hierynomus.**
-dontwarn org.bouncycastle.**
-dontwarn org.apache.commons.net.**
-dontwarn com.github.junrar.**
-dontwarn org.slf4j.**
