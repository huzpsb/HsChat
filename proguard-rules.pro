# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# 保留应用程序的主入口点
-keep class com.example.myapp.MainActivity {
    *;
}

# 保留所有继承自 AppCompatActivity 的类
-keep public class * extends androidx.appcompat.app.AppCompatActivity {
    *;
}

# 保留 WebView 的 JavaScript 接口类
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# 保留用于反射的类和方法
-keepattributes *Annotation*

# 混淆时移除无用的代码
-dontwarn android.webkit.**
-dontwarn androidx.**

