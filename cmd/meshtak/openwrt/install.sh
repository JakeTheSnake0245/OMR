#!/bin/bash
# Install, check or remove meshtak as a service on an OpenWrt-based mesh node: the Heltec HT-HD01, an OpenMANET
# Raspberry Pi image, or any other OpenWrt box on the mesh.
#
#   install.sh install   <host> [-b binary] [-i interface] [-p port] [-l address:port] [-a networks]
#   install.sh status    <host>
#   install.sh uninstall <host>
#
# <host> is the node's address (ssh as root). install finds the node's CPU type, takes the matching binary from
# ../dist (run ../build.sh first) unless you give one with -b, writes /usr/bin/meshtak and /etc/init.d/meshtak,
# enables the service and starts it. It changes no firewall, network or openmanetd setting.
#
#   -i interface   the mesh's interface (default br-ahwlan): meshtak listens on its address, lets its subnet connect
#   -p port        the port ATAK connects to (default 8088)
#   -l addr:port   listen on this one address instead (wins over -i and -p)
#   -a networks    networks allowed to connect, comma separated (default: the subnet of the interface)
#
# Giving any of -i -p -l -a writes /etc/meshtak.conf from them; with none, an existing file is left as it is and
# without one the defaults apply. Authentication is whatever `ssh root@<host>` does for you (set SSHPASS and have
# sshpass installed to use the node's password).
set -euo pipefail

mode=${1:-}
host=${2:-}
here=$(cd "$(dirname "$0")" && pwd)
usage() { sed -n '2,23p' "$0"; exit 2; }
[[ -n $mode && -n $host ]] || usage
shift 2

bin=""; iface=""; port=""; listen=""; allow=""
while getopts "b:i:p:l:a:" o; do
  case $o in
    b) bin=$OPTARG ;; i) iface=$OPTARG ;; p) port=$OPTARG ;; l) listen=$OPTARG ;; a) allow=$OPTARG ;;
    *) usage ;;
  esac
done

ssh_() {
  if [[ -n ${SSHPASS:-} ]]; then
    sshpass -e ssh -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR \
      -o PreferredAuthentications=password -o PubkeyAuthentication=no "root@$host" "$@"
  else
    ssh "root@$host" "$@"
  fi
}

# The Go architecture name for what the node runs, from OpenWrt's own architecture string.
node_arch() {
  local a
  a=$(ssh_ '. /etc/openwrt_release 2>/dev/null; echo "$DISTRIB_ARCH"')
  case $a in
    mipsel_*) echo mipsle ;;
    mips64el_*) echo mips64le ;;
    mips_*) echo mips ;;
    aarch64_*) echo arm64 ;;
    arm_*) echo arm ;;
    x86_64) echo amd64 ;;
    i386_*) echo 386 ;;
    *) echo "unknown architecture '$a': give the binary with -b" >&2; return 1 ;;
  esac
}

case $mode in
install)
  if [[ -z $bin ]]; then
    arch=$(node_arch)
    bin="$here/../dist/meshtak-linux-$arch"
    echo "node is $arch; using $bin"
  fi
  [[ -f $bin ]] || { echo "no binary at $bin: run cmd/meshtak/build.sh first, or give one with -b"; exit 2; }
  free_kb=$(ssh_ "df /overlay 2>/dev/null | awk 'NR==2 {print \$4}'")
  size_kb=$(( $(wc -c < "$bin") / 1024 + 1 ))
  if [[ -n $free_kb ]] && (( free_kb < size_kb + 2048 )); then
    echo "only ${free_kb} kB free on /overlay, need ${size_kb} kB and some spare"; exit 1
  fi
  ssh_ 'cat > /usr/bin/meshtak.new && chmod +x /usr/bin/meshtak.new && mv /usr/bin/meshtak.new /usr/bin/meshtak' < "$bin"
  ssh_ 'cat > /etc/init.d/meshtak && chmod +x /etc/init.d/meshtak' < "$here/meshtak.init"
  if [[ -n $iface$port$listen$allow ]]; then
    {
      echo "IFACE=${iface:-br-ahwlan}"
      echo "PORT=${port:-8088}"
      [[ -n $listen ]] && echo "LISTEN=$listen"
      [[ -n $allow ]] && echo "ALLOW=$allow"
    } | ssh_ 'cat > /etc/meshtak.conf'
    echo "wrote /etc/meshtak.conf"
  fi
  ssh_ '/etc/init.d/meshtak enable && /etc/init.d/meshtak restart'
  sleep 3
  want_port=${port:-8088}
  [[ -n $listen ]] && want_port=${listen##*:}
  if ssh_ "netstat -lnt | grep -q ':$want_port '"; then
    ssh_ "netstat -lnt | grep ':$want_port '"
    echo "meshtak is running on $host and will start at boot. In ATAK: protocol tcp, port $want_port, the address above."
  else
    echo "not listening on port $want_port: check  logread | grep meshtak  on the node (is the mesh interface up?)"; exit 1
  fi
  ;;
status)
  ssh_ 'echo "-- process"; pgrep -l meshtak || echo "not running"; echo "-- listening"; netstat -lnt | grep -E ":[0-9]+ " | grep -E "808[0-9]" ; echo "-- config"; cat /etc/meshtak.conf 2>/dev/null || echo "none (defaults)"; echo "-- log"; logread | grep meshtak | tail -5'
  ;;
uninstall)
  ssh_ '/etc/init.d/meshtak stop 2>/dev/null; /etc/init.d/meshtak disable 2>/dev/null; rm -f /etc/init.d/meshtak /usr/bin/meshtak /usr/bin/meshtak.new /etc/meshtak.conf'
  echo "meshtak removed from $host."
  ;;
*) usage ;;
esac
