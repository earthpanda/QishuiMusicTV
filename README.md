# 汽水音乐 TV

Android TV 工程，使用 Kotlin 和 AndroidX Leanback。当前提供听歌模式、推荐歌单、排行榜、新歌榜、歌手和搜索入口，内容来自汽水音乐接口；不接入其他平台。列表使用 Leanback RecyclerView，场景图标优先匹配本地资源，新场景显示通用音乐图标。

当前版本可读取公开榜单、听歌模式和推荐歌单，并尝试播放汽水公开接口返回的音频；用户登录、会员整曲及 MV 尚未完成。搜索和播放可用性受上游接口、曲目权益及网络影响。歌手入口目前基于热歌榜返回的歌手，点击后读取独立的歌手歌曲接口，不代表完整歌手目录。

播放使用 `PlaybackSDK`。应用构建会先通过 SDK 自己的 Gradle Wrapper 增量构建同级 `../PlaybackSDK`，再使用对应构建变体的 AAR，确保带入当前源码；音乐页面创建播放器时显式关闭视频输出。接口返回的试听时长、曲目权益及音频格式取决于上游。场景图标来自 SodaM，来源与上游声明见 [第三方说明](third-party/SodaM/README.md)。

## 构建

使用支持 Android Gradle Plugin 9.5 的 Android Studio 打开工程根目录。Gradle Wrapper 使用 Gradle 9.6.0，构建需要 JDK 17、Android SDK Platform 37.2 和 Build-Tools 37.0.0。

- 应用 ID 为 `com.earthpanda.qishuimusictv`
- 编译 SDK 为 37.2，目标 SDK 为 37，最低 SDK 为 26（Android 8.0）

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug --no-daemon "-Pkotlin.compiler.execution.strategy=in-process"
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 界面尺寸

界面以 1920×1080 为参考画面，对应 `design-config.properties` 中的 1280×720 设计点。横屏按可用高度等比换算，布局和文字统一使用 pt；系统屏幕密度保持原值。调整基准后需要重新构建，并检查不同宽高比和焦点导航。
