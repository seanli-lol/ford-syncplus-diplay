# DiPlay 主线构建 vs 福特定制版 · 逆向对比与车机安装性评估

日期:2026-12-09
样本:
- `DiPlay-main-syncplus-signed.apk` (SHA-256 `b6068723…973b2`)
- `diplay-0.2.22-ford.107-signed.apk` (SHA-256 `ed0c1ead…20f4`)

## 结论

1. **前者可以装到 SYNC+ 车机**:包名、签名证书、versionCode 关系、minSdk、ABI、签名方案、对齐全部满足,且与已在车机上验证可装的福特版完全同身份。
2. **但前者不是福特版的升级版**:它是公开 GitHub 主线 `bf1238e`(2026-11-30)的本地构建,不含福特版的仪表/HUD/边缘栏定制层;且 R8 关闭,包体与 dex 是福特版的 4–5 倍。
3. 若车机上现装 ford.107,可直接覆盖升级(259 > 258);回退需卸载(清数据)或 `adb install -r -d`。

## 一、身份与构建对比

| 项 | DiPlay-main-syncplus-signed | diplay-0.2.22-ford.107-signed |
|---|---|---|
| 包名 | com.shihab.diplay | com.shihab.diplay |
| versionCode | 259 | 258 |
| versionName | 0.2.22-main.bf1238ee-syncplus | 0.2.22-ford.107 |
| 来源 | 公开仓库 shihabal3amri/DiPlay `main` @ `bf1238e`(2026-11-30)本地构建 | 非公开福特定制分支(公开仓库无对应类) |
| minSdk / targetSdk | 24 / 37 | 24 / 37 |
| ABI | arm64-v8a / armeabi-v7a / x86 / x86_64 | 同 |
| 签名证书 | CN=Baidu Carlife,RSA-1024,SHA-256 `509e03e3…a78667` | 完全相同 |
| 签名方案 | v1(SHA-256) + v2 + v3 | 同 |
| zipalign / 页对齐 | 通过 | 通过 |
| APK 大小 | 18.97 MiB | 4.19 MiB |
| dex | 4 个,37.0 MiB,31,101 类 | 1 个,6.2 MiB,6,196 类 |
| 代码优化 | R8 关闭(`optimization { enable = false }`) | R8 开启(混淆 + 裁剪) |
| 资源 | 185 个 res,85 语言,6 密度 | 93 个 res,仅 en + zh-CN,160dpi |
| 权限 | 30 条 | 30 条,逐条一致 |

两包相同的底层资产:
- `assets/offline-mfi/identity.pk8`、`certificate.p7b` 哈希完全一致(离线 MFi 身份相同)
- 4 个原生库 JNI 符号一致(`LegacyHotspotNative.query`、`LinuxI2cNative.open/transaction/close`)
- 启动 Activity 均为 `com.shilapi.xcertplay.DiPlayActivity`,应用名均为 DiPlay

## 二、功能差异

### 福特版独有(公开主线完全没有)

| 类/组件 | 作用 |
|---|---|
| `hud/FordHudGateway` | 本地 TCP 服务(127.0.0.1:9394、54321–54325),按百度仪表协议推送 JSON 导航帧(转向、距离、路名) |
| `hud/BaiduClusterOutput` / `BaiduHudWire` / `BaiduTurn` | 向 `com.baidu.xiaoduos.instrumentcluster` 广播/推送仪表导航,监听 `com.baidu.car.navi.STATE` |
| `hud/ClusterPortReleaseReceiver` | 其他应用需要时释放 9394 端口 |
| `EdgeDock` / `EdgeDockService` / `EdgeDockPickerActivity` / `EdgeDockApps` | 屏幕边缘悬浮 dock:应用快捷方式、全局返回,需无障碍 + 悬浮窗权限 |
| `DiPlayApplication` | 进程启动时预热视频解码器(`VideoDecoderWarmup.preCreate`) |
| `network/HotspotMdnsResponder` | 自研 mDNS 应答器(热点下 `_airplay`/`_raop`/`_services._dns-sd`) |
| `network/NcmLinkServices` | USB NCM 链路的 ARP/DHCP/NDP 应答(192.168.87.x) |
| `media/VideoDecoderWarmPool` / `WarmCodecPool` / `VideoDecoderCatalogue` | 解码器预热池与编解码器目录 |
| `BroadcastSniffer` / `AudioSourceInventory` / `ClusterInventory` / `ClusterDiagnosticSnapshot` | 车机诊断:广播、音频源、仪表、集群快照 |

