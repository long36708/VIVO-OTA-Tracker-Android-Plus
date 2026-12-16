package io.github.long36708.updater.vivo

import android.content.Context
import android.util.Log
import io.github.long36708.updater.crypto.VivoCrypto
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream

class VivoOtaClient(private val context: Context) {

    companion object {
        private const val TAG = "VivoOtaClient"
        private const val TOKEN_NATIVE = "jnisgmain_v2@com.bbk.updater"
        /** redirPost 未返回地址时的兜底下载地址前缀（后接 pkName）。 */
        private const val PK_BASE_URL = "https://sysupdxdl.vivo.com.cn/upgrade/oem/files/"

        /**
         * h5Url 页面地址 → 日志数据文件地址：H5 页面内容由 JS 从 data/CN.js 加载，
         * 解析日志正文时直接抓该文件而非渲染后的 HTML。
         */
        fun changelogDataUrl(h5Url: String): String =
            h5Url.replace(Regex("/index\\.html$"), "/data/CN.js")

        /** changelogDataUrl 的逆变换：还原出可在浏览器直接打开的 H5 页面地址。 */
        fun changelogPageUrl(url: String): String =
            url.replace(Regex("/data/[^/]+\\.js$"), "/index.html")

        /**
         * 解析粘贴的检查更新明文参数，返回保序键值对（值为明文）。
         * 来源：vivo-hooker（Xposed 模块）「复制检查更新明文参数」——可读多行格式
         * （每参数一行 k=v，值明文；多行值如 hwFingerprint JSON 以"行首匹配 key="分界还原），
         * 兼容单行 URL 编码形态（k=v&…，值含 % 时解码）。
         * 校验：必须含 swVer 与 isFull（检查更新请求家族标记），否则抛 IllegalArgumentException。
         */
        fun parsePastedParams(text: String): LinkedHashMap<String, String> {
            val trimmed = text.trim()
            require(trimmed.isNotEmpty()) { "参数为空" }
            val pairs = LinkedHashMap<String, String>()
            if (trimmed.contains('\n')) {
                for (line in trimmed.split('\n')) {
                    val l = line.trimEnd('\r')
                    if (l.isBlank()) continue
                    val m = Regex("^([\\w.]+?)=(.*)$").find(l)
                    if (m != null) {
                        pairs[m.groupValues[1]] = m.groupValues[2]
                    } else if (pairs.isNotEmpty()) {
                        // 不匹配 "key=" 的行 = 上一参数值里的换行（如指纹 JSON 的缩进行），原样拼回
                        val lastKey = pairs.keys.last()
                        pairs[lastKey] = pairs[lastKey] + "\n" + l
                    }
                }
            } else {
                for (seg in trimmed.split('&')) {
                    val i = seg.indexOf('=')
                    if (i <= 0) continue
                    val k = seg.substring(0, i)
                    val v = seg.substring(i + 1)
                    pairs[k] = if (v.contains('%')) {
                        runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    } else v
                }
            }
            require(pairs.containsKey("swVer") && pairs.containsKey("isFull")) {
                "不是有效的检查更新参数（缺少 swVer/isFull）"
            }
            return pairs
        }
        /**
         * 从明文参数文本（vivo-hooker「复制检查更新明文参数」或 root 采集脚本输出，
         * 每行 k=v / 单行 k=v&）解析出尝鲜身份参数。格式无效返回 null。
         * 指纹 app_info 中的 emmcid/imei/model/hwVer 优先（全量要求与指纹一致）。
         */
        fun parseTrialIdentity(text: String): TrialIdentity? {
            val pairs = try {
                parsePastedParams(text)
            } catch (_: Exception) {
                return null
            }
            val fp = pairs["hwFingerprint"] ?: ""
            val fpInfo = parseFingerprintAppInfo(fp)
            fun pick(key: String): String = fpInfo[key] ?: pairs[key] ?: ""
            return TrialIdentity(
                model = pick("model"),
                hwVer = pick("hwVer"),
                swVer = pairs["swVer"] ?: "",
                cy = pairs["cy"]?.takeIf { it.isNotBlank() } ?: "CN-ZH",
                cu = pairs["cu"]?.takeIf { it.isNotBlank() } ?: "N",
                vgcCu = pairs["vgcCu"]?.takeIf { it.isNotBlank() } ?: "V000",
                vgcSwVer = pairs["vgcSwVer"]?.takeIf { it.isNotBlank() } ?: "17.2.1",
                imei = pick("imei"),
                emmcid = pick("emmcid"),
                hwFingerprint = fp
            )
        }

        /**
         * 从粘贴的 TEE hwFingerprint JSON 里提取 app_info（imei/emmcid/model/hwVer）。
         * 全量包需要这三项与指纹严格一致，自动提取避免用户分框手输时填错/不一致导致空响应；
         * PC 版 get_trial_153_min.py --full 也是直接从该 JSON 读取 app_info。
         */
        private fun parseFingerprintAppInfo(json: String): Map<String, String> {
            if (json.isBlank()) return emptyMap()
            return try {
                val app = JSONObject(json).optJSONObject("app_info") ?: return emptyMap()
                val out = mutableMapOf<String, String>()
                for (key in listOf("imei", "emmcid", "model", "hwVer")) {
                    app.optString(key, "").takeIf { it.isNotBlank() }?.let { out[key] = it }
                }
                out
            } catch (e: Exception) {
                Log.w(TAG, "parse hwFingerprint app_info failed: ${e.message}")
                emptyMap()
            }
        }
    }

