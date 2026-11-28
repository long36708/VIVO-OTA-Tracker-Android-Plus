package io.github.long36708.updater.vivo.payload

import android.util.Log
import chromeos_update_engine.UpdateMetadata
import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * OTA 包内核版本免下载提取（移植自 remote-ota-kernel-probe 技能的 ota_probe.py）。
 *
 * 核心手法：payload.blob 基址（[Payload.dataOffset]）已由 initPayload 精确解析，
 * 无需脚本的魔数扫描投票。按 boot → init_boot → vendor_boot 顺序遍历含数据的 op，
 * 以 2MB 一轮的增量前缀 Range 读取压缩数据并从零重解压扫描——banner 几乎总在
 * 内核镜像头部，命中即早停，实测全量包仅下载数 MB。任何一轮命中完整 banner
 * 或预算耗尽即终止。
 *
 * 流量/内存边界：单 op 压缩前缀 ≤16MB，整次探测预算 ≤32MB，解压输出流式扫描
 * 不驻留（仅保留 64KB 头部用于 ANDROID! boot 头兜底）。
 */
/** 探测结果。metaLines/downloadBytes 由调用方或引擎填充。 */
data class KernelProbeResult(
    val partitionName: String,
    val banner: String,
    val vermagic: List<String>,
    val metaLines: List<String> = emptyList(),
    val downloadBytes: Long = 0L,
    val truncated: Boolean = false
)

object VivoKernelProbe {

    private const val TAG = "VivoKernelProbe"

    private val PROBE_PARTITIONS = listOf("boot", "init_boot", "vendor_boot")
    private val META_KEYS = listOf(
        "hardware-device", "post-build", "post-security-patch-level", "post-version", "ota-type"
    )

    private const val STAGE_BYTES = 2L * 1024 * 1024
    private const val OP_INPUT_CAP = 16L * 1024 * 1024
    private const val TOTAL_BUDGET = 32L * 1024 * 1024
    private const val READ_CHUNK = 1024 * 1024
    private const val SCAN_CHUNK = 64 * 1024
    private const val HEAD_KEEP = 64 * 1024
    private const val BANNER_MAX = 400
    private const val OVERLAP = 448
    private const val MAX_VERMAGIC = 4
    private const val ANDROID_MAGIC = "ANDROID!"

    private val BANNER_PREFIX = "Linux version ".toByteArray(Charsets.US_ASCII)
    // vermagic 形如 6.6.89-android15-8-gXXXX-abogkiNNNN-4k
    private val VERMAGIC = Regex("""\d+\.\d+\.\d+[-.](?:android|gki)[^\u0000 ]{0,80}""")

    /** banner 扫描状态：跨块尾部重叠防截断；vermagic 去重。 */
    private class BannerScanner {
        var banner: String? = null
        var bannerComplete = false
        val vermagic = LinkedHashSet<String>()
        val head = ByteArray(HEAD_KEEP)
        var headLen = 0
        var produced = 0L
        private var carry = ByteArray(0)

        /** 扫描一段解压输出；carry + chunk 保证跨块匹配。 */
        fun scanChunk(chunk: ByteArray, len: Int) {
            val hay = ByteArray(carry.size + len)
            carry.copyInto(hay)
            chunk.copyInto(hay, carry.size, 0, len)
            val hayStr = String(hay, 0, hay.size, Charsets.ISO_8859_1)
            for (m in VERMAGIC.findAll(hayStr)) {
                if (vermagic.size >= MAX_VERMAGIC) break
                vermagic.add(m.value)
            }
            tryFindBanner(hay)
            // 尾部重叠：保证 banner/vermagic 跨块时下一块仍能拼上
            val keep = minOf(OVERLAP, len)
            carry = chunk.copyOfRange(len - keep, len)
            produced += len
            if (headLen < HEAD_KEEP) {
                val toCopy = minOf(len, HEAD_KEEP - headLen)
                chunk.copyInto(head, headLen, 0, toCopy)
                headLen += toCopy
            }
        }

