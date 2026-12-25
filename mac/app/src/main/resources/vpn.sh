# The part of Tunely's VPN that needs an administrator: a tunnel interface, its routes, and the DNS
# server of the Mac. Vpn.kt starts it with macOS's own password question, and talks to it through a
# pipe. It ends with Tunely, however that ends, and then puts everything back.
#
# Anyone could write to the pipe, so it only takes words it knows, IPv4 addresses and the paths or
# names of programs. The program it runs is its own copy, checked first, and the config is made here.
#
#   up <number> <names|servers> <routes 1-3> [address that stays outside | app=<1-99>:<program>]...
#
# A program with app= comes to the proxy with that number as its login. A path that ends with / is all
# in that folder. Spaces are %20 and percent signs %25.
#   down <number>
#   quit
#
# It answers in $dir/status: <number> <up|down|failed> [why]
PATH=/usr/bin:/bin:/usr/sbin:/sbin
umask 022
dir=$1 app=$2 pipe=$3 program=$4 sum=$5 port=$6 dns=$7
shift 7
routes=("$@") # each a list for the config: "1.0.0.0/8","2.0.0.0/7"
key=State:/Network/Service/app.tunely.vpn

say() { printf '%s\n' "$*" > "$dir/status.new" && mv "$dir/status.new" "$dir/status"; }

# What an earlier run left, if it was killed.
for old in /var/run/tunely.*; do
    [ -d "$old" ] || continue
    kill -0 "${old##*.}" 2>/dev/null && [ "$old" != "$dir" ] && continue
    pkill -f "^$old/xray " 2>/dev/null
    rm -rf "$old"
done
mkdir "$dir" || exit 1
cat "$program" > "$dir/xray"
if [ "$(shasum -a 256 "$dir/xray" | cut -d' ' -f1)" != "$sum" ]; then
    say "0 failed Xray is not the one that came with Tunely"
    exit 1
fi
chmod 755 "$dir/xray"

pid= name= mode= range= outside=() apps=() router= number=0 wanted= starts=0 since=0

