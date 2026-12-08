# AirLook Lite

开源、无广告、纯 Kotlin 实现的 Wi-Fi 可视采耳勺 Android 客户端。零第三方原生 `.so` 依赖，R8 压缩后 Release APK 约 `1.7 MB`。

仓库：[danbao/airlook-lite](https://github.com/danbao/airlook-lite)

## 核心特性

- **纯净精简**：无广告 SDK、无统计埋点、零 `.so` 原生库，纯 AndroidX + Kotlin Coroutines 构建。
- **设备发现与无网 AP 绑定**：支持 BLE 广播自动发现与系统 Wi-Fi 选择；通过 `WifiNetworkSpecifier` 和移除 `NET_CAPABILITY_INTERNET` 的 `NetworkRequest` 将应用与 Socket 绑定至采耳设备热点（默认 `192.168.0.10`，支持手动修改目标 IP）。
- **多传输格式自适配**：同时支持 UDP `8032`（Format 1 / 2 / 3，含单字节反混淆与分片重组）与 TCP `7060`（`BoundaryS..BoundaryE` 帧模式及裸 MJPEG 流）。
- **设备遥测与控制**：UDP `50000` 实时查询电量与续航估算（`0x1017`）、型号（`0x1060`）、固件版本（`0x1002`），支持 LED 补光 PWM 调节（`0x1015` / `0x1016`）。
- **画面浏览与防误触 HUD**：默认显示**原始矩形画面**（`原始画面`），可按需切换**圆形镜**（`圆形镜`）；支持陀螺仪防抖旋转、左右耳镜像、90° 手动旋转、双指缩放与拖拽、HUD 自动隐藏与右上角防误触锁定。
- **拍照、录像与相册**：拍照通过 `MediaStore` 保存至 `DCIM/AirLookLite`；录像使用纯 Android `MediaCodec` + `MediaMuxer` 硬件编码 H.264 MP4 保存至 `Movies/AirLookLite`；内置本地相册支持大图查看、视频播放与删除。

## 硬件兼容性与验证情况

- **已真机验证**：`AIR-ES`（固件版本 `899001`，UDP `8032` Format 1 `640×480` 视频流、电量/型号/固件查询、补光 PWM `0x1016`、原始矩形拍照、H.264 MP4 录像及相册管理）。
- **按协议实现并经本地回环测试覆盖**：UDP `8032` Format 2 / Format 3、TCP `7060`。
- **关于固件升级**：本应用不提供也不支持固件刷写或 OTA 升级（参见 [协议说明](docs/PROTOCOL.md) 中的风险提示）。

## 下载安装与自动发版

- **直接下载安装包**：前往 [GitHub Releases](https://github.com/danbao/airlook-lite/releases) 下载对应版本的 APK 及 `SHA256SUMS.txt`。
- **自动发版工作流**（[release.yml](.github/workflows/release.yml)）：推送 `v*` 标签（例如 `git tag v1.0.0 && git push origin v1.0.0`）或在 Actions 页面手动触发时，自动执行单测、Lint、零 `.so` 校验、`apksigner verify` 签名验证并发布到 GitHub Releases。
- **发布签名策略**：
  - 若在仓库 Secrets 配置了 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`，自动构建并发布固定证书签名的 `airlook-lite-vX.Y.Z-release.apk`（后续版本可直接覆盖升级）；
  - 未配置上述 Secrets 时，自动回退发布可直接安装的 `airlook-lite-vX.Y.Z-debug.apk`。

## 构建与测试

环境要求：JDK 17+、Android SDK（`compileSdk 35`、`minSdk 24`）。

```sh
# 运行 JVM 单元测试（包含协议编解码、分片重组、陀螺仪解算及本地 Socket 回环测试）
./gradlew testDebugUnitTest

# 运行 Android Lint 静态检查
./gradlew lintDebug

# 构建 Debug 与 Release APK
./gradlew assembleDebug assembleRelease

# 真机联调测试（需手机通过 USB 连接且已连上采耳设备 Wi-Fi）
./gradlew connectedDebugAndroidTest
```

Release 产物为未签名包 `app/build/outputs/apk/release/app-release-unsigned.apk`，发布前请使用个人签名证书通过 `apksigner` 或本地 `signingConfigs` 签名（切勿将 keystore 或密码提交到仓库）。

## 项目结构

```text
app/src/main/java/com/airlook/lite/
├── protocol/   UDP 50000 指令、UDP 8032 / TCP 7060 视频流解析、陀螺仪解算
├── network/    BLE 广播扫描与无网 Wi-Fi AP Socket 绑定
├── media/      MediaStore 媒体读写与 MediaCodec Surface H.264 MP4 录像
└── ui/         首页连接、实时预览与控制、本地相册
docs/
└── PROTOCOL.md 局域网与 BLE 通信协议说明
```

- [通信协议说明](docs/PROTOCOL.md)
- [贡献指南](CONTRIBUTING.md)
- [安全与隐私说明](SECURITY.md)
- [开源许可 (MIT)](LICENSE)

## 免责声明

本项目为基于局域网与蓝牙互操作协议的独立开源洁净室实现，与任何硬件厂商或原厂应用无隶属或授权关系。使用可视采耳设备时请严格遵守个人护理安全规范，项目不承担因硬件故障或不当操作引起的任何损失。
