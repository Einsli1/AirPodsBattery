# AirPodsBattery

在 Android 上查看 AirPods 电量的轻量 App —— Kotlin + Jetpack Compose 单 Activity，BLE 模式无需配对，精确读数需要已连接的耳机和系统支持。

分项显示**左耳 / 右耳 / 充电盒**电量与充电状态，并自动识别型号。

<p align="center">
  <img src="docs/images/battery.png" width="300" alt="AirPods Pro 2 分项电量和 BLE 来源提示">
  <img src="docs/images/popup.png" width="300" alt="AirPods Pro 2 开盖弹窗">
</p>

## 功能

- **开盖弹窗**：检测到开盖后从屏幕底部弹出电量卡片，复刻 iPhone 的效果（造型、电量条、充电闪电、动画、深浅色）
- 左耳 / 右耳 / 充电盒 分项电量
- 充电状态、佩戴状态
- 自动识别型号：AirPods 1/2/3/4、AirPods Pro / Pro 2 / Pro 3、AirPods Max
- 实时刷新（电量变化自动更新）
- 深色 UI，适配手机竖屏

## 环境要求

- Android 8.0（API 26）及以上
- 支持 BLE（蓝牙 4.0+）

## 安装

到 [最新版本](https://github.com/Einsli1/AirPodsBattery/releases/latest) 下载 APK 安装。

首次打开需授予「附近的设备」权限（Android 12+）。

## 使用说明

保持 App 在前台，主卡片和弹窗会标出当前数据来源。

- **AAP · 设备上报**。已配对、名称包含 AirPods 且已连接音频时尝试订阅。收到有效读数后按原值显示，可保留 1 个百分点的变化。部分 Android 系统限制经典蓝牙 L2CAP 接口，无法保证每台手机都能使用。
- **BLE · 每 10% 一档**。开盖或佩戴耳机时扫描附近的 AirPods。显示每档中值，例如 75% 是估算值，满电显示 100%。多副同型号设备在附近时，信号最强的设备不一定是自己的。
- **系统 · 整体电量**。没有可用分项时尝试显示已连接耳机的系统读数，不将其拆成左右耳电量。
- 没有读数时显示 `--`。点击主卡片仍可查看标注为「演示数据」的样例。

### 开盖弹窗

打开耳机盒盖（或把耳机戴上）时，会从屏幕底部弹出电量卡片，外观与交互对齐 iPhone：

- 底部滑出 + 轻微回弹（spring），内容同时有一个「放大落定」的小动画
- 居中显示设备名；下面一排是左耳 / 右耳 / 充电盒的造型图
- 每张图下方是 iOS 电量条 + 百分比，充电时右侧带闪电，电量 ≤ 20% 变红
- 左右耳电量与充电状态相同时合并成「一副耳机」一列，否则分开显示并带 `L` / `R` 徽标
- 跟随系统深浅色：浅色下就是经典的白色玻璃卡片
- 点右上角 ✕ 或卡片外的空白处收起；开盖期间保持显示，合盖后约 8 秒自动消失

**预览**：没带耳机时，点一下主页那张大百分比卡片即可弹出演示数据，直接看效果。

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

- `AudioDevices.kt` 通过 A2DP 和 HEADSET 的 profile proxy 判断音频连接。仅配对不会触发 AAP。
- `AapClient.kt` 尝试使用经典蓝牙 PSM `0x1001`，发送握手和通知订阅，首次等待 10 秒。连接失败不影响 BLE。协议参考 [LibrePods 的 AAP 文档](https://github.com/librepods-org/librepods/blob/main/docs/AAP%20Definitions.md)。
- `BatteryData.kt` 独立解析各来源。BLE 按地址保留最新帧，22 秒过期。优先使用有效 AAP 报告，其次是 BLE 分项，最后是系统整体电量。
- `MainActivity.kt` 请求 1 秒批量扫描，实际回调间隔由系统决定。读取原始 AD 结构中的 Apple 厂商段（小端 `4C 00`），兼容同一包内重复的厂商 ID。
- 运行 `./gradlew :app:testReleaseUnitTest` 检查解析、读数时效和回退逻辑。

### 报文格式（Apple 制造商数据，type `0x07`）

| 偏移 | 含义 |
|------|------|
| 0 | 类型，固定 `0x07` |
| 1 | 长度，`0x19`（25） |
| 2 | 前缀 / 保留 |
| 3–4 | 型号 ID（大端），如 `0x1420` = AirPods Pro 2、`0x0E20` = AirPods Pro |
| 5 | 状态位，`0x20` 指示左右耳字段顺序 |
| 6 | 状态位 `0x20` 置位时低半字节为左耳，否则为右耳 |
| 7 | 低半字节 = 充电盒电量，`0x10` / `0x20` 分别对应低 / 高半字节所指耳机的充电状态，`0x40` 对应盒子 |
| 8 | 开盖计数 |
| 11–26 | 加密部分（无需解析） |

## License

[MIT](LICENSE)
