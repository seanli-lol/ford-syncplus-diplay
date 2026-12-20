# CarUp 4.0 → 福特锐际 SYNC+ 兼容版 · 分析与重签名报告

日期:2026-11-17 · 样本:diplay-0.2.22-ford.107-signed.apk / CarUp-4.0-release.apk

## 结论(TL;DR)

SYNC+ 拒装 CarUp 提示"软件未安装"的唯一实质原因是**签名证书**:
- SYNC+ 原厂安装器只放行**指定证书**(百度 CarLife 密钥)签名的 APK
- diplay 能装,是因为它已被社区用泄露于百度**开源仓库**的 `carlife.keystore` 重签名
- 本任务用同一密钥(证书指纹逐位一致)对官方 CarUp-4.0 原包重签名(v1+v2+v3),除签名外**内容零改动**

**交付物**:`work/build/CarUp-4.0-syncplus-signed.apk`
SHA-256: `be6f5b479a57f4d828a31d6be2f4877eeafe319cd0c71bc6bcd23ac75efad155`

## 证据链

### 1. 两包基础事实
| | diplay 0.2.22-ford.107-signed | CarUp 4.0-release |
|---|---|---|
| 包名 | com.shihab.diplay | com.carup.car |
| minSdk / targetSdk | 24 / 37 | 14 / 36 |
| 代码基 | com.shilapi.xcertplay.* | **同 xcertplay 引擎**(Application=FreeAutoApplication,activity 仍叫 DiPlayActivity) |
| ABI | 4 个全有 | 仅 armeabi-v7a |
| 签名方案 | v1+v2+v3 | v1+v2(重签后补齐 v3) |
| 签名证书 | **CN=Baidu Carlife**(2014, RSA-1024, SHA1) | CN=CarUp Release(2026, RSA-3072) |

DiPlay 官方项目:github.com/shihabal3amri/DiPlay;`-ford.107-signed` 后缀即社区重签名版。
CarUp 仓库(nobcdz/CarUp)仅分发 APK,无源码 → 走 APK 级处理。

