# Tailscale Lite for Android

一个面向 Android 9 电视盒子的非官方 Tailscale 客户端。打开应用，允许系统的 VPN 请求，然后用手机扫描登录二维码。登录后，应用只显示连接状态、本机名称和 Tailscale 地址，以及退出登录按钮。登录后可关闭界面，VPN 会通过前台服务继续运行；应用会在重启后尝试恢复连接。

**安装：** 在盒子上打开签名的 APK，按系统提示允许从该来源安装。如果已经在用其他 VPN，请先断开；Android 一次只能运行一个 VPN。若盒子会清理后台应用，请在系统设置中给应用放行。强行停止应用后，需要手动打开一次。APK 同时支持 `armeabi-v7a` 和 `arm64-v8a`。

An unofficial Tailscale client for Android 9 TV boxes. Open it, approve Android’s VPN prompt, and scan the QR code with your phone. Once signed in, the single screen shows the connection state, this device’s name and Tailscale IPs, and a Log out button. The foreground VPN continues after closing the screen and attempts to reconnect after boot. Android only supports one active VPN. If the device has vendor-specific background restrictions, whitelist the app; if you force-stop it, open it again to resume.

The release APK contains both ARM ABIs. Its package ID is `com.arkrin.tailscalelite`. The app has no device list, exit-node picker, file sharing, or settings/MDM screens. The native backend is built without Taildrop; the release build strips unused Android UI and resources.

## Build

Use JDK 21, GNU make, and an Android SDK with platforms `android-26` (for gomobile) and `android-37.0`, build-tools `36.0.0` and NDK `23.1.7779620`. Set `JAVA_HOME` and `ANDROID_HOME`. The Makefile uses the pinned upstream Go toolchain.

```sh
# On macOS, use gmake (Homebrew GNU make).
make libtailscale GOMOBILE_TARGET=android/arm,android/arm64
cd android
./gradlew testDebugUnitTest assembleRelease
```

The unsigned release APK is under `android/build/outputs/apk/release/` from the repo root. Sign it with Android SDK `apksigner` and your own keystore before installing.

## Upstream and license

Forked from [tailscale/tailscale-android at b110133](https://github.com/tailscale/tailscale-android/tree/b110133640ceb2b250582c18be9e99bd54bb6b8d). Retains Tailscale’s Go networking backend and Android VPN integration. Copyright Tailscale Inc & AUTHORS; see [LICENSE](LICENSE) (BSD-3-Clause) and [PATENTS](PATENTS).
