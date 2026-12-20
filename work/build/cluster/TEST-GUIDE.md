# DiPlay 260 · 福特 SYNC+ 仪表导航移植版（第一版）

## 这是什么

- 基线：`DiPlay-main-syncplus-signed.apk`（公开主线 `bf1238e`，0.2.22 + 11-30 前修复）
- 从 `diplay-0.2.22-ford.107-signed.apk` 源码级移植了**仪表导航链路**：
  - `FordHudGateway`：本地 TCP 服务（`127.0.0.1:9394`、`54321–54325`），百度仪表 JSON 协议
  - `BaiduClusterOutput`：监听 `CarPlayGlance`，向百度仪表发广播
  - `BaiduHudWire` / `BaiduTurn` / `EndedRouteGuard` / `ClusterPortReleaseReceiver`
  - `CarPlayGlance` 扩展：`addListener`、`Snapshot.routeEnded`
  - `BydHudRouteState.ended()`
- 版本：`versionCode 260` / `0.2.22-main.bf1238ee-syncplus-ford`
- 签名：与 ford.107 相同的百度 CarLife 证书（v1+v2+v3），可直接覆盖 259 / 258
- 未移植：边缘 dock、自研 mDNS/NCM、解码预热池

## 安装

1. 拷到 U 盘（FAT32/exFAT 均可）
2. 车机文件管理器打开安装（覆盖安装，不用卸载）
3. 打开 DiPlay → 设置 → 关于，确认版本号为 `0.2.22-main.bf1238ee-syncplus-ford`

## 测试步骤

1. 打开 DiPlay → 设置 → 诊断报告，先看新增的
   `--- Baidu / Ford SYNC+ cluster output ---` 段：
   - `cluster package: present v=…` → 百度仪表包存在，功能会启用
   - `cluster package: missing` → 包名不对，功能不会启用（把这段发回来）
   - `hudGateway listening on 127.0.0.1:9394` → 服务已起
2. 连接 CarPlay（有线或无线）
3. 在 iPhone 上打开高德/百度/Apple 地图并开始导航
4. 观察仪表：应出现导航卡片（转向箭头、距离、路名）
5. 结束导航：卡片应关闭
6. 再导出一次诊断报告，确认有 `navigation card opened` / `broadcast sent action=…` 记录

## 反馈什么

- 仪表表现：完全没反应 / 有卡片但无数据 / 数据不对（转向、距离、路名）
- 诊断报告里 `--- Baidu / Ford SYNC+ cluster output ---` 整段
- 车机型号、年款、SYNC+ 版本

## 回退

- 卸载当前版本 → 安装 `diplay-0.2.22-ford.107-signed.apk`（会清应用数据）
- 若能开 adb：`adb install -r -d diplay-0.2.22-ford.107-signed.apk`（保留数据）

## 已知限制

- 只有检测到 `com.baidu.xiaoduos.instrumentcluster` 才启用；若你的车机仪表包名不同，需要改包名后重编
- 端口 9394 被原车导航占用时会退到 54321–54325；仪表若只连 9394，要等原车导航释放端口（看门狗每 5 s 检查并迁回）
- 仪表协议的转向映射按 ford.107 反编译还原，个别转向类型可能需要按实车修正
- 没有加设置开关：检测到百度仪表包就自动启用
