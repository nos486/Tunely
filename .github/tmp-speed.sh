mkdir -p shots
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell appops set app.tunely GET_USAGE_STATS allow
adb shell appops set app.tunely ACTIVATE_VPN allow
adb shell am start -n app.tunely/.ui.MainActivity
sleep 20
adb shell appops get app.tunely
adb shell appops set app.tunely GET_USAGE_STATS allow
adb shell appops set app.tunely ACTIVATE_VPN allow
adb shell appops get app.tunely
say() { adb shell am broadcast -n app.tunely/.TmpReceiver --es do "$1" > /dev/null; sleep 3; }
get() { echo "== $1"; adb shell "(printf 'GET /__down?bytes=$2 HTTP/1.0\r\nHost: speed.cloudflare.com\r\n\r\n'; sleep $3) | toybox nc speed.cloudflare.com 80 | wc -c"; }
pic() { adb exec-out screencap -p > shots/$1.png; }
cat > /tmp/slow.py <<'P'
import socket, time
l = socket.create_server(("0.0.0.0", 8099))
while True:
    c, _ = l.accept()
    try:
        for i in range(700): c.sendall(b"x" * 100000); time.sleep(0.1)
    except OSError: pass
    c.close()
P
python3 /tmp/slow.py &
say days
say connect
sleep 12
say direct
adb shell input swipe 160 500 160 150 300
sleep 25
pic graph-idle
adb shell "sleep 60 | toybox nc 10.0.2.2 8099 | wc -c" &
sleep 40
pic graph-direct
say busy
adb shell input tap 160 625
sleep 4
pic apps-direct
say apps
adb logcat -d -s TMP Tunely | cut -c1-900 | tail -120
(which convert || (sudo apt-get update && sudo apt-get install -qqy imagemagick)) > /dev/null 2>&1
for n in graph-idle graph-direct apps-direct; do convert shots/$n.png -resize 540x -quality 65 shots/$n.jpg; echo "PIC $n"; base64 -w 3000 shots/$n.jpg | sed 's/^/B64 /'; echo ENDPIC; done
