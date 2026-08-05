# ThorGuard 🛡️

Systemomfattande annonsblockerare för Android — blockerar annonsdomäner i **alla** appar, inte bara webbläsaren. Även i spel.

## Funktioner
- 🕹️ **Stor på/av-knapp** som en TV-fjärrkontroll — grön = på, röd = av
- 🌐 **Blockerar i hela systemet** — alla appar, spel, webbläsare
- 🔒 **VPN-baserad** (samma metod som AdGuard/Blokada) — inget root behövs
- 📋 **~100 000 annonsdomäner** i blocklistan (StevenBlack/hosts)
- 🚫 Blockade domäner svarar med NXDOMAIN, övrig trafik går direkt som vanligt

## Så funkar det
Appen skapar ett lokalt VPN och sätter sig själv som DNS-server. Alla DNS-frågor från hela systemet passerar appen: annonsdomäner blockeras direkt, allt annat vidarebefordras till nätverkets egna DNS-servrar (med 1.1.1.1/8.8.8.8/9.9.9.9 som reserv) så att sökning och surf alltid fungerar. Övrig trafik rörs inte — inga onödiga omvägar, ingen VPN-fördröjning.

Första gången du trycker på knappen frågar Android om du godkänner VPN-anslutningen — tryck OK så är det klart.

## v1.3.0 — ROTORSAKEN till "ingen sida laddar" fixad
- **Grundorsaken till allt sedan v1.0:** DNS-serverns IP var SAMMA som tun-interfacets egen adress (10.1.10.1). Trafik till en lokal interface-adress levereras lokalt av kärnan och går ALDRIG in i tunneln → appen såg inga DNS-frågor → allt DNS dog → ingen sida laddade.
- **Fix:** DNS-servern har nu en egen IP (10.1.10.2) med egen route — exakt som PersonalDNSfilter gör (tun 10.0.2.15, DNS 10.10.10.10). Verifierat mot deras källkod.

## v1.2.0 — stabilitetsfixar
- **Sökning fungerar igen:** VPN:en kunde etableras två gånger (dubbel-establish) vilket dödade DNS-läsningen — VPN:en var "på" men alla DNS-frågor tysta. Nu guardat + läs-loopen återhämtar sig själv.
- **Av-knappen stänger alltid av:** explicit STOP-kommando, ingen zombie-omstart (START_NOT_STICKY), UI synkas med verkligheten.
- **DNS-reserv:** provar nätverkets egna DNS först, sedan 1.1.1.1 → 8.8.8.8 → 9.9.9.9, med ID-koll på svaren och SERVFAIL i stället för häng.

## Bygge
Manuellt Android-bygge (aapt2 + javac + d8 + zipalign + apksigner), ingen Gradle.

```bash
aapt2 compile --dir app/src/main/res -o build/res.zip
aapt2 link -o build/app.unsigned.apk -I $ANDROID_HOME/platforms/android-36/android.jar \
  --manifest app/src/main/AndroidManifest.xml -R build/res.zip --java build/gen \
  -A app/src/main/assets --auto-add-overlay
javac -source 8 -target 8 -d build/classes -classpath "$PLATFORM/android.jar" \
  build/gen/com/stamblock/app/R.java app/src/main/java/com/stamblock/app/*.java
d8 --release --lib $PLATFORM/android.jar --min-api 21 --output build/dex \
  build/classes/com/stamblock/app/*.class
cd build/dex && zip -j ../app.unsigned.apk classes.dex
zipalign -f 4 app.unsigned.apk app.aligned.apk
apksigner sign --ks stamblock.keystore --out stamblock.apk app.aligned.apk
```

## Blocklista
Uppdateras från [StevenBlack/hosts](https://github.com/StevenBlack/hosts):
```bash
curl -sL https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts \
  | grep "^0\.0\.0\.0 " | awk '{print $2}' | tr 'A-Z' 'a-z' | sort -u \
  > app/src/main/assets/blocklist.txt
```
