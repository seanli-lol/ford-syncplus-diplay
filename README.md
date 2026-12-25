# Ford SYNC+ DiPlay — 福特 SYNC+ 车机 CarPlay 增强补丁集

面向**福特 SYNC+ 车机（i.MX8Q / Android 8.1 / API 27）**的 `DiPlay`（基于 `0.2.22-ford.107` 基线）功能增强与兼容补丁工程，当前发布版本为 **`v0.1.0`**（内部构建 `0.2.22-ford.107-autobt15` / `versionCode=271`）。

> 本仓库仅保存补丁源码、编译桩、单元测试、验证脚本与分析文档；成品 APK 请前往 [GitHub Releases](https://github.com/seanli-lol/ford-syncplus-diplay/releases) 下载。所有二进制安装包、反编译产物、车机刷机包及签名/MFi 密钥均已通过 [`.gitignore`](.gitignore) 排除，不纳入版本控制。

---

## 核心功能一览

### 1. 多模式 CarPlay 连接（无线 / 有线 / 自动）
内置连接策略管理（`FordConnectionPolicy`），可在设置中按需切换以下三种模式：

- **无线模式（推荐）**
  - 上车自动通过 Wi-Fi + 蓝牙连接无线 CarPlay，无需插拔数据线。
  - **网络硬件建议**：SYNC+ 原车 Wi-Fi 频段及热点稳定性有限，**使用无线模式强烈建议购买一个支持 5GHz Wi-Fi 的行车记录仪（带 5GHz 热点）或车载 5GHz 无线路由器**，将车机与 iPhone 接入同一 5GHz 局域网，可显著降低投屏延迟、提升帧率稳定性并避免 2.4GHz 干扰断流。
  - 切换为纯「无线」模式后，系统会自动禁用 USB 接入广播别名组件（`CarPlayUsbAttachAlias`）并忽略 USB 插入事件，防止插线仅给手机充电时误弹有线连接或抢占无线会话。
- **有线 USB 模式**
  - 通过支持数据传输的 Lightning / USB-C 数据线直连车机 USB 数据口（基于 USB NCM 链路），即插即连、零无线干扰、延迟最低且同步给手机充电。
  - 切换为纯「USB」模式后，会自动拦截蓝牙无线自动连接，避免无线与有线反复抢连。
- **自动模式（默认）**
  - 智能兼顾有线与无线，且**有线 USB 优先级更高**：检测到 Apple USB 设备接入时优先使用有线连接；未插线时自动走无线连接。

### 2. 自动切换 SYNC+ 蓝牙音源与防“秒停”自愈
- **进 CarPlay 自动切音源**：进入 CarPlay 前台时自动查询车机当前音源，若不在蓝牙音乐，自动向 `com.baidu.car.radio` 发送 SYNC+ 原生蓝牙音源切换指令，并在切换后自动拉回 CarPlay 前台（内置防抖与重试保护）。
- **蓝牙音乐“秒停”自动自愈**：针对 SYNC+ 车机偶发蓝牙音乐起播后 1.6 秒内自动暂停的痛点，自动识别并重发蓝牙音频焦点恢复指令。

### 3. 自动日夜模式（解决 SYNC+ 恒定深色问题）
- SYNC+（Android 8.1）将系统 `Configuration.uiMode` 恒定锁定为 `UI_MODE_NIGHT_YES`，导致 CarPlay 无法自动切换白天/黑夜界面。
- 本工程提供三级决策机制并每 60 秒自动巡检切换：
  1. **iPhone 外观同步（可选，HTTP `:19471`）**：通过局域网接口实时跟随 iPhone 当前深/浅色模式。
  2. **GPS 天文日出日落（默认免配置即用）**：内置 NOAA 天文算法按当前经纬度自动计算每日日出/日落时间，并做 `0.1°` 位置缓存（地库启动同样准确可用）。
  3. **固定时段兜底**：首次无定位缓存时默认按 `06:30–18:30` 日间、`18:30–06:30` 夜间自动切换。

### 4. 通话防切屏守卫（保留车机蓝牙 HFP 音频）
- 蜂窝电话或微信语音通话期间，**完整保留车机原生蓝牙 HFP 通话音频与车内麦克风**，同时自动拦截 SYNC+ 强制弹出的原生蓝牙电话全屏界面并迅速拉回 CarPlay，确保导航画面不被遮挡。
- **安全界面绝对放行**：显式放行倒车影像、360 全景、空调控制、车机桌面、语音助手、系统音量条、设置等关键界面，绝不干扰行车安全操作。

### 5. 可交互悬浮圆点（快捷切屏 / 音源修复 / 应用面板）
- 支持全屏自由拖拽并记忆位置，闲置 3 秒后自动半透明弱化，不遮挡 CarPlay 视野。
- **单击智能操作**：
  - 在车机其他应用界面单击 → 一键返回 CarPlay / DiPlay；
  - 在 CarPlay 界面内单击 → 若当前车机音源不在蓝牙音乐，一键切换至蓝牙音乐。
- **长按（1.5 秒）呼出毛玻璃快捷菜单**：
  - 快速启动自定义车机应用（支持点击「添加」自由增选、长按已有图标移除）；
  - 内置「卸载」快捷入口与「返回」按钮（配合无障碍服务实现全局返回）。

### 6. 全液晶仪表导航投屏（福特基线能力）
- 继承福特定制基线的 `FordHudGateway` / `BaiduClusterOutput` 能力，可将 CarPlay 中的导航（高德地图、百度地图、Apple 地图等）转向箭头、剩余距离与路名推送至 SYNC+ 全液晶仪表卡片（`com.baidu.xiaoduos.instrumentcluster`），并支持与原车导航协作释放端口。

### 7. 解码器预热协调与车机辅助工具
- **解码器预热防冲突（`FordWarmPoolCoordinator`）**：串行化 `VideoDecoderWarmPool` 的预热、接管与回收，避免 SYNC+（i.MX8Q）屏幕尺寸动态变化时多个 `MediaCodec` 竞争同一 `Surface` 引发黑屏或崩溃。
- **车机应用卸载器（`AppUninstallerActivity`）**：可在 SYNC+ 受限系统环境下搜索并卸载第三方应用，附带诊断日志记录。
- **统一诊断报告**：在 DiPlay「设置 → 诊断报告」中集中输出蓝牙音源、连接策略、悬浮圆点、通话守卫、日夜模式、仪表投屏与卸载器运行日志，便于排查实车问题。

---

## 安装与使用指南

### 1. 安装方法
1. 前往 [GitHub Releases](https://github.com/seanli-lol/ford-syncplus-diplay/releases) 下载最新版本（如 `ford-syncplus-diplay-v0.1.0.apk`），可选校验 `.sha256`。
2. 将 APK 拷贝至 U 盘（FAT32 / exFAT 均可），插入车机 USB 口通过文件管理器直接安装（与 `diplay-0.2.22-ford.107` 同包名同签名，可直接覆盖升级）；或通过 `adb install -r` 安装。
3. 首次使用建议按需授予以下权限：
   - **悬浮窗权限（显示在其他应用上层）**：用于显示悬浮圆点。
   - **无障碍服务**：用于通话防切屏守卫及悬浮菜单全局返回。
   - **定位权限**：用于 GPS 天文日出日落自动日夜模式。

### 2. 连接方式选择建议
- **日常通勤（追求无感上车）**：推荐在 DiPlay 设置中选 **无线模式** 或 **自动模式**，并搭配 **支持 5GHz Wi-Fi 的行车记录仪或车载路由器**，将车机和 iPhone 均连到该 5GHz Wi-Fi，获得稳定流畅的无线体验。
- **长途自驾（边导航边快充 / 追求极致零延迟）**：在 DiPlay 设置中选 **有线 USB 模式** 或 **自动模式**，使用数据线直连车机 USB 数据口即可。

### 3. 自动日夜模式配置（`FordNightMode`）

#### 方式 A：免手机配置（默认即用）
- **DiPlay 设置**：应用外观 = `自动`，CarPlay 日夜模式 = `跟随 Android 系统`
- **CarPlay 内设置**：外观 = `自动`
- 车机将根据 GPS 位置自动计算当地天文日出/日落时间（并持久化缓存，地库启动可用）；首次无定位时按 `06:30–18:30` 日间兜底。

#### 方式 B：联动 iPhone 当前深/浅色外观（可选，无线 CarPlay）
`FordNightMode` 仅在局域网/私网监听端口 **`19471`**：
- `GET /night?appearance=深色|浅色|Dark|Light|auto`（同时支持 `/dark`、`/light`、`/auto`、`/status`）

在 iPhone「快捷指令 → 自动化」中新建 **CarPlay 车载 → 连接时（立即运行）**，按顺序添加 3 个动作：
1. **获取网络详细信息** → 选择 **路由器**
2. **获取设备详细信息** → 选择 **当前外观**
3. **获取 URL 内容** → `http://[网络详细信息]:19471/night?appearance=[设备详细信息]`

*(可选)* 如需行车途中跨日落时按手机设置同步，可再加两条「特定时间 → 日落时 / 日出时」自动化执行同样动作。

---

## 核心补丁模块（源码索引）

所有补丁源码位于 [`work/build/ford-autobt/java_src/com/shilapi/xcertplay/`](work/build/ford-autobt/java_src/com/shilapi/xcertplay/)：

| 模块 | 文件 | 作用 |
|---|---|---|
| **连接模式策略** | `FordConnectionPolicy.java` | 按设置的连接模式（无线 / USB / 自动）动态启停 USB 接入别名组件，裁决有线/无线连接优先级与自动连接行为。 |
| **自动蓝牙音源** | `FordBtAudioSwitcher.java` | 进入 CarPlay 时自动向 `com.baidu.car.radio` 发送 SYNC+ 蓝牙音源切换指令并在切换后返回前台，支持瞬时暂停自愈与防抖。 |
| **自动日夜模式** | `FordNightMode.java`<br>`FordNightModeLogic.java` | 解决 SYNC+ Android 8.1 恒定锁定深色模式问题。按 `手机推送 (HTTP :19471)` → `GPS 天文日出日落 (NOAA + 0.1° 缓存)` → `时钟兜底 (18:30–06:30)` 决策，每 60 秒自动巡检切换。 |
| **通话防切屏守卫** | `FordCallScreenGuard.java`<br>`FordCallScreenGuardLogic.java` | 蜂窝/微信语音通话期间保留车机蓝牙 HFP 通话音频，同时拦截 SYNC+ 原生蓝牙电话弹屏并拉回 CarPlay；显式放行倒车/360/空调/桌面/语音等安全界面。 |
| **悬浮圆点控制** | `FordFloatingDot.java`<br>`FloatingDotController.java`<br>`FloatingDotTapRouter.java`<br>`FloatingDotView.java` | 自由拖拽悬浮圆点、闲置弱化、单击智能切屏/切音源与长按毛玻璃快捷菜单。 |
| **解码器预热协调** | `FordWarmPoolCoordinator.java` | 串行化 `VideoDecoderWarmPool` 预热与回收，避免 SYNC+ 屏幕尺寸变化时两个 `MediaCodec` 竞争同一 `Surface`。 |
| **车机应用卸载器** | `AppUninstallerActivity.java`<br>`AppUninstallerLogic.java` | 在车机受限环境下辅助搜索并卸载第三方应用，记录诊断日志。 |

---

## 目录结构

```text
.
├── .gitignore
├── LICENSE
├── README.md
└── work/
    ├── report.md                         # SYNC+ 签名准入分析与 CarUp 重签/修复报告
    ├── diplay-main-vs-ford.md            # DiPlay 主线版 vs 福特定制版逆向对比
    ├── master-route/route-scope.md       # 路线范围说明
    ├── tools/
    │   ├── verify_v2.py                  # APK Signature Scheme v2 独立校验脚本
    │   └── fetch.sh                      # 工具获取脚本
    └── build/
        ├── cluster/TEST-GUIDE.md         # 仪表投屏测试指南
        └── ford-autobt/
            ├── java_src/                 # 补丁源码（Java 8）
            ├── java_stub/                # 原包类编译桩（仅用于 javac/d8 链接）
            └── java_test/                # 独立单元测试（6 套）
```

---

## 本地运行单元测试

依赖：JDK（如 Homebrew OpenJDK）与 Android SDK（`android.jar`）。

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_JAR="$HOME/Library/Android/sdk/platforms/android-36/android.jar"
BASE=work/build/ford-autobt

mkdir -p "$BASE/test_classes"
javac --release 8 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$BASE/test_classes" \
  "$BASE/java_src/com/shilapi/xcertplay/FordNightModeLogic.java" \
  "$BASE/java_src/com/shilapi/xcertplay/FordCallScreenGuardLogic.java" \
  "$BASE/java_src/com/shilapi/xcertplay/AppUninstallerLogic.java" \
  "$BASE/java_src/com/shilapi/xcertplay/FloatingDotTapRouter.java" \
  "$BASE/java_src/com/shilapi/xcertplay/FloatingDotController.java" \
  "$BASE/java_src/com/shilapi/xcertplay/FordWarmPoolCoordinator.java" \
  "$BASE/java_test/com/shilapi/xcertplay/"*.java

for t in \
  FordNightModeLogicTest \
  FordCallScreenGuardLogicTest \
  AppUninstallerLogicTest \
  FloatingDotTapRouterTest \
  FloatingDotControllerTest \
  FordWarmPoolCoordinatorTest; do
  java -cp "$BASE/test_classes:$ANDROID_JAR" "com.shilapi.xcertplay.$t"
done
```

---

## APK 构建与签名流程

本工程采用 **Java 源码 → `d8` 转 DEX → `apktool` 拆 smali 注入 → `apktool b` 重打包 → `zipalign` 对齐 → `apksigner` 重签** 的流水线：

1. 将基准包 `diplay-0.2.22-ford.107-signed.apk` 用 `apktool d` 解包至 `work/build/ford-autobt/apktool_src/`，按需注入对应 smali hook，并在 `apktool.yml` 中递增 `versionCode` / `versionName`。
2. 用 `javac --release 8` 编译 `java_stub/` 与 `java_src/`，再通过 Android Build-Tools 的 `d8 --min-api 24` 生成 `classes.dex` 并反汇编为 smali 放入 `apktool_src/smali/com/shilapi/xcertplay/`。
3. 使用 `apktool b -f` 打包，执行 `zipalign -f -p 4` 页对齐。
4. 使用 SYNC+ 原厂安装器信任的签名证书（v1 + v2 + v3）完成签名，并执行双重校验：
   ```bash
   apksigner verify --verbose --min-sdk-version 24 ford-syncplus-diplay-v0.1.0.apk
   python3 work/tools/verify_v2.py ford-syncplus-diplay-v0.1.0.apk
   ```

---

## 相关文档

- [SYNC+ 签名机制与 CarUp 4.0 兼容报告](work/report.md)
- [DiPlay 主线构建 vs 福特定制版逆向对比](work/diplay-main-vs-ford.md)
- [仪表投屏测试指南](work/build/cluster/TEST-GUIDE.md)

---

## 许可协议（License）

[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-red.svg)](LICENSE)

本项目采用 **[MIT + No Capture License (MITNC-1.1)](LICENSE)**（[`the-shop/mitnc`](https://github.com/the-shop/mitnc)，SPDX：`LicenseRef-MITNC-1.1`）发布：

- **允许**：对所有非排除主体（non-Excluded Parties）免费授予类 MIT 权限，可自由使用、复制、修改、合并、发布、分发、再许可及商业使用（须在副本及实质性衍生作品中完整保留版权声明、[`LICENSE`](LICENSE) 全文与 SPDX 标识；注：`NC` 指 *No Capture*，而非非商业限制）。
- **反捕获排除与 TDM 保留**：明确保留所有文本与数据挖掘权利（含欧盟 DSM 指令 2019/790 第 4(3) 条及全球同类法律），不向利用公开第三方作品训练通用/基础 AI 模型同时实施不对称研究限制或不对称 VIP 准入封锁的排除主体（Excluded Parties）及其控制集团授予任何权利。
- **源码可用说明**：`MITNC-1.1` 属于源码可用（Source-Available）许可，而非 OSI 定义的标准开源许可证，完整条款与安全港规则请以 [`LICENSE`](LICENSE) 原文为准。

*免责声明：本项目按“原样”提供，仅供车机技术研究与体验使用，不附带任何明示或默示担保。Ford、SYNC+、Apple CarPlay 及 DiPlay 等商标归各自权利人所有。*