        private fun tryFindBanner(hay: ByteArray) {
            if (bannerComplete) return
            var i = 0
            while (i <= hay.size - BANNER_PREFIX.size) {
                var matched = true
                for (j in BANNER_PREFIX.indices) {
                    if (hay[i + j] != BANNER_PREFIX[j]) { matched = false; break }
                }
                if (matched) {
                    var end = i + BANNER_PREFIX.size
                    var terminated = false
                    while (end < hay.size && end - i < BANNER_MAX) {
                        val b = hay[end]
                        if (b == 0.toByte() || b == '\n'.code.toByte()) { terminated = true; break }
                        end++
                    }
                    val text = String(hay, i, end - i, Charsets.ISO_8859_1)
                    if (terminated) {
                        banner = text
                        bannerComplete = true
                        return
                    }
                    // 块尾截断：先记下，后续更大的窗口会重扫到完整版本
                    if ((banner?.length ?: 0) < text.length) banner = text
                }
                i++
            }
        }
    }

    /**
     * 探测内核版本。找不到返回 null；结果携带实际下载字节数与预算截断标记。
     * 调用方必须持有 zipMutex（单游标 HTTP 串行化）。
     */
    suspend fun probe(payload: Payload): KernelProbeResult? {
        var budgetUsed = 0L
        var budgetExhausted = false
        for (name in PROBE_PARTITIONS) {
            val partition = payload.deltaArchiveManifest.partitionsList
                .find { it.partitionName == name } ?: continue
            for (op in partition.operationsList) {
                if (op.dataLength <= 0) continue
                if (budgetUsed >= TOTAL_BUDGET) { budgetExhausted = true; break }
                val scanner = BannerScanner()
                val downloaded = scanOp(payload, op, budgetUsed, scanner)
                budgetUsed += downloaded
                val banner = scanner.banner
                if (banner != null && scanner.bannerComplete) {
                    return KernelProbeResult(
                        partitionName = name,
                        banner = banner,
                        vermagic = scanner.vermagic.toList(),
                        downloadBytes = budgetUsed,
                        truncated = budgetExhausted ||
                            (downloaded >= OP_INPUT_CAP && op.dataLength > OP_INPUT_CAP)
                    )
                }
                if (budgetExhausted) break
            }
            if (budgetExhausted) break
        }
        return null
    }

    /**
     * 单个 op 的增量前缀扫描：每轮 [STAGE_BYTES] 从 HTTP 光标顺序补读，
     * 对已累积缓冲从零重解压扫描（banner 在内核镜像头部，通常首轮即命中）。
     * 返回本轮实际下载的字节数。
     */
    private suspend fun scanOp(
        payload: Payload,
        op: UpdateMetadata.InstallOperation,
        alreadyUsed: Long,
        scanner: BannerScanner
    ): Long {
        val blobBase = payload.dataOffset
        val absStart = blobBase + op.dataOffset
        if (absStart >= VivoPayloadHttpUtil.length()) return 0L
        // op 内剩余与两个上限取最小：超出文件尾 readSync 会短读，属正常截断
        val remainingOp = minOf(op.dataLength, VivoPayloadHttpUtil.length() - absStart)
        val cap = minOf(remainingOp, OP_INPUT_CAP, TOTAL_BUDGET - alreadyUsed)
        if (cap <= 0) return 0L

        VivoPayloadHttpUtil.seek(absStart)
        val acc = ByteArrayOutputStream(cap.toInt())
        var have = 0L
        var eof = false
        while (have < cap && !scanner.bannerComplete && !eof) {
            val target = minOf(have + STAGE_BYTES, cap)
            while (have < target) {
                val want = minOf(READ_CHUNK.toLong(), target - have).toInt()
                val chunk = ByteArray(want)
                val got = VivoPayloadHttpUtil.readSync(chunk)
                if (got > 0) acc.write(chunk, 0, got)
                have += got
                if (got < want) { eof = true; break } // EOF：文件尾短读
            }
            scanAccumulated(acc.toByteArray(), scanner)
        }
        return have
    }

