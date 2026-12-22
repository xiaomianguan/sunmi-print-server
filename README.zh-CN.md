[English](README.md) | **简体中文**

<p><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="商米打印服务器图标" width="96"></p>

# 商米打印服务器

**包名：** `cc.wuersan008.smprintserver`

这是一款适用于商米 P1（P1N，Android 6.0 / API 23）的 Android 应用，可将终端内置的热敏打印机通过标准蓝牙串口协议（SPP）暴露给**其他**设备，作为 ESC/POS 打印机使用。另一台运行 RawBT、Loyverse POS（“其他型号” → 蓝牙）或任何通用 ESC/POS 应用的手机/平板都可以与 P1 配对并打印，同时本应用会将数据转发给商米内置的打印机服务（`woyou.aidlservice.jiuiv5`）。

界面使用 XML 视图和旧版 Material Design 1 支持库构建（`com.android.support:appcompat-v7:28.0.0`、`design:28.0.0`、`cardview-v7:28.0.0`）。

## 功能

- **蓝牙 SPP 服务器**：广播标准串口协议 UUID `00001101-0000-1000-8000-00805F9B34FB`（服务名 `Sunmi Printer`），最多可同时接受 8 个客户端连接（SumUp 会保持 JavaPOS 主连接打开，同时再打开第二个 socket 进行实时状态轮询，因此需要多连接）。任务在单个执行器上按顺序排队处理。
- **SumUp Business 支持（模拟 Bixolon SPP-R210）**。对 SumUp Business 2.197.0 的逆向分析表明，其 Android 打印机发现机制因品牌而异：
  - Epson 使用 Epson ePOS SDK 自带的发现机制；Star 和 Bixolon 则使用 SumUp 的 Android 蓝牙扫描器，并配合名称/地址白名单。对于 Bixolon，设备名称必须以 `SPP-`、`SRP-`、`STP-`、`SLP-`、`BK3-`、`BK5-`、`XM7-`、`FEC-`、`SMB` 或 `BIXOLON` 开头。
  - 连接后，SumUp 的 Bixolon JavaPOS 驱动会通过 `GS I C`（型号）、`GS I E`（代码页）和 `GS ( E 2 0 4 'P'`（蓝牙模块信息）校验打印机，发送 256 字节的 Bixolon 安全数据块，启用 ASB（`GS a 1`），并在第二个 RFCOMM socket 上轮询 `DLE EOT 2/4`。图像以 Bixolon `BS C R` RLE 块的形式发送。
  - 开启 **SumUp / Bixolon 打印机模式**（默认开启）后，应用会将适配器广播为 `SPP-R210`，以 SPP-R210 的身份应答握手（`_SPP-R210`、`_PC858`、`_BIXOLON`），丢弃安全数据块，将 Bixolon RLE 图像转换为 `GS v 0`，并响应并发的状态探测 socket。关闭该开关可随时恢复之前的蓝牙名称。
- **ESC/POS 前端（`EscPosProcessor`）**：保护商米解析器免受实际客户端各种指令的干扰：
  - 将输入拆分为完整命令，并流式处理大任务而不破坏命令；
  - 自行应答状态查询：`DLE EOT 1..4`、`GS r 1/2`、`GS I n`、`GS ( H`、`ESC u/v`、`GS a` 自动状态、`GS g 2`；
  - 规范化代码页（收到 `ESC t` 时自动发送 `FS .`，确保商米真正切换到单字节模式）和 UTF-8 模式（`FS C 8/0xFF`、RawBT 的 `ESC GS t`、`ESC 9`、`FS ( C`）；
  - 丢弃或转换商米不理解的命令（页模式、打印颜色、旋转、下载字体、蜂鸣器、钱箱等），避免参数字节被当作乱码打印；
  - 将 `ESC i/m` 切纸转换为 `GS V`，将 `GS l` 转换为 `GS L`；
  - 将 `GS ( L` / `GS 8 L` 光栅图形（功能 112 + 50）以及 `GS *`/`GS /` 下载位图转换为商米服务可识别的 `GS v 0` 光栅图。
- **可被发现状态**
  - 无 root：通过反射调用隐藏但仅需普通权限的 `BluetoothAdapter.setScanMode(23, 0)` 和 `setDiscoverableTimeout(0)`（在 P1 的 Android 6 ROM 上有效），使终端在服务器运行期间保持可被发现。若被拦截，则退回到系统的“允许被发现”对话框。
  - Root 模式：root 助手也会请求可被发现状态。
