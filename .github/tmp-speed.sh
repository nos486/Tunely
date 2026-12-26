mkdir -p shots
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n app.tunely/.ui.MainActivity
sleep 12
adb shell input keyevent HOME
look() { echo "== $1"; adb shell dumpsys notification --noredact | grep -E "android.(title|text|subText|bigText)=" | head -8; adb shell run-as app.tunely cat files/phone-usage.json; echo; adb shell cat /proc/net/dev | cut -c1-140; adb shell ls /sys/class/net; }
look before
adb shell "(curl -s -o /dev/null http://speed.cloudflare.com/__down?bytes=30000000 || (printf 'GET /__down?bytes=30000000 HTTP/1.0\r\nHost: speed.cloudflare.com\r\n\r\n'; sleep 15) | toybox nc speed.cloudflare.com 80 > /dev/null) ; echo done" &
sleep 1
for i in 1 2 3 4 5 6; do adb shell dumpsys notification --noredact | grep -m1 -E "android.title=.*↓"; sleep 0.5; done
adb exec-out screencap -p > shots/bar.png
wait
adb shell cmd statusbar expand-notifications || adb shell service call statusbar 1
sleep 4
adb exec-out screencap -p > shots/shade.png
adb shell cmd statusbar collapse || true
adb shell input keyevent 223
sleep 4
look "screen off (saved)"
adb logcat -d | grep -iE "Tunely|hidden" | grep -iE "tunely|TrafficStats" | tail -30
adb shell dumpsys activity services app.tunely | grep -E "ServiceRecord|isForeground"
(which convert || sudo apt-get install -qqy imagemagick) > /dev/null 2>&1
for n in bar shade; do convert shots/$n.png -gravity north -crop 100%x45%+0+0 +repage -resize 720x -quality 70 shots/$n.jpg; echo "PIC $n"; base64 -w 3000 shots/$n.jpg | sed 's/^/B64 /'; echo ENDPIC; done
