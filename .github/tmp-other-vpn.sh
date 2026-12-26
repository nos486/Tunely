mkdir -p shots
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g tmpvpn/build/outputs/apk/debug/tmpvpn-debug.apk
say() { adb shell am broadcast -n app.tunely/.TmpReceiver --es do "$1" > /dev/null; sleep 2; }
pic() { adb exec-out screencap -p > shots/$1.png; adb shell uiautomator dump /sdcard/u.xml > /dev/null 2>&1; adb pull /sdcard/u.xml shots/$1.xml > /dev/null 2>&1; echo "== $1"; grep -oE '(text|content-desc)="[^"]+"' shots/$1.xml | head -30; }
tap() { xy=$(python3 - "$1" "shots/$2.xml" <<'P'
import re,sys
s=open(sys.argv[2]).read()
for n in re.findall(r'<node[^>]*>',s):
    if re.search('(text|content-desc)="(%s)"'%sys.argv[1],n,re.I):
        a=list(map(int,re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',n).groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
P
); echo "tap $1 at $xy"; [ -n "$xy" ] && adb shell input tap $xy; }
adb shell am start -n app.tunely/.ui.MainActivity; sleep 12
say add
adb shell am force-stop tmp.vpn; adb shell am start -n tmp.vpn/.Main; sleep 6; pic 0-probe; tap OK 0-probe; sleep 4
adb shell am start -n app.tunely/.ui.MainActivity; sleep 5
say other-on; pic 1-other-on
tap "Turn it off and connect" 1-other-on; sleep 4; pic 2-asked
tap "Cancel" 2-asked; sleep 3; pic 3-refused; say refused
adb shell am force-stop app.tunely; adb shell am start -n app.tunely/.ui.MainActivity; sleep 8; pic 4-again
tap "Turn it off and connect" 4-again; sleep 4; pic 5-asked
tap "OK" 5-asked; sleep 12; pic 6-connected; say connected
adb shell am force-stop tmp.vpn; adb shell am start -n tmp.vpn/.Main; sleep 6; pic 0-probe; tap OK 0-probe; sleep 4
adb shell am start -n app.tunely/.ui.MainActivity; sleep 5; pic 7-taken; say taken
tap "Turn it off and connect" 7-taken; sleep 12; pic 8-back; say back
adb shell appops set app.tunely GET_USAGE_STATS allow
tap "Disconnect" 8-back; sleep 5; pic 9-off; say off
adb logcat -d -s TMP Tunely AndroidRuntime | grep -vE 'net .*(CELLULAR|WIFI) Cap|TMP *: log|AndroidRuntime' | cut -c1-700 | tail -150