- **配对**
  - 无 root：使用 P1 上正常的系统配对对话框（点击**配对**）。
  - Root 模式：自动确认 “Just Works”/数字比较 SSP 请求（变体 2 和 3）。在 P1 守护进程上确认是同步的；仅当蓝牙协议栈接受时，才通过 `abortBroadcast()` 抑制系统配对对话框，否则会将其作为后备显示（通用 su 路径始终保留该对话框可见）。
    注意：此 ROM 的 `IBluetooth` 在事务 35 处插入了一个厂商 `setPasskeyEx`，因此 `setPairingConfirmation` 是事务 **36**。配对接收器使用 `goAsync()`，使守护进程往返在后台线程执行，同时保持有序广播挂起；只有协议栈返回 `true` 时才中止广播，否则显示系统设置配对对话框。
- **前台服务**：带有常驻通知（显示状态 + 停止操作）、部分唤醒锁，支持开机启动 / 重启后恢复以及应用更新后恢复（`BOOT_COMPLETED`、`MY_PACKAGE_REPLACED`）。
- **Material 1 界面**：深橙色主色 / 青绿色强调色；MD1 加高应用栏（128dp，标题以 24sp 底部对齐，通过单个 `CollapsingToolbarLayout` 标题平滑收缩到 56dp 工具栏中的 20sp 标题）；服务器启用时顶栏为绿色、停止时为红色，并带有从 FAB 处向外扩散的圆形揭幕颜色过渡；卡片位于顶栏下方；启动/停止 FAB 跨在顶栏与内容交界处（通过设计支持库的 `FloatingActionButton.Behavior` 锚定到应用栏，折叠时沿边界移动，并在应用栏收起时自动隐藏）；开关、扁平按钮、Snackbar、等宽字体活动日志环形缓冲区（支持复制/清除日志）、测试小票按钮以及旧版启动器图标。
- **简体中文本地化 + 应用内语言切换**：界面最下方的卡片提供**跟随系统**（默认）、**English** 和 **简体中文**。跟随系统在设备语言为中文时使用简体中文，在其他语言下回退到英文。所选语言会被持久保存，并应用于整个界面、状态行、活动日志、打印机状态名称、通知以及语言卡片本身；切换语言时会在原地重建 Activity。简体中文资源位于 `app/src/main/res/values-zh-rCN/strings.xml`，英文位于 `values/strings.xml`。
- 显示真实的适配器地址（读取 `Settings.Secure` 中的 `bluetooth_address`，因为 `BluetoothAdapter.getAddress()` 在 Android 6 上对应用返回 `02:00:00:00:00:00`）、打印机型号/序列号/固件/服务版本以及实时计数器。

## Root 与无 root 模式

| 功能 | 无 root | 开启 Root 增强 |
|---|---|---|
| SPP 打印服务器 | 支持 | 支持 |
| 转发到内置打印机 | 支持 | 支持 |
| 状态应答 / ESC/POS 过滤 | 支持 | 支持 |
| 无限期可被发现 | 支持（P1 ROM 隐藏 API）；否则为 5 分钟对话框 | 支持（助手） |
| 自动确认配对对话框 | 不支持（在 P1 上点击配对） | 支持（变体 2 和 3） |
| 开机启动 / 前台服务 | 支持 | 支持 |

Root 增强功能是可选的（默认关闭）。`RootFeatures` 实现了两种 root 途径：

1. **P1 root 守护进程路径（本设备使用）。** P1 现有的 root 载荷在 `127.0.0.1:34567` 上暴露了无需认证的 root 命令守护进程。应用通过 `toybox dd` 将 `assets/libsmprintroot.so` 部署到 `/data/local/libsmprintroot.so`，以 `LD_PRELOAD` 启动它（system_server 域，uid 0），本地守护进程在 `127.0.0.1:34570` 上监听，并使用每次探测随机的 token。它通过原始 `/dev/binder` 事务注册 `IBluetoothManager` 回调以获取 `IBluetooth`，然后以 uid 0 调用 `setScanMode(23, 0)` 和 `BluetoothDevice.setPairingConfirmation(true)`。
2. **通用 su 路径（Magisk / SuperSU）。** 在 `PATH` 和常见路径中查找 `su`，检查 `su -c id`，然后通过 `app_process` 从 APK 运行 `RootHelper`，执行 `discoverable` 和 `confirm <mac> <variant>`。

如果两种路径都不可用，应用会在 root 状态行中报告，并继续以无 root 模式运行。

## 构建

前置条件：JDK 17–24（Gradle 8.14.3 不支持 JDK 25）、Android SDK（含 platform/build-tools），以及用于原生 root 助手的 NDK。生成的原生助手（`app/src/main/assets/libsmprintroot.so`）不纳入版本库，因此在全新检出后请先运行一次 `native/build.sh` 再构建 APK。

```sh
./build.sh                    # 发布版 APK（使用调试密钥签名）
./build.sh assembleDebug      # 调试版 APK
native/build.sh               # 重新构建 libsmprintroot.so 到 app/src/main/assets
```

输出：

- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/apk/debug/app-debug.apk`

安装：

`adb install -r app/build/outputs/apk/release/app-release.apk`

## 使用方法

1. 打开 **商米打印服务器** 并点击圆形启动按钮。终端会变为可被发现并开始在 SPP 上监听。
2. 在另一台手机/平板上，与应用中显示的 P1 蓝牙名称配对。开启 **SumUp / Bixolon 打印机模式**（默认）时该名称为 `SPP-R210`；关闭该选项可恢复之前的名称（通常为 `Sunmi P1`）。如果 P1 上出现配对对话框，请点击**配对**（或先开启 **Root 增强功能** 自动确认）。
3. **RawBT：** 添加蓝牙打印机 / 选择已配对的 P1 设备（默认为 `SPP-R210`）并打印。通用 ESC/POS 驱动即可使用；图像通过 `GS v 0`、`ESC *`、`GS ( L` 或 `GS *`/`GS /` 支持。
4. **Loyverse POS：** 设置 → 打印机 → + → **其他型号** → 接口 **蓝牙** → 搜索 → 选择 P1 → 纸宽 58 mm → 打印测试。
5. **SumUp Business（Android）：** 保持 **SumUp / Bixolon 打印机模式** 开启（默认）。终端会以 `SPP-R210` 广播；在 SumUp 中打开 打印机 → 添加打印机 → 蓝牙，选择 `SPP-R210`。提示时进行配对（root 模式下 P1 配对接收器会自动确认）。随后 SumUp 的 Bixolon 驱动即可通过模拟的 SPP-R210 打印文本和图像。
6. 内置的 **打印测试小票** 按钮会通过相同的 ESC/POS 过滤器打印一张示例小票（文本、二维码、Code 128 条码、切纸），无需蓝牙。

## 注意事项 / 限制

- P1 没有钱箱接口；钱箱指令会被消费并记录到日志。
- 状态应答反映的是商米打印机服务的状态（每 2 秒以及任务后轮询），而不是每个任务的 MCU 完成情况；正常应答对 `DLE EOT` 使用 Epson 实时状态骨架 `0x12`。
- 可以同时连接多个蓝牙客户端；这是 SumUp 的 Bixolon 状态探测所需要的。活动界面显示最近连接的客户端。
- SumUp 模式通过标准 ESC/POS 模拟 Bixolon SPP-R210，而不是 Star/Epson 模拟。由于真实 SPP-R210 不报告 Unicode 模式，SumUp 的 Bixolon 驱动会使用代码页 PC858 编码文本（通过 `ESC t 19` 选择）；ASCII、`£` 和 `€` 可正常使用，其他文字可能像真实打印机一样被驱动替换。
- 商米 `sendRAWData()` 支持的命令是 Epson ESC/POS 的子集；不在该子集中的命令会被丢弃或在可行时转换（参见 `EscPosProcessor`）。
- P1 root 守护进程路径依赖本设备现有的 root 载荷（端口 34567），仅在开启 **Root 增强功能** 时启用。正常打印无需 root。
- RFCOMM 监听创建/SDP 注册、可被发现、打印机转发、状态应答、开机恢复、蓝牙开关恢复、SumUp/Bixolon 握手模拟（已通过字节级测试工具覆盖 `GS I`、`GS ( E`、安全数据块丢弃、`DLE EOT` 和 RLE 图像转换）以及 P1 root binder 路径均已在连接的 P1 上验证。此环境中没有第二台真实蓝牙设备，因此从第二台手机通过无线方式进行 RawBT/Loyverse/SumUp 的端到端配对/RFCOMM 仍需现场快速验证。

## 目录结构

```
app/src/main/java/cc/wuersan008/smprintserver/
  MainActivity.java            Material 1 界面（AppCompatActivity + XML 视图）
  PrintServerService.java      前台服务、通知、唤醒锁
  ServerEngine.java            进程级状态、蓝牙接收器、配对接收器、组件连接
  BluetoothSppServer.java      RFCOMM 监听 + 客户端线程（世代安全）
  EscPosProcessor.java         流式 ESC/POS 过滤器 + 状态应答（纯 Java）
  SunmiPrinterClient.java      woyou.aidlservice.jiuiv5 的原始 Binder 客户端
  RootFeatures.java            可选 root 探测 + 通用 su / P1 守护进程桥接
  RootHelper.java              app_process 入口，用于通用 su 路径
  Prefs.java, AppLocale.java, LogStore.java, BootReceiver.java, NotificationChannels.java
native/smprintroot.c           P1 root 守护进程（原始 binder，LD_PRELOAD 构造函数）
app/src/main/assets/libsmprintroot.so   构建好的原生助手（由 native/build.sh 生成，不纳入版本库）
app/src/main/res/values/strings.xml     英文界面字符串
app/src/main/res/values-zh-rCN/strings.xml   简体中文界面字符串
```

## 许可证

MIT © 523008.cc。参见 [LICENSE](LICENSE)。
