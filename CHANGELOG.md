# 更新日志（Changelog）

本项目遵循语义化版本（见 `docs/VERSIONING.md`），推送 `v*` 标签时由
GitHub Actions 自动构建并发布 Release，本文件记录各版本的功能变化。

## [1.12.0] - 2026-12-30

### 变更
- **分区提取文件名带 post-version**：从 metadata 读取 `post-version` 拼入导出文件名
  （如 `boot_PD2415_A_16.1.13.1.W10.V000L1.img`），便于区分不同版本的同分区镜像；
  metadata 缺失时退化为原名。**非 A/B（recovery）机型**经「包内文件」提取 `.img`
  分区镜像同样带上 post-version（展开包内文件时补读 metadata）。
- **包内文件提取上限 10MB → 256MB**：下载改为流式落盘（分块 Range 读取 +
  流式 CRC32 校验 + 流式 MediaStore 搬运），不再整块读入内存；全文预览仍保留
  10MB 上限以防 Compose UI 卡死。分区提取本身无大小上限。

## [1.11.0] - 2026-12-17

### 新增
- **尝鲜通道真实取包**：尝鲜/公测/内测频道改走 `/beta/queryBetaOrTaste.do`
  （合并查询，`data.type=2` 才是 trial 包）——旧端点 `getTastePk` 拿不到
  17.2.15.3 这类尝鲜包。频道切到尝鲜/公测/内测时显示「尝鲜身份参数」卡片：
  7 个服务端必填字段（model/hwVer/swVer/cy/cu/vgcCu/vgcSwVer）可手输真实值
  覆盖按机型拼装的默认口径（留空回退）；全量包粘贴抓取的 TEE `hwFingerprint`
  JSON 后自动提取 app_info 的 emmcid/IMEI/机型（保证与指纹一致，手输兜底）。
- **尝鲜参数一键填入**：尝鲜卡片新增「从剪贴板填入」按钮——直接读取剪贴板里的
  vivo-hooker「复制明文参数」或 root 采集脚本输出，解析后一次填入 7 身份字段
  + emmcid/imei + TEE 指纹；高级字段默认折叠为「高级微调」，填入成功后自动展开。
  填入完整后查询不再依赖上方机型/版本表单（`model`+`swVer` 已填即可直接查询）。
- **root 采集脚本**：`scripts/vivo_trial_params.sh` 在 root 手机上采集 7 身份字段
  + emmcid/imei（`/sys/ufs/ufsid`、`service call iphonesubinfo` 等），输出与
  hooker 同格式的 `k=v` 明文参数，可一键粘贴/经 PC `adb ... | clip` 进剪贴板。
  注：TEE 指纹无法由脚本生成，全量包仍需 hooker 明文参数或已有指纹 JSON。

### 修复
- **尝鲜参数口径**（控制变量实测）：`vgcSwVer` 误用 `1.1.1`（实测需 `17.2.1`）、
  `trigger` 误用 `verfy`（需 `first`）；全量模式补齐全套 12 TASTE 字段
  （缺一返回空响应）；尝鲜通道参数改逐值 URL 编码——指纹 JSON 含 `+`/`=` 等字符，
  不编码会截断参数串导致服务端解析失败。全量失败回退增量的兜底
  保留，日志区分「服务器只给增量」与「全量参数不足」。已用 PC 等价参数
  实测拿到 17.2.15.3 增量（1.88 GB）与全量（12.29 GB）patch。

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
