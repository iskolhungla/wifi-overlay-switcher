#!/system/bin/sh
# Применяет политику MAC / удаление сетей к WifiConfigStore.xml ДО старта системы
# (пока Wi-Fi сервис не держит конфиг в памяти). Файл политики пишет приложение.
MODDIR=${0%/*}
D=/data/adb/wifioverlay
P=$D/mac_policy.txt
LOG=$D/apply.log
F=/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml
T=$D/store.new

[ -f "$P" ] || exit 0
mkdir -p "$D"
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }
[ -f "$F" ] || { log "нет $F"; exit 0; }

BB=/data/adb/magisk/busybox
[ -x "$BB" ] || BB=$(command -v busybox)
[ -n "$BB" ] || { log "нет busybox"; exit 0; }

n_in=$($BB grep -c '<Network>' "$F")
STAT=$($BB awk -f "$MODDIR/mac_policy.awk" "$P" "$F" 2>&1 >"$T")
log "awk: $STAT (в файле сетей: $n_in)"

n_out=$($BB grep -c '<Network>' "$T")
dropped=$(echo "$STAT" | $BB sed -n 's/.*dropped=\([0-9]*\).*/\1/p')
[ -z "$dropped" ] && dropped=0
last=$($BB tail -n 1 "$T")

if [ "$n_in" -lt 1 ] || [ "$last" != "</WifiConfigStoreData>" ] || [ $((n_in - dropped)) -ne "$n_out" ]; then
    log "проверка не пройдена (in=$n_in out=$n_out dropped=$dropped last=$last) — файл не тронут"
    rm -f "$T"
    exit 0
fi

if $BB cmp -s "$F" "$T"; then
    log "изменений нет"
else
    cp -f "$F" "$D/WifiConfigStore.xml.bak"
    cat "$T" > "$F" && log "применено" || log "ошибка записи"
fi
rm -f "$T"

# Удаление сетей — разовое: убираем строки F из политики.
$BB grep -v '^F' "$P" > "$P.tmp" && cat "$P.tmp" > "$P"
rm -f "$P.tmp"
exit 0
