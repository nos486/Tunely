mkdir -p shots
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb shell appops set app.tunely GET_USAGE_STATS allow
adb shell appops set app.tunely ACTIVATE_VPN allow
adb shell am start -n app.tunely/.ui.MainActivity
sleep 12
say() { adb shell am broadcast -n app.tunely/.TmpReceiver --es do "$1" > /dev/null; sleep 3; }
get() { echo "== $1"; adb shell "(printf 'GET /__down?bytes=$2 HTTP/1.0\r\nHost: speed.cloudflare.com\r\n\r\n'; sleep $3) | toybox nc speed.cloudflare.com 80 | wc -c"; }
pic() { adb exec-out screencap -p > shots/$1.png; }
say days
get "without VPN" 30000000 16
say off1
get "without VPN again" 20000000 14
say off2
pic home-off
say connect
sleep 12
say vpn0
get "through the VPN" 30000000 18
say vpn1
get "through the VPN again" 20000000 14
say vpn2
say direct
sleep 15
say direct0
get "around the VPN" 30000000 16
say direct1
pic home-direct
sleep 14
say direct2
adb logcat -d -s TMP Tunely | cut -c1-900 | tail -120
(which convert || (sudo apt-get update && sudo apt-get install -qqy imagemagick)) > /dev/null 2>&1
for n in home-off home-direct; do convert shots/$n.png -resize 540x -quality 65 shots/$n.jpg; echo "PIC $n"; base64 -w 3000 shots/$n.jpg | sed 's/^/B64 /'; echo ENDPIC; done
