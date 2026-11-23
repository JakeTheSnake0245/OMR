# From the mesh to the phone's apps

The dongle has no Android network, so nothing in Android's networking can see the mesh. The app's own stack
(802.11s peer, batman-adv leaf node, IPv4 host) is the only thing on it. This note records how that is joined to
the apps, and what was learned on the way. Verified on hardware 2026-11-23 against two HD01s.

## Unicast: the packet pipe

```
app ─▶ VPN TUN ─▶ meshroute.TUN (diverts 10.41.0.0/16) ─▶ gVisor "mesh stack" (terminates the flow)
                                                          │ dial
                                                          ▼
                                  gVisor "pipe stack" (owns the DHCP address)  ◀── PipeInput(pkt)
                                                          │ WriteMeshPacket(pkt)
                                                          ▼
              MeshController.egress ─▶ HostStack.sendPacket (ARP, next hop, Ethernet) ─▶ batman node ─▶ radio
```

* `libtailscale/meshroute/pipe.go`: while a `Pipe` is attached, `dialBound` for the mesh network opens connections on
  a second gVisor stack instead of a socket bound to an Android `Network`. The stack's one address is the DHCP
  address the app's `HostStack` obtained (`SetMeshState(…, localAddr, …)`), so peers see the phone, not the VPN
  address. ICMP echo is sent as raw packets with the identifier replaced (concurrent pings cannot be confused).
  Pipe MTU 1400 (leaves room for the mesh and batman headers inside a 1500 byte client frame).
* `HostStack.ipSink` receives every IPv4 packet for the phone that the host stack does not answer itself (TCP, UDP
  with no `listen`er, ICMP replies it did not ask for). `HostStack.sendPacket` takes packets from the pipe: it checks
  the source is the host's own address, picks the next hop (on-link, else the DHCP gateway), ARPs and transmits.
* `MeshRouter` (LONGWAVE mode) reports the leased subnet (intersected with the configured mesh ranges, like any link)
  to the Go side and attaches/detaches the pipe; `MeshController`'s batman coroutine wakes on outbound packets
  (`egress`, 512 deep, drop oldest) as well as on radio frames, so a packet is not held up by the 50 ms tick.
* Not carried: inbound connections to the phone's mesh address, the web-GUI reverse proxy (uses the Android
  `Network`), magicsock peers over the mesh.

Measured: `ping` 34–57 ms and an HTTP GET (TCP) to the HD01's web server from a process on the phone; UDP to the
laptop behind the second HD01; a 1200 byte ping across the mesh.

## Multicast: why a VPN route cannot work, and the gateway

TAK situational awareness is UDP multicast (239.2.3.1:6969, chat 224.10.10.1:17012). Over Ethernet or Wi-Fi the phone is
a real LAN client and ATAK uses that interface, so the VPN is not involved. With the dongle:

* Android's VPN interface is `tun1: <POINTOPOINT,UP,LOWER_UP>` with **no MULTICAST flag**. Java does not list it as
  multicast capable, apps cannot join groups on it, and an app's own multicast send did not enter the TUN even with a
  /32 host route for the group in the VPN's table. Relaying groups through the TUN was built and tested in Go and then
  removed: it could never be reached from an app, and the extra routes could have pulled multicast away from Wi-Fi.
* gVisor's UDP forwarder is not offered multicast datagrams at all.

So `TakGateway` (halow-core) relays over loopback unicast, which any app can use:

| Direction | Path |
|---|---|
| mesh → ATAK | CoT heard on 239.2.3.1:6969 or 224.10.10.1:17012 → `127.0.0.1:4242` (ATAK's stock `0.0.0.0:4242 udp` input; no setting needed) |
| ATAK → mesh | ATAK output `127.0.0.1:4243` (UDP; one output to add in ATAK) → chat (`b-t-f*`) to the chat group, everything else to the SA group, from the phone's mesh address |

Only well-formed CoT events up to 1400 bytes are relayed either way. Both ports are constructor parameters of
`TakGateway`; the defaults are in `TakGateway.DEFAULT_ATAK_PORT` / `DEFAULT_LISTEN_PORT`.

Verified with a fake client on the phone and the laptop behind the second HD01 (SA both ways, from `10.41.0.162`).
**Not yet verified with ATAK itself**: that ATAK accepts CoT on its default UDP 4242 input, and the output setting.