Manifest 层多出 3 个组件 + 2 条 `<queries>`(`com.baidu.xiaoduos.instrumentcluster`、`com.baidu.car.navi.STATE`),并声明 `DiPlayApplication`。

### 主线版有、福特版没有的公开改动(0.2.22 之后合入)

- `StartupPhonePicker`(PR #1357,启动时选择 iPhone)
- `WifiChannelScanner`(PR #1354,Wi-Fi 信道扫描/弱设备配置)
- `IphoneVideoPlaybackPolicy` 等(PR #1243,iPhone 视频网络中继)
- 葡语 BR(PR #1345)、USB 网络 pump 相关修正(PR #1396)
- Manifest 层:`allowEmbedded`(桌面卡片/画中画宿主,common 模块)在主线有、福特版没有

### 一句话

福特版 = 0.2.22 基线 + 福特/百度仪表适配 + 部分网络与解码优化,未包含 11-30 合入的公开 PR;
主线版 = 0.2.22 + 11-30 前所有公开修复,但没有任何福特适配。

## 三、安装可行性核验(目标:SYNC+ / Android 8.1 / API 27)

| 检查项 | 结果 |
|---|---|
| 包名一致(可覆盖) | ✓ com.shihab.diplay |
| 签名证书一致 | ✓ SHA-256 `509e03e3…a78667`,与福特版逐位相同 |
| versionCode 可升级 | ✓ 259 > 258 |
| minSdk ≤ 27 | ✓ 24 |
| targetSdk | ✓ 37(与福特版相同,车机已接受过该值) |
| ABI 覆盖 | ✓ arm64-v8a 存在(i.MX8 可用),另有 v7a/x86/x86_64 |
| v1/v2/v3 验签 | ✓ apksigner:API 18–23 走 v1 通过,默认 v2/v3 通过 |
| zipalign / .so 页对齐 | ✓ |
| dex 格式 | ✓ 037(Android 7.0+),4 个 dex 原生多 dex |
| 权限集合 | ✓ 与福特版完全一致 |
| 离线 MFi 身份 | ✓ 与福特版同一份 identity.pk8 / certificate.p7b |
| 结论 | **可安装** |

安装层面唯一的实质变化是"内容不同 + 包更大",不影响 PackageManager 的准入判断。

## 四、风险

1. **功能回退(最大)**:装后福特仪表导航、边缘 dock、仪表端口释放、自研 mDNS/NCM 全部消失;主线只有 BYD 仪表输出,没有百度/福特仪表协议。
2. **体积/性能**:44.3 MB 未压缩、3.1 万类、R8 关闭;SYNC+ 的 i.MX8 上首次安装 dexopt 与冷启动会明显变慢,常驻内存更高。
3. **无线连接栈不同**:福特版自研 mDNS + NCM 链路服务,主线用 jmDNS + 另一套 NCM 实现;SYNC+ 上无线 CarPlay 稳定性需实车验证。
4. **非官方发布构建**:公开 main 的 source build,未经发布验证;但代码即公开源码,无额外网络端点(已比对 URL,无新增可疑地址)。
5. **回退成本**:259 → 258 属降级,普通安装器不允许;需卸载重装(清数据)或 `adb install -r -d`。

## 五、建议

- 依赖福特仪表导航 / 边缘 dock:**不要装**,保留 ford.107。
- 想体验主线最新修复:先确认车机可 adb 或能接受清数据回退,再 U 盘覆盖安装;装后到"设置 → 关于"确认版本号为 `0.2.22-main.bf1238ee-syncplus`。
- 想要"最新 + 福特功能":需要把福特层移植到主线(福特层不在公开仓库,需拿到定制分支源码),或等福特分支更新。
- 装前保证车机可用空间 ≥ 150 MB。

## 附:取证方式

- `aapt2 dump badging/xmltree/resources/strings` 对比 manifest、资源、语言
- `apksigner verify --print-certs`(默认 / `--min-sdk-version 18 --max-sdk-version 23`)验 v1/v2/v3
- `zipalign -c -v 4` / `-c -p` 验对齐
- 自写 Python DEX 解析器提取 31,101 / 6,196 个类并做差集
- `jadx` 反编译福特版,定位 `FordHudGateway`、`BaiduClusterOutput`、`EdgeDock` 的调用链
- 公开仓库 `git log` 对照 0.2.22 之后的 PR(#1243/#1345/#1354/#1357/#1396)
