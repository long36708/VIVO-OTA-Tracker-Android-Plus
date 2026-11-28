# 更新日志（Changelog）

本项目遵循语义化版本（见 `docs/VERSIONING.md`），推送 `v*` 标签时由
GitHub Actions 自动构建并发布 Release，本文件记录各版本的功能变化。

## [1.10.0] - 2026-11-28

### 新增
- **内核探测**：分区列表页新增「内核探测」按钮，免下载提取 OTA 包内核版本——
  按 boot → init_boot → vendor_boot 顺序 Range 读取内核 blob、流式解压扫描
  `Linux version` banner，命中即早停（实测全量包仅需数 MB 流量），弹窗展示
  banner、vermagic、metadata 键值行，支持一键复制。移植自 remote-ota-kernel-probe
  技能的 `ota_probe.py`；压缩预算上限 32MB 封死 runaway 风险。
- **粘贴参数查询**：非 root 设备可粘贴真实设备参数（机型代号 / 硬件版本 / 软件版本等）
  查询 OTA 更新。
- **一键查看 metadata**：分区列表页「包内文件」卡片下新增「查看 metadata」按钮，
  直接定位并预览 `META-INF/com/android/metadata`（机型 / 版本 / 安全补丁等键值信息），
  支持复制全部与下载，不再需要逐层进入 META-INF 目录；包内无该文件时 Toast 提示。
  压缩条目由 `readEntryBytes` 的 inflateRaw 通路直接解压读取
  （`docs/REMOTE_ZIP_STREAM_PARSING.md` §2.8 旁路设计的落地）。

### 修复
- **16 KB 页对齐合规**（[issue #2](https://github.com/long36708/VIVO-OTA-Tracker-Android-Plus/issues/2)）：
  `libvivoseckey.so` 的 ELF LOAD3 段以文件内平移补丁满足 16 KB 同余（免重编译）；
  `useLegacyPackaging` 改为 false——.so 改为未压缩（STORED）+ 16 KB zip 对齐打包。
  16 KB 页设备（Android 16）不再弹「Android 应用兼容性」警告。
- **内核探测弹窗长文本排版**：banner / vermagic / 元数据改为等宽自动换行色块，
  长 URL 与长键值不再溢出。
- **内核探测支持 MTK 二次压缩内核**：部分天玑机型的 boot.img 内核被 LZ4（legacy frame）
  二次压缩且 vendor 头 page_size 字段为 0，导致探测提示「未找到内核版本串」。
  现以内核压缩魔数扫描定位切片起点，并新增手写 LZ4 legacy 解压（零依赖）；
  vermagic 收集过滤跨块错位的乱码碎片。已用 X200 Pro mini 全量包端到端验证
  （PC 脚本同步修复）。
- 分区列表页直接发起的预览 / 下载此前会因未打开过「包内文件」（嵌套导航栈为空）
  取不到数据源而静默失败，现回退到根数据源。

## [1.9.0] - 2026-10-27

### 新增
- **自动检测版本更新**：启动时静默检查 GitHub Releases（24 小时节流），
  发现新版本在首页顶部显示横幅（去更新 / 忽略，忽略后同版本不再弹出）；
  关于页提供手动「检查更新」入口。

## [1.8.0] - 2026-10-27

### 新增
- 不支持机型提醒：未配置或占位版本号的机型在版本号输入框处给出醒目提示。
- 内置版本库批量补充 `default_sw_version`（89 → 174 条）及 `optional_sw_versions`。

### 修复
- vivo OTA 查询兼容修复：平板分支 `vgcCu` 参数、全量包 retcode=210 自动改增量重试、
  GBK 编码错误消息解码。
- 代码评审修复：210 重试改为精确解析 retcode；占位版本判定豁免 vivo S7 / iQOO Z5x
  等老机型的无 `.W` 后缀合法版本号；移除 `default_sw_version` 的 camelCase 死分支。

更早版本的变更见 [GitHub Releases](https://github.com/long36708/VIVO-OTA-Tracker-Android-Plus/releases)。