    /** 可选择的升级服务器域名（参照升级检查接口协议分析.md）。 */
    enum class Domain(val value: String, val host: String) {
        /** 国行（默认）：sysupgrade.vivo.com.cn */
        CN("CN", "sysupgrade.vivo.com.cn"),
        /** 出口版：asia-sysupgrade-api.vivoglobal.com（KZ/RU 等海外区域使用） */
        GLOBAL("GLOBAL", "asia-sysupgrade-api.vivoglobal.com");

        /** 根据接口路径构造完整 URL：国行路径前缀为 /，出口版前缀为 /api。 */
        fun url(path: String): String = "https://$host${if (this == GLOBAL) "/api$path" else path}"
    }

    enum class QueryChannel(val value: String) {
        NORMAL("NORMAL"),
        TRIAL("TRIAL"),
        BETA("BETA"),
        ALPHA("ALPHA")
    }

    fun initCrypto(): Boolean {
        VivoCrypto.clearServerUrl(context)
        return VivoCrypto.init(context)
    }

    fun query(
        codename: String,
        modelSwVer: String,
        swVersion: String,
        androidVersion: Int,
        isPhone: Boolean,
        isFull: Boolean,
        sn: String = "A0000000000000A",
        imei: String = "",
        channel: QueryChannel = QueryChannel.NORMAL,
        domain: Domain = Domain.CN,
        trial: TrialIdentity? = null
    ): VivoOtaResult {
        val hwVer = codename + "MA"
        val fullSwVersion = if (swVersion.contains(".W")) "$swVersion.V000L1" else swVersion
        val fullVer = if (swVersion.contains(".W")) "${codename}_A_$swVersion.V000L1" else "${codename}_A_$swVersion"
        val versionLong = if (swVersion.contains(".W")) "${codename}_N_${codename}MA_$swVersion.V000L1" else "${codename}_N_${codename}MA_$swVersion"

        val ts = SimpleDateFormat("yy_MM_dd-HH_mm_ss").format(Date())
        val random = Random()
        val elapsedtime = if (isPhone) 140000 + random.nextInt(80000) else 2000000 + random.nextInt(500000)
        val isFullInt = if (isFull) 1 else 0
        // imei 由调用方给出（本机/手输/随机）；为空时退化到客户端自身的解析逻辑
        val effectiveImei = if (imei.isBlank()) genImei() else VivoImei.sanitize(imei).ifEmpty { genImei() }

        val p = LinkedHashMap<String, Any>()
        p["vgcNewActiveVer"] = ""
        p["nt"] = "WIFI"
        p["vgcSwVer"] = "1.1.1"
        p["fullVer"] = fullVer
        p["emmcid"] = ""
        p["sm1"] = "null"
        p["sm2"] = "null"
        p["model"] = codename
        p["hasVgc"] = 1
        p["vgcNewPassiveVer"] = ""
        p["ch"] = "N"
        p["gn"] = 0
        p["newActiveVer"] = ""
        p["version"] = versionLong
        p["st2"] = 0
        p["cu"] = "N"
        p["srm2"] = 0
        p["srm1"] = 0
        p["cy"] = "CN-ZH"
        p["sn2"] = "null"
        p["ne"] = "null"
        p["sn1"] = "null"
        p["public_model"] = modelSwVer
        p["newPassiveVer"] = ""
        p["hwVer"] = hwVer
        p["swVer"] = fullSwVersion
        p["language"] = "zh_CN"
        p["isMan"] = 1
        p["isFull"] = isFullInt
        p["protocalversion"] = "1.0"
        p["checkTrige"] = "MANUL"
        p["isstlifeover"] = "false"
        p["hwFingerprint"] = ""

        if (isPhone) {
            p["vgcCu"] = "V000"
            p["sf"] = 1
            p["si"] = "null"
            p["dType"] = "phone"
            p["s_n"] = "null"
            p["elapsedtime"] = elapsedtime
            p["st1"] = 100000 + random.nextInt(60000)
            p["imei"] = effectiveImei
            p["ms"] = 0
            p["mtype"] = "no"
            p["radiotype"] = "L"
        } else {
            p["romVersion"] = "Funtouch $androidVersion.0"
            p["occurTime"] = ts
            // 修复（同步自 Windows 版）：平板分支 vgcCu 必须为 "V000"，
            // 传 "NULL" 时服务器恒定返回 retcode=210（无更新），平板无法查询。
            p["vgcCu"] = "V000"
            p["battery"] = 69
            p["sf"] = 0
            p["si"] = ""
            p["oem"] = "${codename}_CN-ZH_FULL_SC_NULL"
            p["dType"] = "tablet"
            p["oemProjects"] = "$codename+${codename}B"
            p["verName"] = "1.1.1.1"
            p["elapsedtime"] = elapsedtime
            p["verCode"] = "000000001"
            p["st1"] = 0
            p["snp"] = sn
            p["imei"] = ""
            p["sdkVersion"] = 34
            p["isCharge"] = "false"
            p["ms"] = -1
            p["mtype"] = "FULL_SC"
            p["radiotype"] = "A"
        }

        // 尝鲜/公测/内测通道：改走 queryBetaOrTaste.do 的 taste 字段集。
        // 该接口只校验 7 个身份字段（model/hwVer/swVer/cy/cu/vgcCu/vgcSwVer），其余按
        // isFull 分两套最小集：增量=7 字段 + isFull=0；全量=7 字段 + emmcid + imei
        // （与指纹 app_info 一致）+ 全套 12 TASTE 字段 + TEE 指纹 + isFull=1，缺一返回空。
        val isTaste = channel != QueryChannel.NORMAL
        if (isTaste) {
            p.remove("isMan")
            p.remove("protocalversion")
            p.remove("checkTrige")
            p.remove("isstlifeover")
            // trigger 必须是 first（旧实现的 verfy 会让服务端不按尝鲜包返回）
            p["trigger"] = "first"
            p["manual"] = 1
            p["push"] = 0
            p["action"] = "all"
            p["isSupportVgcTaste"] = 1
            if (isFull) {
                // 全量专属 TASTE 字段（实测整套必带，单个加回不够）
                p["logVersionNegotiation"] = "5360"
                p["ram"] = "16"
                p["rom"] = "512"
                p["romVer"] = "OriginOS 7"
                p["isSupportShowNote"] = 1
                p["isCdma"] = 0
            }

            // 用户可编辑身份字段覆盖：留空则回退到按 codename 派生的默认口径。
            if (trial != null) {
                if (trial.model.isNotBlank()) p["model"] = trial.model
                if (trial.hwVer.isNotBlank()) p["hwVer"] = trial.hwVer
                if (trial.swVer.isNotBlank()) p["swVer"] = trial.swVer
                if (trial.cy.isNotBlank()) p["cy"] = trial.cy
                if (trial.cu.isNotBlank()) p["cu"] = trial.cu
                if (trial.vgcCu.isNotBlank()) p["vgcCu"] = trial.vgcCu
                // vgcSwVer 的旧默认值 1.1.1 是错的；尝鲜通道一律用 TrialIdentity 的 17.2.1
                p["vgcSwVer"] = trial.vgcSwVer.ifBlank { "17.2.1" }
                p["hwFingerprint"] = trial.hwFingerprint
                if (isFull) {
                    // 全量：emmcid/imei 必须与指纹 app_info 一致。优先从粘贴的指纹 JSON
                    // 自动提取（PC 版同款做法），手输值作为指纹里没带这些字段时的兜底。
                    val fpInfo = parseFingerprintAppInfo(trial.hwFingerprint)
                    p["emmcid"] = fpInfo["emmcid"]?.takeIf { it.isNotBlank() }
                        ?: trial.emmcid
                    p["imei"] = fpInfo["imei"]?.takeIf { it.isNotBlank() }
                        ?: trial.imei.ifBlank { effectiveImei }
                    fpInfo["model"]?.takeIf { it.isNotBlank() }?.let { p["model"] = it }
                    fpInfo["hwVer"]?.takeIf { it.isNotBlank() }?.let { p["hwVer"] = it }
                    Log.d(TAG, "全量参数: emmcid=${p["emmcid"]}, imei=${p["imei"]}, " +
                        "model=${p["model"]}, hwVer=${p["hwVer"]}（来源：指纹 app_info 优先）")
                }
            } else {
                // 未传可编辑参数时也要把错误的默认值纠正为实测口径
                p["vgcSwVer"] = "17.2.1"
                p["hwFingerprint"] = ""
            }
        }

        // 尝鲜通道必须逐值 URL 编码（与 PC 验证脚本 quote_plus 一致）：全量要带 TEE
        // 指纹 JSON，含 +/= 等字符，不编码会截断参数串导致服务端解析失败；
        // 主 check 保持历史不编码行为不动。
        val rawParams = if (isTaste) toWireParams(p.mapValues { it.value.toString() }) else joinParams(p)
        Log.d(TAG, "Request params (channel=${channel.value}): $rawParams")

        // 公测/内测先查询报名状态（beta/query 或 alpha/getAlphaState）
        if (channel == QueryChannel.BETA || channel == QueryChannel.ALPHA) {
            val betaParams = buildBetaBaseParams(
                model = codename,
                hwVer = hwVer,
                swVer = swVersion,
                cy = "CN-ZH",
                cu = "N",
                dType = if (isPhone) "phone" else "tablet",
                vgcCu = "V000",
                imei = effectiveImei,
                snp = sn,
                isPhone = isPhone,
                romVer = fullSwVersion
            ) + if (channel == QueryChannel.BETA) "&manual=1&push=0" else "&manual=1"
            val stateJson = if (channel == QueryChannel.BETA) {
                sendBetaRequest(betaParams, domain)
            } else {
                sendAlphaRequest(betaParams, domain)
            }
            Log.d(TAG, "${channel.value} state: $stateJson")
        }

        var updateResponse = if (isTaste) sendTasteRequest(rawParams, domain) else sendFreshEncryptedRequest(rawParams, domain)
        if (updateResponse.startsWith("[Error]")) {
            throw RuntimeException(updateResponse)
        }

        // 修复（同步自 Windows 版）：2025+ 新机型服务器只提供增量包（isFull=0），
        // 全量包查询恒返回 retcode=210。用户选择全量包但查询无更新时，
        // 自动改用增量包重试一次，避免误判"无更新"。
        // 注意：retcode 是 JSON 数字字段，extractJsonStr（按引号切串）取不到，必须用数字正则；
        // 且只接受恰为 210 的无更新码，不能用 contains("210") 子串匹配整段响应。
        val rc = extractRetcode(updateResponse)
        // 全量失败有两种表现，都回退到增量，但日志区分清楚，避免用户误以为"没有包"：
        //   ① retcode=210 —— 新机型服务器只提供增量包；
        //   ② 空 {"retcode":0} —— 尝鲜全量缺 emmcid/imei/全套 TASTE 字段或 TEE 指纹。
        val fullFailure = if (isFull) {
            when {
                rc == 210 -> "全量包无更新(retcode=210)"
                rc == 0 && isTaste && !updateResponse.contains("\"pkName\"") ->
                    "尝鲜全量返回空响应（多半缺 emmcid/imei/全套 TASTE 字段或 TEE 指纹）"
                else -> null
            }
        } else null
        if (fullFailure != null) {
            Log.i(TAG, "$fullFailure，自动改增量包重试")
            p["isFull"] = 0
            val incParams = if (isTaste) toWireParams(p.mapValues { it.value.toString() }) else joinParams(p)
            val incResp = if (isTaste) sendTasteRequest(incParams, domain) else sendFreshEncryptedRequest(incParams, domain)
            if (!incResp.startsWith("[Error]")) {
                updateResponse = incResp
            }
        }

        return parseResult(updateResponse, isPhone, modelSwVer, codename, swVersion, channel, domain)
    }

