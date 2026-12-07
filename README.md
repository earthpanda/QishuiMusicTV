# 汽水音乐 TV

Android TV 工程，沿用 HongGuoTV 的 Kotlin、XML、ViewBinding 和 AndroidX Leanback。支持从电视桌面横屏启动，可用遥控器聚焦并打开版本信息。此版本为工程起点，曲库、账号和播放功能待接入。

## 构建

使用支持 Android Gradle Plugin 9.5 的 Android Studio 打开工程根目录。Gradle Wrapper 使用 Gradle 9.6.0，构建需要 JDK 17、Android SDK Platform 37.2 和 Build-Tools 37.0.0。

- 应用 ID 为 `com.earthpanda.qishuimusictv`
- 编译 SDK 为 37.2，目标 SDK 为 37，最低 SDK 为 26（Android 8.0）

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug --no-daemon "-Pkotlin.compiler.execution.strategy=in-process"
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。
