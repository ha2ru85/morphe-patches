# protonwg: helper of the Built-in VPN patch

A small Go program that runs a WireGuard tunnel entirely in user space and serves it to the
patched app as an HTTP proxy on `127.0.0.1`. No Android `VpnService`, no VPN permission, and
only the patched app's traffic is affected.

- WireGuard and the TCP/TLS ("Stealth") transport come from Proton's fork,
  [ProtonVPN/wireguard-go](https://github.com/ProtonVPN/wireguard-go).
- `netstack/` is upstream wireguard-go's `tun/netstack` (newer gVisor that builds with current
  Go), changed to the single-packet `tun.Device` API of Proton's fork. Proton's own copy pins a
  2022 gVisor that does not build with Go 1.21 or newer.

## How the patch uses it

1. The patch adds the program as `lib/<abi>/libprotonwg.so` and sets
   `android:extractNativeLibs="true"`, because Android runs programs only from the app's native
   library directory.
2. On the first Cronet request, `BuiltInVpnPatch.java` starts it, writes the WireGuard config to
   its stdin and reads `READY <port>`. A random proxy password is made for each launch, so other
   apps on the device cannot use the tunnel.
3. `NetworkProxyPatch.java` points Cronet at that port with direct fallback off. If the tunnel
   fails to start, the proxy points at a closed port, so traffic is blocked instead of leaking.
   `BuiltInVpnPatch.java` then starts it again in the background. Cronet keeps the proxy address it
   was built with, so the app holds one port with `SO_REUSEPORT` and the program listens there.
   It also starts the program again when it stops, and when the server has left it unanswered for
   3 minutes while the phone has a network.
4. The program exits when the app closes its stdin or dies.

## Build

```sh
# arm64-v8a, no NDK needed
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags='-s -w' -o libprotonwg.so .
```

Gradle runs this in `:patches:protonwgResources`. armeabi-v7a and x86_64 need cgo, so pass
`-PprotonwgNdk=/path/to/ndk` to build them too.

## Licenses

Proton's transport code is GPLv3, wireguard-go and the netstack copy are MIT, gVisor is
Apache 2.0. The combined program is distributed under GPLv3, like Morphe Patches.