    /**
     * 粘贴参数查询：使用来自真实设备的检查更新明文参数（vivo-hooker「复制明文参数」产物）
     * 原样加密发送，服务器按该设备的身份（含真实 hwFingerprint/imei/emmcid）返回更新。
     * 全量包查询 retcode=210 时自动改增量重试（与 [query] 同策略）。
     */
    fun queryFromParams(pasted: String, domain: Domain = Domain.CN): VivoOtaResult {
        val pairs = parsePastedParams(pasted)
        var response = sendFreshEncryptedRequest(toWireParams(pairs), domain)
        if (response.startsWith("[Error]")) {
            throw RuntimeException(response)
        }
        val rc = extractRetcode(response)
        if (pairs["isFull"] == "1" && rc == 210) {
            Log.i(TAG, "全量包无更新(retcode=210)，自动改增量包重试")
            val incPairs = LinkedHashMap(pairs)
            incPairs["isFull"] = "0"
            val incResp = sendFreshEncryptedRequest(toWireParams(incPairs), domain)
            if (!incResp.startsWith("[Error]")) {
                response = incResp
            }
        }
        val dType = pairs["dType"] ?: "phone"
        return parseResult(
            updateResponse = response,
            isPhone = dType == "phone",
            modelSwVer = pairs["public_model"] ?: "",
            codename = pairs["model"] ?: "",
            swVersion = pairs["swVer"] ?: "",
            channel = QueryChannel.NORMAL,
            domain = domain
        )
    }

