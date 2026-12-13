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
-keep class org.mozilla.classfile.ClassFileWriter { *; }
-keep class com.grack.nanojson.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn org.mozilla.javascript.tools.**
-dontwarn org.schabi.newpipe.extractor.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
