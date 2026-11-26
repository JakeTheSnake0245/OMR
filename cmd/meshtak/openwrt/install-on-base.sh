#!/bin/bash
# Install (or remove) meshtak as a service on an OpenWrt mesh node such as the HT-HD01 base station.
#
#   install-on-base.sh install   <host> <path-to-meshtak-linux-mipsle>
#   install-on-base.sh uninstall <host>
#
# Installing writes /usr/bin/meshtak (~3 MB) and /etc/init.d/meshtak, enables the service and starts it. It
# changes no firewall, network or openmanetd setting. Uninstalling stops and removes exactly those two files.
# Authentication is whatever `ssh root@<host>` does for you (set SSHPASS and have sshpass installed to use the
# node's password).
set -euo pipefail

mode=${1:-}
host=${2:-}
bin=${3:-}
here=$(cd "$(dirname "$0")" && pwd)

if [[ -z $mode || -z $host ]]; then sed -n '2,12p' "$0"; exit 2; fi

ssh_() {
  if [[ -n ${SSHPASS:-} ]]; then
    sshpass -e ssh -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR \
      -o PreferredAuthentications=password -o PubkeyAuthentication=no "root@$host" "$@"
  else
    ssh "root@$host" "$@"
  fi
}

case $mode in
install)
  [[ -f $bin ]] || { echo "give the mips binary: install-on-base.sh install <host> <meshtak-linux-mipsle>"; exit 2; }
  free_kb=$(ssh_ "df /overlay | awk 'NR==2 {print \$4}'")
  size_kb=$(( $(wc -c < "$bin") / 1024 + 1 ))
  if (( free_kb < size_kb + 2048 )); then echo "only ${free_kb} kB free on /overlay, need ${size_kb} kB and some spare"; exit 1; fi
  ssh_ 'cat > /usr/bin/meshtak.new && chmod +x /usr/bin/meshtak.new && mv /usr/bin/meshtak.new /usr/bin/meshtak' < "$bin"
  ssh_ 'cat > /etc/init.d/meshtak && chmod +x /etc/init.d/meshtak' < "$here/meshtak.init"
  ssh_ '/etc/init.d/meshtak enable && /etc/init.d/meshtak restart'
  sleep 2
  ssh_ 'netstat -lnt | grep :8088 || { echo "not listening: check logread | grep meshtak"; exit 1; }'
  echo "meshtak is running on $host:8088 and will start at boot."
  ;;
uninstall)
  ssh_ '/etc/init.d/meshtak stop 2>/dev/null; /etc/init.d/meshtak disable 2>/dev/null; rm -f /etc/init.d/meshtak /usr/bin/meshtak /usr/bin/meshtak.new'
  echo "meshtak removed from $host."
  ;;
*) sed -n '2,12p' "$0"; exit 2 ;;
esac