    /** 明文键值对 → 线上形态（值 URL 编码；与 Updater 的 URLEncoder 规则一致，空格编码为 +）。 */
    private fun toWireParams(pairs: Map<String, String>): String =
        pairs.entries.joinToString("&") { (k, v) ->
            "$k=" + URLEncoder.encode(v, "UTF-8")
        }

    /** 公测/内测共用参数集，与 PC 版 buildBetaBaseParams 对应。 */
    private fun buildBetaBaseParams(
        model: String, hwVer: String, swVer: String,
        cy: String, cu: String, dType: String, vgcCu: String,
        imei: String, snp: String, isPhone: Boolean, romVer: String
    ): String {
        val sb = StringBuilder()
        sb.append("model=").append(model)
        sb.append("&hwVer=").append(hwVer)
        sb.append("&swVer=").append(swVer)
        sb.append("&cy=").append(cy)
        sb.append("&cu=").append(cu)
        sb.append("&dType=").append(dType)
        sb.append("&vgcCu=").append(vgcCu)
        sb.append(if (isPhone) "&imei=$imei" else "&snp=$snp")
        sb.append("&romVer=").append(romVer)
        return sb.toString()
    }

    private fun parseResult(
        updateResponse: String,
        isPhone: Boolean,
        modelSwVer: String,
        codename: String,
        swVersion: String,
        channel: QueryChannel = QueryChannel.NORMAL,
        domain: Domain = Domain.CN
    ): VivoOtaResult {
        Log.d(TAG, "Raw OTA response: $updateResponse")

        val updateVersion = extractJsonStr(updateResponse, "version\":\"")
        val pkName = extractJsonStr(updateResponse, "pkName\":\"")
        val pkLen = extractJsonStr(updateResponse, "pkLen\":\"")
        val sizeMb = try { (pkLen.toLong() / 1048576).toString() } catch (_: Exception) { "" }

        var downloadUrl = ""

        val changelogUrl = extractJsonStr(updateResponse, "h5Url\":\"").let {
            if (it == "(Not found)") "" else it.replace("\\/", "/").let(::changelogDataUrl)
        }
        Log.d(TAG, "Changelog URL: '$changelogUrl'")

        val securityPatch = extractField(updateResponse, listOf(
            "securityPatch", "securityPath", "spVersion", "secPatch", "securityVersion", "secPatchDate", "security_patch"
        ))
        val updateDate = extractField(updateResponse, listOf(
            "createTime", "updateTime", "releaseTime", "publishTime", "upgradeTime", "pubdate", "submitTime"
        ))
        val md5 = extractField(updateResponse, listOf("md5", "fileMd5", "pkMd5"))

        Log.d(TAG, "Security patch: '$securityPatch', Update date: '$updateDate', MD5: '$md5'")

        val pkUrl = extractPkUrl(updateResponse)
        if (pkUrl != null) {
            try {
                val queryStart = pkUrl.indexOf("?")
                val redirParams = if (queryStart >= 0) pkUrl.substring(queryStart + 1) else pkUrl
                val redirRes = requestRedirPost(redirParams, domain)
                Log.d(TAG, "Redir response: $redirRes")
                val dataIdx = redirRes.indexOf("\"data\":\"")
                if (dataIdx >= 0) {
                    val urlStart = dataIdx + 8
                    val urlEnd = redirRes.indexOf("\"", urlStart)
                    if (urlEnd > urlStart) {
                        downloadUrl = redirRes.substring(urlStart, urlEnd).replace("\\/", "/")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "redirPost failed: ${e.message}")
            }
        }

        // redirPost 未给出地址（无 pk / 请求失败 / data 缺失）时，按包名回退到固定的 CDN 下载地址
        if (downloadUrl.isEmpty()) {
            downloadUrl = fallbackDownloadUrl(pkName)
            if (downloadUrl.isNotEmpty()) {
                Log.d(TAG, "downloadUrl empty, fallback to: $downloadUrl")
            }
        }

        return VivoOtaResult(
            updateVersion = updateVersion,
            filename = pkName,
            fileSizeBytes = pkLen,
            fileSizeMb = sizeMb,
            downloadUrl = downloadUrl,
            changelogUrl = changelogUrl,
            securityPatch = securityPatch,
            updateDate = updateDate,
            md5 = md5,
            channel = channel.value,
            rawResponse = updateResponse
        )
    }

    private fun joinParams(params: Map<String, Any>): String {
        return params.entries.joinToString("&") { "${it.key}=${it.value}" }
    }

    /** 生成 15 位 IMEI：优先使用系统属性 IMEI，长度不足 15 位则随机生成。 */
    private fun genImei(): String {
        val fromProp = System.getProperty("IMEI", "").trim()
        if (fromProp.length == 15 && fromProp.all { it.isDigit() }) {
            return fromProp
        }
        val sb = StringBuilder(15)
        val rand = Random()
        for (i in 0 until 15) sb.append(rand.nextInt(10))
        return sb.toString()
    }

    /** 兜底下载地址：`PK_BASE_URL` + 包名。包名缺失/为 "(Not found)" 时返回空串。 */
    private fun fallbackDownloadUrl(pkName: String): String {
        val name = pkName.trim().trimStart('/')
        if (name.isEmpty() || name == "(Not found)") return ""
        return PK_BASE_URL + name
    }

    private fun extractPkUrl(json: String): String? {
        val url = extractJsonStr(json, "pk\":\"")
        return if (url == "(Not found)") null else url
    }

    private fun extractJsonStr(json: String, key: String): String {
        val idx = json.indexOf(key)
        if (idx < 0) return "(Not found)"
        val start = idx + key.length
        val end = json.indexOf('"', start)
        if (end < 0) {
            val end2 = json.indexOf(',', start)
            val end3 = json.indexOf('}', start)
            val realEnd = if (end2 in start until end3) end2 else end3
            return if (realEnd < 0) json.substring(start) else json.substring(start, realEnd).trim()
        }
        return json.substring(start, end)
    }

    /** 提取 retcode（兼容 "retcode":210 与 "retcode":"210" 两种形态）；extractJsonStr 按引号切串取不到数字字段。 */
    private fun extractRetcode(json: String): Int? =
        Regex("\"retcode\"\\s*:\\s*\"?(-?\\d+)").find(json)?.groupValues?.get(1)?.toIntOrNull()

    private fun extractFirstAvailable(json: String, keys: List<String>): String {
        for (key in keys) {
            val value = extractJsonStr(json, key)
            if (value != "(Not found)" && value.isNotEmpty()) {
                return value
            }
        }
        return ""
    }

    private fun extractField(json: String, fieldNames: List<String>): String {
        for (name in fieldNames) {
            val strKey = "\"$name\":\""
            val strIdx = json.indexOf(strKey)
            if (strIdx >= 0) {
                val start = strIdx + strKey.length
                val end = json.indexOf('"', start)
                if (end > start) {
                    val value = json.substring(start, end).trim()
                    if (value.isNotEmpty()) return value
                }
            }
            val numKey = "\"$name\":"
            val numIdx = json.indexOf(numKey)
            if (numIdx >= 0) {
                val start = numIdx + numKey.length
                var s = start
                while (s < json.length && json[s].isWhitespace()) s++
                if (s < json.length && json[s] != ',' && json[s] != '}' && json[s] != ']' && json[s] != 'n') {
                    val end = json.indexOfAny(charArrayOf(',', '}', ']'), s)
                    val realEnd = if (end < 0) json.length else end
                    val value = json.substring(s, realEnd).trim().removeSurrounding("\"")
                    if (value.isNotEmpty() && value != "0" && value != "null") return value
                }
            }
        }
        return ""
    }

    // ================================================================
    // Protocol: encrypt → package → base64url
    // ================================================================

    private fun encryptToJvq(plaintext: String): String {
        val encrypted = VivoCrypto.encrypt(plaintext.toByteArray(StandardCharsets.UTF_8))
            ?: throw RuntimeException("Encryption failed")
        val pkg = buildProtocolPackage(5, 2, TOKEN_NATIVE, encrypted)
        return base64UrlEncode(pkg)
    }

    private fun decryptResponse(responseB64: String): String {
        val fullPackage = base64UrlDecode(responseB64)
        val encryptedBody = extractEncryptedBody(fullPackage)
        val decrypted = VivoCrypto.decrypt(encryptedBody)
            ?: throw RuntimeException("Decryption failed")
        // 修复（同步自 Windows 版）：服务器错误消息（如 retcode=210 的 "无更新"）是 GBK 编码，
        // 直接按 UTF-8 解码会乱码。先做严格 UTF-8 校验，失败再回退 GBK。
        return decrypted.decodeWithFallback()
    }

    /** 严格 UTF-8 解码，失败回退 GBK（Android 自带 Charset GBK 支持）。 */
    private fun ByteArray.decodeWithFallback(): String {
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(this)).toString()
        } catch (_: Exception) {
            // 严格 UTF-8 解码失败（GBK 编码的错误消息）→ 回退 GBK
            try {
                String(this, java.nio.charset.Charset.forName("GBK"))
            } catch (_: Exception) {
                String(this, StandardCharsets.ISO_8859_1)
            }
        }
    }

    private fun buildProtocolPackage(type: Int, keyVersion: Int, token: String, data: ByteArray): ByteArray {
        val tokenBytes = token.toByteArray(StandardCharsets.UTF_8)
        val headerTotalLen = 16 + tokenBytes.size

        val headerFieldBos = java.io.ByteArrayOutputStream()
        val headerFieldDos = DataOutputStream(headerFieldBos)
        headerFieldDos.writeShort(1)
        headerFieldDos.writeByte(tokenBytes.size)
        headerFieldDos.write(tokenBytes)
        headerFieldDos.writeShort(keyVersion)
        headerFieldDos.writeByte(type)
        val headerFieldBytes = headerFieldBos.toByteArray()

        val crc32 = CRC32()
        crc32.update(headerFieldBytes)

        val bos = java.io.ByteArrayOutputStream()
        val dos = DataOutputStream(bos)
        dos.writeShort(headerTotalLen)
        dos.writeLong(crc32.value)
        dos.write(headerFieldBytes)
        dos.write(data)
        return bos.toByteArray()
    }

    private fun extractEncryptedBody(fullPackage: ByteArray): ByteArray {
        val dis = DataInputStream(ByteArrayInputStream(fullPackage))
        val headerLen = dis.readUnsignedShort()
        val payloadLen = fullPackage.size - headerLen
        val payload = ByteArray(payloadLen)
        System.arraycopy(fullPackage, headerLen, payload, 0, payloadLen)
        return payload
    }

    private fun base64UrlEncode(data: ByteArray): String {
        return java.util.Base64.getUrlEncoder().encodeToString(data)
    }

    private fun base64UrlDecode(data: String): ByteArray {
        val decoded = URLDecoder.decode(data, "UTF-8").replace('-', '+').replace('_', '/')
        val pad = 4 - decoded.length % 4
        val padded = if (pad != 4) decoded + "=".repeat(pad) else decoded
        return java.util.Base64.getDecoder().decode(padded)
    }

    // ================================================================
    // HTTP
    // ================================================================

    private fun sendFreshEncryptedRequest(plaintext: String, domain: Domain): String {
        val jvqParam = encryptToJvq(plaintext)
        val response = httpPost(domain.url("/vgc/v2/getVgcAndPatch.do"), "jvq_param=$jvqParam")
        return if (!response.startsWith("ACw") && !response.startsWith("ACo")) {
            "[Error] $response"
        } else {
            decryptResponse(response)
        }
    }

    private fun requestRedirPost(params: String, domain: Domain): String {
        val jvqParam = encryptToJvq(params)
        val response = httpPost(domain.url("/pk/redirPost.do"), "jvq_param=$jvqParam")
        return if (!response.startsWith("ACw") && !response.startsWith("ACo")) {
            "[Error] $response"
        } else {
            decryptResponse(response)
        }
    }

    // 尝鲜/公测/内测通道取包：queryBetaOrTaste.do（合并查询，data.type=2 才是 trial 尝鲜包）。
    // 17.2.15.3 只从这里返回，主 check getVgcAndPatch.do 给不了它。
    // 端点用双斜杠 //beta，与真机抓包/PC 验证脚本一致。
    private fun sendTasteRequest(plaintext: String, domain: Domain): String {
        val jvqParam = encryptToJvq(plaintext)
        val response = httpPost(domain.url("//beta/queryBetaOrTaste.do"), "jvq_param=$jvqParam")
        return if (!response.startsWith("ACw") && !response.startsWith("ACo")) {
            "[Error] $response"
        } else {
            decryptResponse(response)
        }
    }

    // 公测报名状态查询（beta/query）
    private fun sendBetaRequest(params: String, domain: Domain): String {
        val jvqParam = encryptToJvq(params)
        val response = httpPost(domain.url("/beta/query"), "jvq_param=$jvqParam")
        return if (!response.startsWith("ACw") && !response.startsWith("ACo")) {
            "[Error] $response"
        } else {
            decryptResponse(response)
        }
    }

    // 内测报名状态查询（alpha/getAlphaState）
    private fun sendAlphaRequest(params: String, domain: Domain): String {
        val jvqParam = encryptToJvq(params)
        val response = httpPost(domain.url("/alpha/getAlphaState"), "jvq_param=$jvqParam")
        return if (!response.startsWith("ACw") && !response.startsWith("ACo")) {
            "[Error] $response"
        } else {
            decryptResponse(response)
        }
    }

    private fun httpPost(urlString: String, body: String): String {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("User-Agent", "okhttp/4.3.23")
        conn.setRequestProperty("Host", url.host)
        conn.setRequestProperty("Connection", "Keep-Alive")
        conn.setRequestProperty("Accept-Encoding", "gzip")
        conn.doOutput = true

        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }

        val code = conn.responseCode
        val is_ = if (code >= 400) conn.errorStream else conn.inputStream
        val inputStream = if ("gzip" == conn.contentEncoding) GZIPInputStream(is_) else is_

        val resp = StringBuilder()
        BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) resp.append(line)
        }
        return resp.toString()
    }

    fun fetchChangelog(url: String): String? {
        if (url.isEmpty()) return null
        return try {
            val response = httpGet(url)
            Log.d(TAG, "Changelog response (${response.length} chars): ${response.take(500)}")
            if (response.trimStart().startsWith("{")) {
                parseChangelogJson(response)
            } else if (response.trimStart().startsWith("<")) {
                parseChangelogHtml(response)
            } else {
                response.trim()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Changelog fetch failed: ${e.message}")
            null
        }
    }

    private fun httpGet(urlString: String): String {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        val code = conn.responseCode
        val is_ = if (code >= 400) conn.errorStream else conn.inputStream
        val inputStream = if ("gzip" == conn.contentEncoding) GZIPInputStream(is_) else is_
        val resp = StringBuilder()
        BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) resp.append(line)
        }
        return resp.toString()
    }

    private fun parseChangelogJson(jsonText: String): String {
        val data = JSONObject(jsonText)
        val lines = mutableListOf<String>()

        data.optString("headContent", "").takeIf { it.isNotBlank() }?.let { lines.add(it) }

        val body = data.optJSONArray("body") ?: return lines.joinToString("\n")
        for (i in 0 until body.length()) {
            val item = body.optJSONObject(i) ?: continue
            appendChangelogSection(item, lines)
        }
        return lines.joinToString("\n").trim()
    }

    private fun appendChangelogSection(item: JSONObject, lines: MutableList<String>, level: Int = 0) {
        val title = item.optString("title", "").trim()
        if (title.isNotEmpty()) {
            if (lines.isNotEmpty() && lines.last().isNotEmpty()) lines.add("")
            lines.add(title)
        }

        val descContents = item.optJSONArray("descContents")
        if (descContents != null) {
            for (j in 0 until descContents.length()) {
                val entry = descContents.opt(j) ?: continue
                when (entry) {
                    is String -> if (entry.trim().isNotEmpty()) lines.add("  • ${entry.trim()}")
                    is JSONObject -> {
                        val content = entry.optString("content", "").ifEmpty { entry.optString("text", "") }
                        if (content.trim().isNotEmpty()) lines.add("  • ${content.trim()}")
                    }
                }
            }
        }

        val contentArr = item.optJSONArray("content")
        if (contentArr != null && descContents == null) {
            for (j in 0 until contentArr.length()) {
                val v = contentArr.opt(j)?.toString()?.trim()
                if (!v.isNullOrEmpty()) lines.add("  • $v")
            }
        }

        val children = item.optJSONArray("children")
        if (children != null) {
            for (k in 0 until children.length()) {
                val child = children.optJSONObject(k) ?: continue
                appendChangelogSection(child, lines, level + 1)
            }
        }
    }

    private fun parseChangelogHtml(html: String): String {
        var text = html
        text = text.replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("<head[^>]*>[\\s\\S]*?</head>", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", RegexOption.IGNORE_CASE), "\n")
        text = text.replace(Regex("<[^>]+>"), "")
        text = text.replace("&nbsp;", " ")
        text = text.replace("&amp;", "&")
        text = text.replace("&lt;", "<")
        text = text.replace("&gt;", ">")
        text = text.replace("&quot;", "\"")
        text = text.replace("&#39;", "'")
        text = text.replace(Regex("&#[0-9]+;"), "")
        text = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n").trim()
        return text
    }
}

/**
 * 尝鲜查询的可编辑身份参数。
 *
 * `model`/`hwVer`/`swVer`/`cy`/`cu`/`vgcCu`/`vgcSwVer` 7 个字段是 queryBetaOrTaste.do
 * 服务端必填且必须正确的值；留空时回退到由设备信息拼装的默认口径。
 * `imei`/`emmcid`/`hwFingerprint` 只在全量模式（isFull=1）需要，且 imei/emmcid
 * 必须与指纹 app_info 一致；增量模式不需要这三项。
 */
data class TrialIdentity(
    val model: String = "",
    val hwVer: String = "",
    val swVer: String = "",
    val cy: String = "CN-ZH",
    val cu: String = "N",
    val vgcCu: String = "V000",
    val vgcSwVer: String = "17.2.1",
    val imei: String = "",
    val emmcid: String = "",
    val hwFingerprint: String = ""
)

private typealias JSONObject = org.json.JSONObject