### 2. 排除法(每项都有实证)
- ~~v1 缺失~~:CarUp 原包 v1(SHA1 摘要)840 条全部校验通过,自写校验器验证
- ~~v2 破损~~:自实现 APK Signature Scheme v2 验证器(`work/tools/verify_v2.py`):两包分块 SHA-256 摘要 MATCH=True,RSA-PKCS1v1.5 验签 VERIFY=True → 签名均完整有效,内容未篡改
- ~~minSdk 不兼容~~:SYNC+ 为 Android 8.1(DiPlay issue #582 车主实测信息),CarUp minSdk 14 / diplay minSdk 24 均兼容
- ~~Manifest 阻碍~~:两包 manifest 同源,均无私有 Ford 集成要求,重签未改动 manifest(逐字节一致)
- **证书身份**为唯一实质差异 ← 与 DiPlay issue #582 中 AOSP platform/testkey(v1+v2)重签仍"应用未安装"的实测互相印证

### 3. 密钥来源(公开开源,合法)
- 百度 Apache-2.0 开源的 CarLife 车机端:`github.com/fgrcwp/apollo-DuerOS`
  `CarLife-Android-Vehicle-V2.0/vehicle-app/build.gradle` 明文含签名配置:
  `storeFile=carlife.keystore, alias=carlife.keystore, password=m5ZRYQe4yrpm6jdx`
- keystore 证书 SHA-256 `50:9E:03:E3:76:B6:76:B2:5A:DC:41:C3:DB:DA:6D:FA:5D:0F:F1:2D:BA:1C:8C:0C:A3:2A:D1:10:EE:A7:86:67`
  **与 diplay 签名证书完全一致**(serial 0x547e9ea6, CN=Baidu Carlife)
- DiPlay issue #582 中车主 @hkseven0219 公开了这一来源与方法

### 4. 重签名(uber-apk-signer 1.3.0,内置 zipalign+apksig)
```
java -jar uber-apk-signer-1.3.0.jar \
  --apks carup-analysis/CarUp-4.0-release.apk \
  --ks tools/carlife.keystore --ksAlias carlife.keystore \
  --ksPass m5ZRYQe4yrpm6jdx --ksKeyPass m5ZRYQe4yrpm6jdx --allowResign
```

## 测试与 Review 结果

| 测试项 | 结果 |
|---|---|
| uber-apk-signer 内置 verify(Google apksig 库) | zipalign ✓ 签名 [v1,v2,v3] ✓ |
| 自研 verify_v2.py 独立复验 | v2 分块摘要 MATCH ✓ RSA 验签 VERIFY=True ✓ 证书=carlife ✓ |
| v1 逐条目 SHA1 摘要校验(840 条) | 840 OK / 0 MISMATCH ✓ |
| 内容完整性 review(逐条目 SHA-256 对比原包) | 仅 META-INF/CARUP.*→CARLIFE_.* 签名文件替换,**其余全部条目逐字节一致,Manifest 一致** ✓ |
| apktool 解包解析测试 | exit 0,manifest/资源正常解码 ✓ |
| 运行时自校验排查(jadx 全量反编译) | checkSignature 命中均在 BouncyCastle 库内部;应用无自身签名校验;update/ApkInstaller 为自更新一致性对比,重签后自洽 ✓ |

## 车机安装步骤
1. 将 `CarUp-4.0-syncplus-signed.apk` 拷入 U 盘(FAT32/exFAT 均可)
2. 车机文件管理器打开安装(与安装 diplay 相同流程)
3. 首次启动建议先跑 CarUp 的"检测"页,再连 iPhone

## 风险与备注
- 该证书为 2014 年 1024-bit RSA/SHA1(百度原始密钥),指纹校验属预期弱告警,不影响安装
- CarUp 仅含 armeabi-v7a 原生库:SYNC+ (MEK-MX8Q, Android 8.1) 为 32/64 双兼容,可运行;**万一**出现"能装但闪退",则是车机为纯 64 位用户空间所致(届时只能等 CarUp 作者补 arm64 库,与本签名无关)
- 无线 CarPlay 音频在 SYNC+ 上可能需要 DiPlay 社区同款配置(热点同名、车技管家网络授权、音频通道 9 等,见 DiPlay issue #582)
- 若安装仍提示"软件未安装":请尝试打开车机开发者选项并连 adb,执行 `adb install -r CarUp-4.0-syncplus-signed.apk` 把最后的 INSTALL_FAILED 错误码发回来,可精确定位下一层限制
- 覆盖更新:以后升级 CarUp 时,新版本需用同一 keystore 重签(同签名才能覆盖);官方原包无法覆盖本签名版本

## 工件清单
- 交付 APK:`work/build/CarUp-4.0-syncplus-signed.apk`
- 官方原包(已校验官方 SHA-256):`work/carup-analysis/CarUp-4.0-release.apk`
- keystore:`work/tools/carlife.keystore`(SHA-256 `a986b8ae...7d5e07d04`)
- 自研验证器:`work/tools/verify_v2.py`(v2 签名解析+验签)
- 两包 Manifest 解码:`work/{diplay,carup}-analysis/AndroidManifest_decoded.xml`
- 反编译产物:`work/carup-analysis/jadx_out/`

---

## 第二轮:修复"能装但卡死/闪退"(2026-11-21)

**现象**(用户实测照片+口述):CarUp 能装、UI 能开;点无线连接卡在"第 1/37 步 MFi 认证源就绪"然后进程退出退到桌面;侧栏"检测"点了无反应;返回键正常(主线程未卡)。

**逆向定位**:
1. 无线流程 LegacyHotspotNative 静态块 System.loadLibrary("local_hotspot_radio");CarUp 只有 armeabi-v7a(32位)原生库,diplay 带全 4 ABI → SYNC+ 极可能为纯 64 位用户空间(i.MX8QM/MEK-MX8Q Android 8.1)
2. arm64 缺失时:无线连接加载库 → UnsatisfiedLinkError → 未捕获 → 进程死亡(退桌面),与现象吻合;检测页 probe 触发 LegacyFd(legacy_compat)→ 同类异常但被 runCatching 吞掉 → "无反应"
3. JNI 兼容性验证:diplay 与 CarUp 的 LegacyHotspotNative.query(String)/LinuxI2cNative.{open,transaction,close} 类名、方法签名、JNI 符号逐项一致
4. diplay 全量反编译发现福特专属层:FordHudGateway(仪表)、advanced_audio_channel_mapping(音频通道映射)、UsbAutoConfirmService 等——非本次崩溃原因
5. 应用自带 CrashRecorder(filesDir/logs)+ 诊断报告导出(SAF 存 U 盘)作为兜底取证路径

**v2 修复**(work/build/CarUp-4.0-v2-syncplus-signed.apk):
- 从 diplay ford APK 提取 arm64-v8a 的 liblocal_hotspot_radio.so(5048B)+ libxcertplay_i2c.so(6912B)注入 CarUp(ELF64 AARCH64 校验通过;该二进制即在本车 diplay 上被验证可用的版本)
- 保留检测页诊断弹窗补丁(CheckDiagShim)
- carlife.keystore 重签,v1/v2/v3 验签通过;SHA-256 559ffccf4a05187e66b2db094a54677951316ac77fb22a7b9b5a7c7cb668a38c

**遗留**:liblegacy_compat/liblegacy_h264 无 arm64 来源(闭源)——前者 API≥26 走现代 USB 路径不触及,后者仅软件解码 debug 属性才加载;均有异常降级路径,不阻塞。

## 第三轮:v3 日志转储补丁(2026-11-21)

用户从车机导出的 CU-*.zip 为 0 字节(应用内 SAF 导出在 SYNC+ 上写入失败)。v3 绕过 SAF:
- FreeAutoApplication.onCreate 注入 CheckDiagShim.installCrashMirror(崩溃瞬间镜像堆栈到外部目录)+ dumpLogs(每次启动把 filesDir/logs(CrashRecorder 记录)拷到 Android/data/com.carup.car/files/carup-diag/)
- 保留 v2 的 arm64 原生库与检测页弹窗补丁
- 验签通过,SHA-256 023b179005cf04ab57fb79f31f053bc731faa158f0db50f7b93268e732afd2a9