    /** 对累积压缩缓冲做魔数分派解压 + 流式扫描（ANDROID! 兜底在此触发）。 */
    private fun scanAccumulated(buffer: ByteArray, scanner: BannerScanner) {
        val produced = decompressScan(buffer, scanner)
        if (!produced) return
        // 兜底：解压输出是完整 boot.img（ANDROID! 头）时，按头字段切出内核片段再扫
        if (!scanner.bannerComplete && scanner.headLen >= 40 &&
            String(scanner.head, 0, 8, Charsets.US_ASCII) == ANDROID_MAGIC
        ) {
            val kernelSize = readLeInt(scanner.head, 8)
            val pageSize = readLeInt(scanner.head, 36)
            if (kernelSize > 0 && pageSize > 0 && pageSize < scanner.headLen) {
                val slice = decompressCollect(
                    buffer, skip = pageSize.toLong(),
                    maxCollect = minOf(kernelSize.toLong(), OP_INPUT_CAP)
                )
                if (slice.isNotEmpty()) decompressScan(slice, scanner)
            }
        }
    }

    /** 魔数嗅探分派解压并流式扫描；返回是否产出了字节。 */
    private fun decompressScan(buffer: ByteArray, scanner: BannerScanner): Boolean {
        var produced = false
        try {
            val input = wrapByMagic(buffer) ?: ByteArrayInputStream(buffer)
            input.use { stream ->
                val out = ByteArray(SCAN_CHUNK)
                while (scanner.produced < TOTAL_BUDGET) {
                    val n = stream.read(out)
                    if (n <= 0) break
                    scanner.scanChunk(out, n)
                    produced = true
                }
            }
        } catch (e: IOException) {
            // 前缀截断（帧未读完）到此为止——已解压部分已扫描，按前缀消费处理
            Log.d(TAG, "decompress prefix consumed: ${e.message}")
        }
        return produced
    }

    /** 流式解压并收集 [skip] 之后的至多 [maxCollect] 字节（ANDROID! 内核片段兜底用）。 */
    private fun decompressCollect(buffer: ByteArray, skip: Long, maxCollect: Long): ByteArray {
        val collected = ByteArrayOutputStream()
        try {
            val input = wrapByMagic(buffer) ?: ByteArrayInputStream(buffer)
            input.use { stream ->
                var toSkip = skip
                val buf = ByteArray(SCAN_CHUNK)
                while (collected.size() < maxCollect) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    if (toSkip > 0) {
                        if (n <= toSkip) { toSkip -= n; continue }
                        val off = toSkip.toInt()
                        collected.write(buf, off, n - off)
                        toSkip = 0
                    } else {
                        collected.write(buf, 0, n)
                    }
                }
            }
        } catch (e: IOException) {
            Log.d(TAG, "collect prefix consumed: ${e.message}")
        }
        return collected.toByteArray()
    }

    /** 按强魔数包装解压流；无法识别返回 null（调用方按 raw 处理）。 */
    private fun wrapByMagic(buffer: ByteArray): InputStream? {
        if (buffer.size < 6) return null
        val zstd = (buffer[0] == 0x28.toByte() && buffer[1] == 0xB5.toByte() &&
            buffer[2] == 0x2F.toByte() && buffer[3] == 0xFD.toByte())
        if (zstd) {
            // zstd 多帧场景罕见（脚本支持），此处单帧即可覆盖 vivo 内核 blob
            return ZstdInputStreamNoFinalizer(ByteArrayInputStream(buffer))
        }
        if (buffer[0] == 0x1F.toByte() && buffer[1] == 0x8B.toByte()) {
            return GZIPInputStream(ByteArrayInputStream(buffer))
        }
        if (buffer[0] == 0xFD.toByte() && buffer[1] == 0x37.toByte() &&
            buffer[2] == 0x7A.toByte() && buffer[3] == 0x58.toByte() &&
            buffer[4] == 0x5A.toByte() && buffer[5] == 0x00.toByte()
        ) {
            return XZCompressorInputStream(ByteArrayInputStream(buffer))
        }
        if (buffer[0] == 'B'.code.toByte() && buffer[1] == 'Z'.code.toByte() && buffer[2] == 'h'.code.toByte()) {
            return BZip2CompressorInputStream(ByteArrayInputStream(buffer))
        }
        return null
    }

    private fun readLeInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    /** 从 metadata 文本抽取探测弹窗展示的键值行（key=value 原样）。 */
    fun extractMetaLines(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val lines = text.lines().map { it.trim() }.filter { it.contains('=') }
        return META_KEYS.mapNotNull { key ->
            lines.firstOrNull { it.startsWith("$key=") }
        }.take(4)
    }
}
