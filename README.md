# Ford SYNC+ DiPlay — 福特 SYNC+ 车机 CarPlay 增强补丁集

面向**福特 SYNC+ 车机（i.MX8Q / Android 8.1 / API 27）**的 `DiPlay`（基于 `0.2.22-ford.107` 基线）功能增强与兼容补丁工程，当前发布版本为 **`v0.1.0`**（内部构建 `0.2.22-ford.107-autobt15` / `versionCode=271`）。

> 本仓库仅保存补丁源码、编译桩、单元测试、验证脚本与分析文档；成品 APK、反编译产物、车机刷机包及签名/MFi 密钥均已通过 [`.gitignore`](.gitignore) 排除，不纳入版本控制。

---

## 核心补丁模块

所有补丁位于 [`work/build/ford-autobt/java_src/com/shilapi/xcertplay/`](work/build/ford-autobt/java_src/com/shilapi/xcertplay/)：

| 模块 | 文件 | 作用 |
|---|---|---|
| **自动日夜模式** | `FordNightMode.java`<br>`FordNightModeLogic.java` | 解决 SYNC+ Android 8.1 将 `Configuration.uiMode` 恒定锁在 `UI_MODE_NIGHT_YES` 导致 CarPlay 无法自动切换的问题。按 `手机推送 (HTTP :19471)` → `GPS 天文日出日落 (NOAA + 0.1° 缓存)` → `时钟兜底 (18:30–06:30)` 决策，并每 60 秒自动巡检切换。 |
| **自动蓝牙音源** | `FordBtAudioSwitcher.java` | 进入 CarPlay 时自动向 `com.baidu.car.radio` 发送 SYNC+ 蓝牙音源切换指令并在切换后返回前台，支持瞬时暂停自愈与防抖。 |
| **通话防切屏守卫** | `FordCallScreenGuard.java`<br>`FordCallScreenGuardLogic.java` | 蜂窝/微信语音通话期间保留车机蓝牙 HFP 通话音频，同时拦截 SYNC+ 原生蓝牙电话弹屏并拉回 CarPlay；显式放行倒车/360/空调/桌面/语音等安全界面。 |
| **连接模式策略** | `FordConnectionPolicy.java` | 按设置的连接模式（无线 / USB / 自动）动态启停 USB 接入别名组件并裁决自动连接优先级。 |
| **悬浮球控制** | `FordFloatingDot.java`<br>`FloatingDotController.java`<br>`FloatingDotTapRouter.java`<br>`FloatingDotView.java` | 屏幕悬浮圆点交互、拖拽吸附与点击路由，快速切换 CarPlay / 车机应用。 |
| **解码器预热协调** | `FordWarmPoolCoordinator.java` | 串行化 `VideoDecoderWarmPool` 预热与回收，避免 SYNC+ 屏幕尺寸变化时两个 `MediaCodec` 竞争同一 `Surface`。 |
| **车机应用卸载器** | `AppUninstallerActivity.java`<br>`AppUninstallerLogic.java` | 在车机受限环境下辅助卸载第三方应用并记录诊断日志。 |

---

## 目录结构

```text
.
├── .gitignore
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
   apksigner verify --verbose --min-sdk-version 24 diplay-0.2.22-ford.107-autobt15-signed.apk
   python3 work/tools/verify_v2.py diplay-0.2.22-ford.107-autobt15-signed.apk
   ```

---

## 自动日夜模式使用说明（`FordNightMode`）

### 1. 免手机配置（默认即用）
- **DiPlay 设置**：应用外观 = `自动`，CarPlay 日夜模式 = `跟随 Android 系统`
- **CarPlay 内设置**：外观 = `自动`
- 车机将根据 GPS 位置自动计算当地天文日出/日落时间（并持久化缓存，地库启动可用）；首次无定位时按 `06:30–18:30` 日间兜底。

### 2. 联动 iPhone 当前深/浅色外观（可选，无线 CarPlay）
`FordNightMode` 仅在局域网/私网监听端口 **`19471`**：
- `GET /night?appearance=深色|浅色|Dark|Light|auto`（同时支持 `/dark`、`/light`、`/auto`、`/status`）

在 iPhone「快捷指令 → 自动化」中新建 **CarPlay 车载 → 连接时（立即运行）**，按顺序添加 3 个动作：
1. **获取网络详细信息** → 选择 **路由器**
2. **获取设备详细信息** → 选择 **当前外观**
3. **获取 URL 内容** → `http://[网络详细信息]:19471/night?appearance=[设备详细信息]`

*(可选)* 如需行车途中跨日落时按手机设置同步，可再加两条「特定时间 → 日落时 / 日出时」自动化执行同样动作。

---

## 相关文档

- [SYNC+ 签名机制与 CarUp 4.0 兼容报告](work/report.md)
- [DiPlay 主线构建 vs 福特定制版逆向对比](work/diplay-main-vs-ford.md)
- [仪表投屏测试指南](work/build/cluster/TEST-GUIDE.md)

---

## 许可协议（License）

本项目采用 [PolyForm Noncommercial License 1.0.0](LICENSE) 许可协议发布：

- **允许**：个人自用、学习研究、非商业目的的修改与分享（分发时须保留本协议与下方版权声明）。
- **禁止**：任何形式的商业用途（包括但不限于售卖安装包、收费安装/刷机服务、商业产品集成或引流捆绑等）。

> Required Notice: Copyright (c) 2026 Sean Lee (https://github.com/seanli-lol/ford-syncplus-diplay)

*免责声明：本项目按“原样”提供，仅供车机技术研究与个人非商业体验使用，不附带任何明示或默示担保。Ford、SYNC+、Apple CarPlay 及 DiPlay 等商标归各自权利人所有。*
