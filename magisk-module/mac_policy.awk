# Правит WifiConfigStore.xml по файлу политики. Только POSIX-awk (работает и в busybox).
# Файл политики (1-й вход): строки
#   default=0|1|2|3|keep - значение MacRandomizationSetting для недоверенных сетей (3 = «авто» системы; keep = не менять)
#   T<TAB>ssid           - доверенная сеть (значение 0 = настоящий MAC)
#   M<TAB>ssid<TAB>mac   - постоянный подменный MAC сети (RandomizedMacAddress)
#   F<TAB>ssid           - забыть сеть (блок <Network> удаляется)
# SSID записаны в XML-экранировании (&quot; &amp; ...), как в самом файле.
NR==FNR {
    if ($0 ~ /^default=/) { def = substr($0, 9); next }
    t = substr($0, 1, 1); s = substr($0, 3)
    if (t == "M") {
        k = index(s, "\t")
        if (k > 1) macs[substr(s, 1, k - 1)] = substr(s, k + 1)
        next
    }
    if (t == "T") trusted[s] = 1
    else if (t == "F") forget[s] = 1
    next
}
/^[ \t]*<Network>/ { inn = 1; n = 0; ssid = ""; found = 0 }
inn {
    buf[++n] = $0
    if ($0 ~ /<string name="SSID">&quot;/) {
        s = $0
        sub(/^.*<string name="SSID">&quot;/, "", s)
        sub(/&quot;<\/string>.*$/, "", s)
        ssid = s
    }
    if ($0 ~ /<\/Network>/) {
        inn = 0
        nets++
        if (ssid != "" && (ssid in forget)) {
            dropped++
        } else {
            for (i = 1; i <= n; i++) {
                line = buf[i]
                if (def != "keep" && ssid != "" && line ~ /<int name="MacRandomizationSetting" value="[0-9]+" \/>/) {
                    want = (ssid in trusted) ? 0 : def
                    if (want ~ /^[0-3]$/ && line !~ ("value=\"" want "\"")) {
                        sub(/value="[0-9]+"/, "value=\"" want "\"", line)
                        changed++
                    }
                }
                if (ssid != "" && (ssid in macs) && !(ssid in trusted) &&
                    line ~ /<string name="RandomizedMacAddress">[^<]*<\/string>/ && line !~ (">" macs[ssid] "<")) {
                    sub(/>[^<]*<\/string>/, ">" macs[ssid] "</string>", line)
                    macset++
                }
                print line
            }
        }
        next
    }
    next
}
{ print }
END { printf "nets=%d changed=%d dropped=%d macset=%d\n", nets, changed, dropped, macset > "/dev/stderr" }
