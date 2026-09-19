# AirPodsBattery

在 Android 上查看 AirPods 电量的轻量 App —— Kotlin + Jetpack Compose 单 Activity，无第三方依赖，无需配对、无需 root。

分项显示**左耳 / 右耳 / 充电盒**电量与充电状态，并自动识别型号。

<p align="center">
  <img src="screenshot.png" width="320" alt="AirPodsBattery 截图">
</p>

## 功能

- 左耳 / 右耳 / 充电盒 分项电量
- 充电状态、佩戴状态
- 自动识别型号：AirPods 1/2/3/4、AirPods Pro / Pro 2 / Pro 3、AirPods Max
- 实时刷新（电量变化自动更新）
- 深色 UI，适配手机竖屏

## 环境要求

- Android 8.0（API 26）及以上
- 支持 BLE（蓝牙 4.0+）

## 安装

到 [Releases](../../releases) 下载最新 APK 安装。

首次打开需授予「附近的设备」权限（Android 12+）。

## 使用说明

- 电量来自 AirPods 的 BLE「靠近配对」广播（Apple 制造商数据 type `0x07`）。
- **合盖放在充电盒里时，耳机只发 Find My 广播、不发 `0x07` 电量广播**；请开盖或佩戴后再查看。
- 电量按 10% 一档上报，显示为区间中值（与 iOS 显示习惯一致）。
- 部分新固件会把电量字段置为未知值，此时只能识别到设备、读不到电量。

## 自行编译

```bash
./gradlew assembleDebug      # debug 包
./gradlew assembleRelease    # release 包
```

release 签名从项目根目录的 `keystore.properties` 读取（该文件已 gitignore，不会进仓库）：

```properties
storeFile=airpodsbattery-release.jks
storePassword=******
keyAlias=airpodsbattery
keyPassword=******
```

`keystore.properties` 不存在时，release 会自动回退到 debug 签名，保证 clone 下来就能直接编译。

## 技术要点

如果要在自己的项目里复现，下面几条是关键（实现见 `MainActivity.kt`）：

1. **必须走批量扫描通道**：`ScanSettings.setReportDelay(...) > 0`，结果从
   `onBatchScanResults()` 回调返回。
   部分 ROM（实测 Xiaomi HyperOS）会把 AirPods 的 `0x07` 电量帧从**普通扫描通道**里剥离，
   只有**批量通道**能拿到完整帧 —— 这是最常见的「别的 App 能读、我的读不到」的原因。
2. **用 `ScanRecord.getBytes()` 的原始字节自己遍历 AD 结构**，不要只用
   `manufacturerSpecificData`：它是 `SparseArray`，同一 company ID 只保留最后一条，
   `0x07` 会被同一个包里的 `0x12`（Find My）覆盖掉。
3. `ScanFilter` 按 Apple 厂商数据（`0x004C`）过滤，可大幅降低结果量。
4. 电量 nibble → 百分比：`0..9` → `n*10+5`，`10` → `100`。

### 报文格式（Apple 制造商数据，type `0x07`）

| 偏移 | 含义 |
|------|------|
| 0 | 类型，固定 `0x07` |
| 1 | 长度，`0x19`（25） |
| 2 | 前缀 / 保留 |
| 3–4 | 型号 ID（大端），如 `0x1420` = AirPods Pro 2、`0x0E20` = AirPods Pro |
| 5 | 状态位：`0x20` 主耳机为左耳、`0x02` 主耳机佩戴中、`0x08` 副耳机佩戴中 |
| 6 | 高半字节 = 主耳机电量，低半字节 = 副耳机电量 |
| 7 | 低半字节 = 充电盒电量，高半字节 = 充电标志（bit0 右 / bit1 左 / bit2 盒） |
| 8 | 开盖计数 |
| 11–26 | 加密部分（无需解析） |

### 已验证不可用的路径

在同一台 HyperOS 设备上实测，以下方案都拿不到 AirPods 电量，不必再试：

| 方案 | 结果 |
|------|------|
| `BluetoothDevice.getBatteryLevel()`（反射） | 恒为 `-1` |
| `BATTERY_LEVEL_CHANGED` 隐藏广播 | 不下发给第三方 App |
| `BluetoothManager.getConnectedDevices()` | 返回空列表 |
| 主动 GATT 连接读 `0x180F` | AirPods 不暴露该标准电池服务 |
| `setLegacy(false)` + 扩展广播 | 第三方收不到任何 extended adv |

## License

[MIT](LICENSE)
