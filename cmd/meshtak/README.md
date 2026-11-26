# meshtak: a TAK server for a mesh with nothing else

`meshtak` is a small relay that makes ATAK work as a group on a mesh that has no internet, no tailnet and no real
TAK server. ATAK connects to it with an ordinary **plain `tcp` server connection**; what one device sends
(positions, markers, drawings, chat) reaches the others, a direct chat goes only to the person it is for, anyone who
connects later is shown what is currently on the map, and ATAK's keep-alive ping is answered, so the connection
doesn't flap.

It is one static binary of 2.5–2.9 MB with no dependencies and nothing on disk. It runs beside `openmanetd` on the
base station (on a port of its own: `openmanetd` uses 8080, 8081 and 8087), on a Raspberry Pi, or on a laptop plugged
into the mesh. It does not replace `openmanetd`: the HD01 nodes keep appearing in ATAK through the multicast
situational awareness `openmanetd` already publishes, and so do the phones.

It is **not** a full TAK Server: no TLS, no accounts or certificates, no data packages, missions or file storage.
Use the real server when you have the internet; use this when you don't.

## Do you need it?

Not for chat between phones on the mesh: that works peer to peer. OpenRoute publishes ATAK's ports on the phone's mesh
address and advertises the mesh address in its position reports, so a direct chat is a TCP connection from one phone's
ATAK to the other's over the radio. `meshtak` adds what peer to peer cannot: a place everyone connects to, so that
- a phone that joins later sees everyone's current position at once,
- chat reaches a person even when your phone has no direct path to theirs (they are two hops away, or the mesh is
  busy),
- there is one address to put in ATAK, which helps when you set up many devices.

## Run it

```
meshtak -listen 10.41.0.1:8088 -allow 10.41.0.0/16
```

* `-listen` is the address and port to listen on. On a router that also faces the internet, give the **mesh address**,
  not `:8088`.
* `-allow` is the list of networks clients may connect from (default: the private ranges and the tailnet's). A client
  from anywhere else is refused.
* `-q` logs only problems; `-stats 10m` logs a one-line summary.

## Point ATAK at it

Settings → Network Preferences → Network Connections → Manage Server Connections → **+**

| field | value |
| --- | --- |
| Description | Mesh server |
| Address | the address it listens on, e.g. `10.41.0.1` |
| Protocol | `tcp` |
| Port | `8088` |
| Use authentication | off |

On a phone running OpenRoute with the mesh up, the address is reached through the app's VPN over the radio like any
other mesh address. Keep ATAK's multicast (SA) input on as well: the two work together, and ATAK shows each person once.

## On the base station (OpenWrt)

`openwrt/install-on-base.sh <host>` copies the binary to `/usr/bin/meshtak`, installs `openwrt/meshtak.init` as a
procd service that is restarted if it dies and started at boot, and starts it. `uninstall` removes both. It writes
about 3 MB to the flash (the HT-HD01's `/overlay` has about 9 MB free) and changes nothing else: no firewall, no
network or `openmanetd` setting. The base's firewall already accepts the mesh side (`br-ahwlan`), so nothing has to be
opened.

For a trial that leaves nothing behind, run it from RAM instead (a reboot removes it):

```
ssh root@10.41.0.1 'cat > /tmp/meshtak && chmod +x /tmp/meshtak' < meshtak-linux-mipsle
ssh root@10.41.0.1 '( trap "" HUP; /tmp/meshtak -listen 10.41.0.1:8088 -allow 10.41.0.0/16 -q >/tmp/meshtak.log 2>&1 & )'
```

## Builds

Built from this directory with the repository's Go toolchain:

```
GOOS=linux GOARCH=mipsle GOMIPS=softfloat CGO_ENABLED=0 ./tool/go build -trimpath -ldflags "-s -w" -o meshtak-linux-mipsle ./cmd/meshtak   # HT-HD01 (MT7628)
GOOS=linux GOARCH=arm64 ...   # Raspberry Pi 3/4/5, 64-bit OS
GOOS=linux GOARCH=amd64 ...   # a PC
GOOS=darwin GOARCH=arm64 ...  # a Mac
```

## What it does with the CoT it relays

* Reads whole `<event>…</event>` messages from each client and passes them on **byte for byte**; it understands only
  the type, uid, stale time, the sender's callsign and any `<marti><dest>` destinations.
* `a-*` (positions, markers), `u-d-*` (drawings) and `b-m-*` (map points, routes) are remembered until they go stale
  and shown to a client that connects later; `t-x-d-d` (delete) forgets them. Chat, pings and everything else are
  relayed once and not stored.
* A message with `<marti><dest callsign="X"/>` (or `uid=`) goes only to the client that announced that callsign or uid
  in its own position reports; one without goes to everybody else.
* `t-x-c-t` (ATAK's ping) is answered with `t-x-c-t-r` (the pong) and not passed on; the TAK protocol negotiation
  (`t-x-takp-*`) is ignored, so every client stays on plain XML.
* A client that cannot keep up loses events and is cut off after 64 in a row; one stuck phone never holds up the others.
