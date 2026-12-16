#!/system/bin/sh
# vivo 尝鲜/内测身份参数采集脚本（需 root）
#
# 用途：在 root 手机上采集尝鲜接口 queryBetaOrTaste.do 所需的身份参数，
#       输出为每行 k=v 的明文参数，可直接粘贴到 VIVO OTA Tracker 的
#       「尝鲜身份参数」卡片，点「从剪贴板填入」自动解析填入。
#
# 用法（手机端 root 终端 / Termux）：
#   su -c 'sh /path/to/vivo_trial_params.sh'
# 用法（PC 端 adb，输出直接进 Windows 剪贴板）：
#   adb push scripts/vivo_trial_params.sh /data/local/tmp/
#   adb shell su -c 'sh /data/local/tmp/vivo_trial_params.sh' | clip
#
# 说明：TEE hwFingerprint 无法由脚本生成（TEE 签名），增量包不需要它；
#       全量包请用 vivo-hooker「复制明文参数」或另贴指纹 JSON。

getprop_val() {
    getprop "$1" 2>/dev/null | tr -d '\r\n'
}

MODEL=$(getprop_val ro.vivo.product.model)
if [ -z "$MODEL" ]; then
    MODEL=$(getprop_val ro.product.device)
fi

HWVER=$(getprop_val ro.vivo.hardware.version)
if [ -z "$HWVER" ]; then
    HWVER=$(getprop_val ro.hardware.bbk)
fi
if [ -z "$HWVER" ]; then
    HWVER="${MODEL}MA"
fi

SWVER=$(getprop_val ro.vivo.product.version.incremental)
if [ -z "$SWVER" ]; then
    BBK=$(getprop_val ro.build.version.bbk)
    SWVER=${BBK#*_A_}
fi
if [ -z "$SWVER" ]; then
    DISP=$(getprop_val ro.build.display.id)
    SWVER=${DISP#*_A_}
    if [ -n "$SWVER" ]; then
        SWVER="${SWVER}.V000L1"
    fi
fi

CY=$(getprop_val ro.product.country.region)
[ -n "$CY" ] || CY="CN-ZH"

CU=$(getprop_val ro.product.customize.bbk)
[ -n "$CU" ] || CU="N"

VGCCU=$(getprop_val ro.vgc.cust.name)
[ -n "$VGCCU" ] || VGCCU="V000"

VGCSWVER=$(getprop_val ro.vgc.cust.version)
if [ -z "$VGCSWVER" ]; then
    VGCSWVER=$(getprop_val persist.vivo.vgc.lastversion)
fi
[ -n "$VGCSWVER" ] || VGCSWVER="17.2.1"

EMMCID=""
if [ -r /sys/ufs/ufsid ]; then
    EMMCID=$(cat /sys/ufs/ufsid 2>/dev/null | tr -d ' \r\n')
fi
if [ -z "$EMMCID" ] && [ -r /sys/block/mmcblk0/device/cid ]; then
    EMMCID=$(cat /sys/block/mmcblk0/device/cid 2>/dev/null | tr -d ' \r\n')
fi

IMEI=""
PARCEL=$(service call iphonesubinfo 1 s16 com.android.shell 2>/dev/null)
if [ -n "$PARCEL" ]; then
    # 输出形如：0x00000000: 00000000 0000000f 00360038 00340035 '...'
    # 跳过前 2 个 word（状态码 + 长度）；每个 32 位 word 低 16 位在前、高 16 位在后，
    # 各取低字节拼成 UTF-16LE 字符串的 ASCII 十六进制，再 xxd -r -p 还原。
    HEXWORDS=$(printf '%s\n' "$PARCEL" | sed -n "s/^0x[0-9a-f]*: *\([0-9a-f ]*\) *'.*/\1/p" | tr -s ' ' '\n' | grep -E '^[0-9a-f]{8}$' | sed '1,2d')
    ASCIIHEX=$(printf '%s\n' "$HEXWORDS" | awk '{ for(i=1;i<=NF;i++){ w=$i; printf "%s%s", substr(w,7,2), substr(w,3,2) } }')
    if [ -n "$ASCIIHEX" ]; then
        IMEI=$(printf '%s' "$ASCIIHEX" | xxd -r -p 2>/dev/null | tr -d '\000\r\n')
    fi
    # 只接受 15 位纯数字（非 root 时可能解出报错串）
    case "$IMEI" in
        *[!0-9]*|"") IMEI="" ;;
    esac
    [ ${#IMEI} -eq 15 ] || IMEI=""
fi

echo "model=$MODEL"
echo "hwVer=$HWVER"
echo "swVer=$SWVER"
echo "cy=$CY"
echo "cu=$CU"
echo "vgcCu=$VGCCU"
echo "vgcSwVer=$VGCSWVER"
[ -n "$EMMCID" ] && echo "emmcid=$EMMCID"
[ -n "$IMEI" ] && echo "imei=$IMEI"
echo "isFull=0"