config() {
    local sniff= more= rules= extra= app n last= end=']}'
    # They come in the order of their numbers: a proxy and a rule for each number.
    for app in ${apps[@]+"${apps[@]}"}; do
        n=${app%%:*}
        if [ "$n" = "$last" ]; then
            rules="$rules,\"${app#*:}\""
        else
            more="$more,{\"tag\":\"app$n\",\"protocol\":\"socks\",\"settings\":{\"servers\":[{\"address\":\"127.0.0.1\",\"port\":$port,\"users\":[{\"user\":\"$n\",\"pass\":\"-\"}]}]}}"
            rules="$rules${last:+$end},{\"inboundTag\":[\"tun\"],\"outboundTag\":\"app$n\",\"process\":[\"${app#*:}\""
            last=$n
        fi
    done
    rules="$rules${last:+$end}"
    if [ "$mode" = names ]; then
        # Names get a stand-in address here, and the connection gets the name. So they are looked up at the other end.
        sniff=',"sniffing":{"enabled":true,"destOverride":["fakedns"],"metadataOnly":true}'
        more="$more"',{"tag":"dns","protocol":"dns","settings":{"rules":[{"action":"hijack","qType":"1,28"},{"action":"return","rCode":0}]}}'
        extra=',"fakedns":[{"ipPool":"100.64.0.0/10","poolSize":10000}],"dns":{"servers":["fakedns"],"queryStrategy":"UseIPv4"}'
        rules='{"inboundTag":["tun"],"port":53,"outboundTag":"dns"}'"$rules"
    fi
    cat <<END
{"log":{"loglevel":"warning"},
 "inbounds":[{"tag":"tun","protocol":"tun","port":0,"settings":{"name":"$name","mtu":4064,"gateway":["198.18.0.5/29"],
  "autoSystemRoutingTable":[${routes[$range]}]}$sniff}],
 "outbounds":[{"tag":"front","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":$port}]}}$more]$extra,
 "routing":{"rules":[${rules#,}]}}
END
}

flush() {
    dscacheutil -flushcache
    killall -HUP mDNSResponder 2>/dev/null
}

# Keyhan's own small Linux can't be told to leave beside the tunnel, so its servers get a route.
keep_outside() {
    [ ${#outside[@]} -gt 0 ] || return
    local now
    now=$(printf 'show State:/Network/Global/IPv4\n' | scutil | awk '$1 == "Router" {print $3}')
    [ "$now" = "$router" ] && return
    let_in
    router=$now
    [ -n "$router" ] || return
    for ip in "${outside[@]}"; do route -n add -host "$ip" "$router" > /dev/null 2>&1; done
}

let_in() {
    [ -n "$router" ] && for ip in "${outside[@]}"; do route -n delete -host "$ip" "$router" > /dev/null 2>&1; done
    router=
}

start() {
    local n=60 i
    while ifconfig "utun$n" > /dev/null 2>&1; do n=$((n + 1)); done
    name=utun$n
    config > "$dir/config.json"
    keep_outside
    "$dir/xray" run -c "$dir/config.json" > "$dir/log" 2>&1 < /dev/null 3>&- &
    pid=$!
    for ((i = 0; i < 100; i++)); do
        kill -0 "$pid" 2>/dev/null || break
        if route -n get "$dns" 2>/dev/null | grep -q "interface: $name\$"; then
            printf 'd.init\nd.add ServerAddresses * %s\nd.add SupplementalMatchDomains * ""\nset %s/DNS\n' "$dns" "$key" | scutil > /dev/null
            flush
            return 0
        fi
        sleep 0.1
    done
    stop
    return 1
}

stop() {
    [ -n "$pid" ] || return
    printf 'remove %s/DNS\n' "$key" | scutil > /dev/null
    kill "$pid" 2>/dev/null
    local i
    for ((i = 0; i < 20; i++)); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.1
    done
    # One that hangs does not listen.
    [ "$i" -lt 20 ] || kill -KILL "$pid" 2>/dev/null
    wait "$pid" 2>/dev/null
    pid=
    let_in
    flush
}

try() {
    starts=$((starts + 1)) since=$SECONDS
    if start; then say "$number up $name"; else say "$number failed $(tail -1 "$dir/log" | cut -c1-300)"; fi
}

trap 'stop; rm -rf "$dir"' EXIT
trap 'exit 0' TERM INT HUP
exec 3<> "$pipe" || exit 1
say "0 down"

while kill -0 "$app" 2>/dev/null; do
    if ! IFS= read -r -t 2 -u 3 line; then
        [ -n "$wanted" ] || continue
        if ! kill -0 "$pid" 2>/dev/null; then
            # It ended by itself: again, but not forever if it never stays.
            stop
            [ $((SECONDS - since)) -ge 60 ] && starts=0
            if [ $starts -lt 20 ]; then
                try
            else
                wanted=
                say "$number failed The VPN's interface keeps ending: $(tail -1 "$dir/log" | cut -c1-300)"
            fi
        else
            keep_outside
        fi
        continue
    fi
    read -r -a words <<< "$line"
    case "${words[1]}" in ''|*[!0-9]*) [ "${words[0]}" = quit ] && break; continue ;; esac
    case "${words[0]}" in
        up)
            case "${words[2]}" in names|servers) ;; *) continue ;; esac
            case "${words[3]}" in [1-3]) ;; *) continue ;; esac
            stop
            number=${words[1]} mode=${words[2]} range=$((words[3] - 1)) outside=() apps=() starts=0 wanted=yes
            for word in "${words[@]:4}"; do
                if [[ $word =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]]; then
                    outside+=("$word")
                elif [[ $word =~ ^app=[1-9][0-9]?:([A-Za-z0-9._-]+|/.*)$ ]]; then
                    word=${word#app=} word=${word//\%20/ } word=${word//\%25/%}
                    # Nothing that could end a string in the config.
                    case "$word" in *[\"\\]* | *[[:cntrl:]]*) ;; *) apps+=("$word") ;; esac
                fi
            done
            try
            ;;
        down)
            number=${words[1]} wanted=
            stop
            say "$number down"
            ;;
    esac
done
