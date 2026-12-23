set -x
cd "$(mktemp -d)"; T=$PWD
curl -fsSLO https://github.com/XTLS/Xray-core/releases/download/v26.11.9/Xray-macos-arm64-v8a.zip && unzip -q *.zip xray
G() { printf "$1\n" | scutil; }
sw_vers; G 'show State:/Network/Global/IPv4'; G 'show State:/Network/Global/DNS'; netstat -rn -f inet | head -20
S=$(G 'show State:/Network/Global/IPv4' | awk '$1=="PrimaryService"{print $3}'); I=$(G 'show State:/Network/Global/IPv4' | awk '$1=="PrimaryInterface"{print $3}')
G "show State:/Network/Service/$S/DNS"; G "show Setup:/Network/Service/$S/DNS"
D=$(G "show State:/Network/Service/$S/DNS" | awk '$1=="0"{print $3;exit}'); D=${D:-8.8.8.8}
cat > out.json <<X
{"log":{"loglevel":"info","access":"$T/access.log"},"dns":{"servers":["$D"],"queryStrategy":"UseIPv4"},"inbounds":[{"listen":"127.0.0.1","port":31080,"protocol":"socks","settings":{"udp":true}}],
"outbounds":[{"protocol":"freedom","settings":{"domainStrategy":"UseIP","finalRules":[{"action":"allow"}]},"streamSettings":{"sockopt":{"interface":"$I"}}}]}
X
./xray run -c out.json > out.log 2>&1 & O=$!
sleep 2; curl -sS -m 10 --socks5-hostname 127.0.0.1:31080 https://www.gstatic.com/generate_204 -w '%{http_code}\n'
mkfifo pipe; exec 9<>pipe
A='"1.0.0.0/8","2.0.0.0/7","4.0.0.0/6","8.0.0.0/7","11.0.0.0/8","12.0.0.0/6","16.0.0.0/4","32.0.0.0/3","64.0.0.0/2","128.0.0.0/2","192.0.0.0/3","2000::/3"'
B='"0.0.0.0/0","::/0"'
sudo bash -c "$(cat $GITHUB_WORKSPACE/mac/app/src/main/resources/vpn.sh)" tunely /var/run/tunely.$$ $$ $T/pipe $T/xray $(shasum -a 256 xray | cut -d' ' -f1) 31080 198.18.0.2 "$A" "$B" "$B" > helper.log 2>&1 &
sleep 3; cat /var/run/tunely.$$/status
look() {
  cat /var/run/tunely.$$/status /var/run/tunely.$$/log
  ifconfig | grep -A6 utun6; netstat -rn -f inet | head -30; scutil --dns | head -40; cat /etc/resolv.conf
  : > access.log
  dscacheutil -q host -a name example.com
  dig +time=3 +tries=1 example.org A | head -20; dig +time=3 +tries=1 example.org HTTPS @198.18.0.2 | head -12
  curl -sS -m 10 https://api.ipify.org -w ' %{http_code} %{remote_ip}\n'
  python3 -c "
import socket;s=socket.create_connection(('github.com',443),8);print('py',s.getpeername(),s.getsockname())"
  ping -c 2 1.1.1.1
  cat access.log; tail -5 out.log
  G 'show State:/Network/Global/IPv4'
  sudo lsof -nP -iUDP:53 | head
}
echo "up 1 names 1" >&9; sleep 5; echo "=== NAMES"; look
echo "up 2 servers 2 9.9.9.9" >&9; sleep 6; echo "=== SERVERS"; look; route -n get 9.9.9.9
echo "=== real DNS server in the tunnel"
curl -sS -m 10 --resolve example.com:443:$(dig +short +time=3 example.com @8.8.8.8 | head -1) https://example.com -o /dev/null -w '%{http_code} %{remote_ip}\n'
echo "=== other way: DNS of the primary service"
G2="get State:/Network/Service/$S/DNS\nd.add ServerAddresses * 198.18.0.2\nset State:/Network/Service/$S/DNS"
echo "down 3" >&9; sleep 2; cat /var/run/tunely.$$/status; netstat -rn -f inet | head -12; scutil --dns | head -12
curl -sS -m 10 https://api.ipify.org -w ' %{http_code} after\n'
echo "up 4 names 1" >&9; sleep 5; cat /var/run/tunely.$$/status
printf "get State:/Network/Service/$S/DNS\nset State:/Network/Service/app.tunely.vpn/Before\nd.add ServerAddresses * 198.18.0.2\nset State:/Network/Service/$S/DNS\n" | sudo scutil; printf 'remove State:/Network/Service/app.tunely.vpn/DNS\n' | sudo scutil
sleep 1; scutil --dns | head -30; cat /etc/resolv.conf; dscacheutil -q host -a name example.net; curl -sS -m 10 https://www.wikipedia.org -o /dev/null -w '%{http_code} %{remote_ip}\n'
printf "get State:/Network/Service/app.tunely.vpn/Before\nset State:/Network/Service/$S/DNS\nremove State:/Network/Service/app.tunely.vpn/Before\n" | sudo scutil
echo "=== restart after a crash"; sudo pkill -f '^/var/run/tunely.*xray'; sleep 5; cat /var/run/tunely.$$/status; curl -sS -m 10 https://api.ipify.org -w ' %{http_code}\n'
echo quit >&9; sleep 2; ls -d /var/run/tunely.*; cat helper.log; netstat -rn -f inet | head -12; pgrep -fl xray
curl -sS -m 10 https://api.ipify.org -w ' %{http_code} end\n'
kill $O; exit 0
