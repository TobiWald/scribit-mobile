#!/bin/bash
# Rauchtest im Emulator: App starten, Beispiel wählen, AR öffnen, Haken setzen.
mkdir -p shots; P=de.tobiwald.scribitmobile
s() { adb exec-out screencap -p > shots/$1.png; }
tap() { # Beschriftung im UI-Baum suchen und antippen
  adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull -q /sdcard/u.xml u.xml
  python3 - "$1" <<'P'
import re,sys,subprocess
t=open('u.xml',encoding='utf8').read()
for m in re.finditer(r'<node [^>]*>',t):
    n=m[0]
    if re.search(r'(text|content-desc)="[^"]*'+re.escape(sys.argv[1]),n):
        a=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',n)[1])));subprocess.run(['adb','shell','input','tap',str((a[0]+a[2])//2),str((a[1]+a[3])//2)]);print('tap',sys.argv[1],a);break
else: print('NICHT GEFUNDEN',sys.argv[1])
P
  sleep 2; }
p() { adb shell input tap $1 $2; }
adb root; sleep 3; adb wait-for-device
adb install -r app/build/outputs/apk/release/app-release.apk
adb install -r arc/*.apk
for p in CAMERA POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p; done
adb shell pm grant com.google.ar.core android.permission.CAMERA
adb logcat -c
adb shell am start -W -n $P/.MainActivity; sleep 9; s 01-start
p 540 1960; sleep 7; s 02-herz
p 324 2250; sleep 3; s 03-wand
p 540 2250; sleep 2; s 04-ar; p 540 1770; p 540 1850; sleep 12; s 05-arcore
walk() { adb emu automation play Walk_to_image_room; }
walk; sleep 9; s 06-gelaufen
tap "Hier setzen"; s 07-links
walk; for i in 1 2 3 4 5; do sleep 1; tap "Hier setzen"; done; s 08-rechts
walk; for i in 1 2 3; do sleep 1; tap "Hier setzen"; done; s 09-rechts
tap "Gemessenen"; s 10-roboter; tap "Überspringen"; s 11-ansicht
walk; sleep 8; s 12-ansicht; tap "Abspielen"; sleep 5; s 13-spielt; walk; sleep 4; s 14-spielt
adb logcat -d | grep -E "ScribitAR|AndroidRuntime|chromium.*CONSOLE|ARCore.*E |FATAL" | tail -80 > shots/log.txt
adb logcat -d | grep -v -E 'uiautomator|OomAdj' > shots/log-voll.txt; adb logcat -b crash -d > shots/crash.txt; adb logcat -b events -d | grep -iE 'am_(crash|anr|proc_died|kill)|finish' > shots/events.txt
exit 0
