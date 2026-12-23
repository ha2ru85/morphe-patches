/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

// Command protonwg runs a WireGuard tunnel entirely in user space (no Android VpnService)
// and exposes it to the app that started it as an HTTP proxy on 127.0.0.1.
//
// It is shipped inside the patched app as lib/<abi>/libprotonwg.so so that Android extracts
// it to the app's native library directory, the only app directory it may execute from.
//
// Protocol with the parent process:
//   - Environment: PWG_TRANSPORT (udp, tcp or tls), PWG_PROXY_USER, PWG_PROXY_PASS,
//     optional PWG_ENDPOINT_PORT (overrides the endpoint port, for example 443 for Stealth),
//     optional PWG_LISTEN_PORT (the proxy's port, which the parent holds with SO_REUSEPORT so
//     that a restarted helper is found at the same place; any port if it cannot be used).
//   - Stdin: a WireGuard configuration file ([Interface] and [Peer]), ended by a line "#END".
//   - Stdout: one line "READY <port>" once the proxy listens, or "ERROR <message>".
//     "ERROR config: <message>" means that starting again with the same input is no use.
//     Nothing else goes to stdout: every log line, the libraries' included, goes to stderr.
//   - After READY, stdin takes commands, one per line, each answered by one stdout line:
//     "STATUS <id>" -> "STATUS <id> <json>" with the tunnel state (see tunnelStatus), and
//     "IP <id>"     -> "IP <id> <json>" with the public address seen through the tunnel
//     (see publicIP), and
//     "DNS <id>"    -> "DNS <id> <json>" with a fresh check of the DNS servers (see checkDNS).
//     Answers may come in any order; the id matches them to their command.
//   - Names are resolved inside the tunnel: by the configuration's DNS servers (Proton's
//     10.2.0.1 if it names none), then, if those do not answer, by public resolvers
//     (backupDNS). Each server is tried over UDP and then TCP. Nothing leaves outside the tunnel.
//   - The process exits when stdin is closed, so it never outlives the app.
package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"app.morphe/protonwg/netstack"
	"golang.org/x/sys/unix"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/conn/server_name_utils"
	"golang.zx2c4.com/wireguard/device"
)

type wgConfig struct {
	privateKey   string
	addresses    []netip.Addr
	dns          []netip.Addr
	mtu          int
	peerKey      string
	presharedKey string
	endpoint     netip.AddrPort
	allowedIPs   []netip.Prefix
	keepalive    int
}

// protocolOut is the real stdout, which only carries the protocol with the parent.
var protocolOut = os.Stdout

func main() {
	// wireguard-go logs to os.Stdout. A harmless error logged there before READY, such as a
	// handshake sent while the phone has no network yet, would read as a failed start.
	os.Stdout = os.Stderr

	log.SetFlags(log.Ltime)
	log.SetPrefix("protonwg: ")
	log.SetOutput(os.Stderr)

	stdin := bufio.NewReader(os.Stdin)
	cfgText, err := readUntilEnd(stdin)
	if err != nil {
		fail("reading config: %v", err)
	}
	cfg, err := parseConfig(cfgText)
	if err != nil {
		fail("config: %v", err)
	}
	if p := os.Getenv("PWG_ENDPOINT_PORT"); p != "" {
		port, err := strconv.Atoi(p)
		if err != nil || port < 1 || port > 65535 {
			fail("bad PWG_ENDPOINT_PORT %q", p)
		}
		cfg.endpoint = netip.AddrPortFrom(cfg.endpoint.Addr(), uint16(port))
	}

	transport := strings.ToLower(os.Getenv("PWG_TRANSPORT"))
	if transport == "" {
		transport = "udp"
	}
	if transport != "udp" && transport != "tcp" && transport != "tls" {
		fail("unknown transport %q", transport)
	}

	tnet, dev, err := startTunnel(cfg, transport)
	if err != nil {
		fail("tunnel: %v", err)
	}
	defer dev.Close()

	listener, err := listenLocal(os.Getenv("PWG_LISTEN_PORT"))
	if err != nil {
		fail("listen: %v", err)
	}
	proxy := &proxyServer{
		tnet:     tnet,
		user:     os.Getenv("PWG_PROXY_USER"),
		password: os.Getenv("PWG_PROXY_PASS"),
	}
	go func() {
		srv := &http.Server{Handler: proxy, ReadHeaderTimeout: 30 * time.Second}
		if err := srv.Serve(listener); err != nil {
			log.Printf("proxy stopped: %v", err)
			os.Exit(1)
		}
	}()

	writeLine(fmt.Sprintf("READY %d", listener.Addr().(*net.TCPAddr).Port))

	// Answer commands until the parent closes stdin or dies.
	serveCommands(stdin, dev, tnet, transport)
	log.Printf("stdin closed, exiting")
}

// stdoutMutex keeps answers written from several goroutines on separate lines.
var stdoutMutex sync.Mutex

func writeLine(line string) {
	stdoutMutex.Lock()
	defer stdoutMutex.Unlock()
	fmt.Fprint(protocolOut, strings.ReplaceAll(line, "\n", " ")+"\n")
}

// listenLocal listens on 127.0.0.1 at the port the parent holds, or at any port if it named
// none or that one cannot be used. The parent goes by the port in READY.
func listenLocal(port string) (net.Listener, error) {
	if port != "" {
		config := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error {
			var optErr error
			err := c.Control(func(fd uintptr) {
				optErr = unix.SetsockoptInt(int(fd), unix.SOL_SOCKET, unix.SO_REUSEPORT, 1)
			})
			return errors.Join(err, optErr)
		}}
		listener, err := config.Listen(context.Background(), "tcp4", net.JoinHostPort("127.0.0.1", port))
		if err == nil {
			return listener, nil
		}
		log.Printf("cannot listen on port %s, using another: %v", port, err)
	}
	return net.Listen("tcp4", "127.0.0.1:0")
}

func writeJSON(command, id string, value any) {
	data, err := json.Marshal(value)
	if err != nil {
		data = []byte(`{}`)
	}
	writeLine(command + " " + id + " " + string(data))
}

func serveCommands(stdin *bufio.Reader, dev *device.Device, tnet *netstack.Net, transport string) {
	for {
		line, err := stdin.ReadString('\n')
		if command, id, ok := strings.Cut(strings.TrimSpace(line), " "); ok {
			switch command {
			case "STATUS":
				writeJSON("STATUS", id, tunnelStatus(dev, tnet, transport))
			case "IP":
				// In a function, or the lookup would run before the goroutine starts and hold up
				// the commands after it.
				go func() { writeJSON("IP", id, publicIP(tnet)) }()
			case "DNS":
				go func() { writeJSON("DNS", id, checkDNS(tnet)) }()
			}
		}
		if err != nil {
			return
		}
	}
}

// health is what the tunnel's callbacks last reported, for the STATUS command.
var health struct {
	sync.Mutex
	handshakeState   string
	transportError   string
	transportErrorAt time.Time
}

type statusReply struct {
	Transport string `json:"transport"`
	Endpoint  string `json:"endpoint,omitempty"`
	// Unix seconds of the last completed handshake, or 0 if none has completed yet.
	LastHandshake int64 `json:"last_handshake"`
	RxBytes       int64 `json:"rx_bytes"`
	TxBytes       int64 `json:"tx_bytes"`
	// "init", "success" or "fail": the last state the WireGuard device reported.
	HandshakeState string `json:"handshake_state,omitempty"`
	// The last error of the UDP, TCP or TLS connection to the server, and its Unix seconds.
	TransportError   string `json:"transport_error,omitempty"`
	TransportErrorAt int64  `json:"transport_error_at,omitempty"`
	Error            string `json:"error,omitempty"`
	// The DNS server names are resolved with now, the protocol it last answered on, whether
	// it is a backup server, and the last DNS failure with its Unix seconds.
	DNSServer      string `json:"dns_server,omitempty"`
	DNSProtocol    string `json:"dns_protocol,omitempty"`
	DNSFallback    bool   `json:"dns_fallback,omitempty"`
	DNSLastError   string `json:"dns_last_error,omitempty"`
	DNSLastErrorAt int64  `json:"dns_last_error_at,omitempty"`
}

func tunnelStatus(dev *device.Device, tnet *netstack.Net, transport string) statusReply {
	reply := statusReply{Transport: transport}
	dns := tnet.DNSState()
	reply.DNSServer = dns.Server
	reply.DNSProtocol = dns.Protocol
	reply.DNSFallback = dns.Fallback
	reply.DNSLastError = dns.LastError
	if !dns.LastErrorAt.IsZero() {
		reply.DNSLastErrorAt = dns.LastErrorAt.Unix()
	}
	uapi, err := dev.IpcGet()
	if err != nil {
		reply.Error = err.Error()
	}
	for _, line := range strings.Split(uapi, "\n") {
		key, value, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		n, _ := strconv.ParseInt(value, 10, 64)
		switch key {
		case "endpoint":
			reply.Endpoint = value
		case "last_handshake_time_sec":
			reply.LastHandshake = n
		case "rx_bytes":
			reply.RxBytes = n
		case "tx_bytes":
			reply.TxBytes = n
		}
	}
	health.Lock()
	reply.HandshakeState = health.handshakeState
	reply.TransportError = health.transportError
	if !health.transportErrorAt.IsZero() {
		reply.TransportErrorAt = health.transportErrorAt.Unix()
	}
	health.Unlock()
	return reply
}

// backupDNS are asked, through the tunnel, when the configuration's servers do not answer:
// Cloudflare, Quad9 and Google.
var backupDNS = []netip.Addr{
	netip.MustParseAddr("1.1.1.1"),
	netip.MustParseAddr("9.9.9.9"),
	netip.MustParseAddr("8.8.8.8"),
}

// dnsCheckName is the name the DNS check looks up: the app's own server.
const dnsCheckName = "music.youtube.com"

// dnsServerList is the configuration's servers, then the backup servers of the address
// families the tunnel has, without repeats.
func dnsServerList(configured []netip.Addr, addresses []netip.Addr) []netip.Addr {
	hasV4 := false
	for _, a := range addresses {
		if a.Is4() {
			hasV4 = true
		}
	}
	var list []netip.Addr
	seen := map[netip.Addr]bool{}
	add := func(a netip.Addr) {
		if !seen[a] {
			seen[a] = true
			list = append(list, a)
		}
	}
	for _, a := range configured {
		add(a)
	}
	if hasV4 {
		for _, a := range backupDNS {
			add(a)
		}
	}
	return list
}

type dnsServerResult struct {
	Server   string   `json:"server"`
	OK       bool     `json:"ok"`
	Protocol string   `json:"protocol,omitempty"`
	Millis   int64    `json:"ms,omitempty"`
	Addrs    []string `json:"addrs,omitempty"`
	Error    string   `json:"error,omitempty"`
}

type dnsReply struct {
	// True when some server answered.
	OK bool `json:"ok"`
	// The server that answered: the first of the list that did, and whether it is a backup.
	Server   string `json:"server,omitempty"`
	Protocol string `json:"protocol,omitempty"`
	Fallback bool   `json:"fallback,omitempty"`
	// The configuration's first server, and why it failed if it did.
	Primary      string `json:"primary,omitempty"`
	PrimaryError string `json:"primary_error,omitempty"`
	// Whether a TCP connection to a fixed address, with no DNS, goes through the tunnel.
	DirectOK    bool              `json:"direct_ok"`
	DirectError string            `json:"direct_error,omitempty"`
	Servers     []dnsServerResult `json:"servers"`
	Name        string            `json:"name"`
}

// checkDNS asks every server, at once and without the cache, for the app's own name, and
// opens a TCP connection to 1.1.1.1:443 with no DNS, to tell a DNS problem from a tunnel
// that carries nothing.
func checkDNS(tnet *netstack.Net) dnsReply {
	servers := tnet.DNSServers()
	reply := dnsReply{Name: dnsCheckName, Servers: make([]dnsServerResult, len(servers))}
	if len(servers) > 0 {
		reply.Primary = servers[0].String()
	}

	var wg sync.WaitGroup
	for i, server := range servers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			start := time.Now()
			addrs, protocol, err := tnet.ProbeDNS(ctx, server, dnsCheckName, false)
			result := dnsServerResult{Server: server.String(), Protocol: protocol, Millis: time.Since(start).Milliseconds()}
			if err != nil {
				result.Error = err.Error()
			} else {
				result.OK = true
				for _, a := range addrs {
					result.Addrs = append(result.Addrs, a.String())
				}
			}
			reply.Servers[i] = result
		}()
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
		defer cancel()
		if err := tnet.ProbeTCP(ctx, netip.MustParseAddrPort("1.1.1.1:443")); err != nil {
			reply.DirectError = err.Error()
		} else {
			reply.DirectOK = true
		}
	}()
	wg.Wait()

	for i, result := range reply.Servers {
		if i == 0 && !result.OK {
			reply.PrimaryError = result.Error
		}
		if result.OK && !reply.OK {
			reply.OK = true
			reply.Server = result.Server
			reply.Protocol = result.Protocol
			reply.Fallback = i != 0
		}
	}
	return reply
}

type ipReply struct {
	IP      string `json:"ip,omitempty"`
	Country string `json:"country,omitempty"`
	City    string `json:"city,omitempty"`
	Org     string `json:"org,omitempty"`
	Error   string `json:"error,omitempty"`
}

// publicIP asks an address lookup service, through the tunnel, which address it sees.
// ipinfo.io also names the network, which shows whether it is a VPN server.
// api.ipify.org is the fallback, with the address alone.
func publicIP(tnet *netstack.Net) ipReply {
	client := &http.Client{
		Timeout: 12 * time.Second,
		Transport: &http.Transport{
			DialContext:       tnet.DialContext,
			DisableKeepAlives: true,
		},
	}
	get := func(url string, into any) error {
		req, err := http.NewRequest(http.MethodGet, url, nil)
		if err != nil {
			return err
		}
		req.Header.Set("Accept", "application/json")
		resp, err := client.Do(req)
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return fmt.Errorf("%s answered %s", req.URL.Host, resp.Status)
		}
		return json.NewDecoder(io.LimitReader(resp.Body, 64*1024)).Decode(into)
	}

	var info ipReply
	err := get("https://ipinfo.io/json", &info)
	if err == nil && info.IP != "" {
		return ipReply{IP: info.IP, Country: info.Country, City: info.City, Org: info.Org}
	}
	var plain struct {
		IP string `json:"ip"`
	}
	if err2 := get("https://api.ipify.org?format=json", &plain); err2 == nil && plain.IP != "" {
		return ipReply{IP: plain.IP}
	} else if err == nil {
		err = err2
	}
	if err == nil {
		err = errors.New("no address in the answer")
	}
	return ipReply{Error: err.Error()}
}

func fail(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	writeLine("ERROR " + msg)
	log.Print(msg)
	os.Exit(1)
}

func readUntilEnd(r *bufio.Reader) (string, error) {
	var b strings.Builder
	for {
		line, err := r.ReadString('\n')
		if strings.TrimSpace(line) == "#END" {
			return b.String(), nil
		}
		b.WriteString(line)
		if err != nil {
			if errors.Is(err, io.EOF) {
				return b.String(), nil
			}
			return "", err
		}
	}
}

func startTunnel(cfg *wgConfig, transport string) (*netstack.Net, *device.Device, error) {
	mtu := cfg.mtu
	if mtu == 0 {
		mtu = 1280
	}
	dns := cfg.dns
	if len(dns) == 0 {
		dns = []netip.Addr{netip.MustParseAddr("10.2.0.1")} // Proton's in-tunnel resolver.
	}

	tunDev, tnet, err := netstack.CreateNetTUN(cfg.addresses, dnsServerList(dns, cfg.addresses), mtu)
	if err != nil {
		return nil, nil, err
	}

	logger := device.NewLogger(device.LogLevelError, "protonwg: ")
	// No VpnService in this process, so there is nothing to protect sockets from.
	protect := func(int) int { return 0 }

	// A failed TCP or TLS connection closes Proton's bind for good, so its state manager has to
	// take the device down and up again. It does so when a handshake fails or the connection
	// breaks, at most every 4 seconds at first and every 32 seconds later. UDP needs none of it.
	var manager *device.WireGuardStateManager
	if transport != "udp" {
		manager = device.NewWireGuardStateManager(logger, false)
	}

	errorChan := make(chan error, 16)
	go func() {
		for err := range errorChan {
			log.Printf("transport error: %v", err)
			health.Lock()
			health.transportError = err.Error()
			health.transportErrorAt = time.Now()
			health.Unlock()
			if manager != nil {
				select {
				case manager.SocketErrChan <- err:
				default: // It has plenty to act on already.
				}
			}
		}
	}()
	bind := conn.CreateStdNetBind(
		transport,
		server_name_utils.ServerNameRandom,
		&conn.Logger{Verbosef: logger.Verbosef, Errorf: logger.Errorf},
		errorChan,
		protect,
	)

	handshakes := make(chan device.HandshakeState, 16)
	go func() {
		for state := range handshakes {
			log.Printf("handshake state: %v", state)
			name := "init"
			switch state {
			case device.HandshakeSuccess:
				name = "success"
			case device.HandshakeFail:
				name = "fail"
			}
			health.Lock()
			health.handshakeState = name
			health.Unlock()
			if manager != nil {
				select {
				case manager.HandshakeStateChan <- state:
				default:
				}
			}
		}
	}()

	// Packets whose source is not one of these are dropped by Proton's fork.
	sources := make([]string, 0, len(cfg.addresses))
	for _, a := range cfg.addresses {
		sources = append(sources, a.String())
	}

	dev := device.NewDevice(tunDev, bind, logger, handshakes, strings.Join(sources, ","))
	if transport != "udp" {
		// Otherwise the first answer replaces the server's endpoint with one the TCP and TLS bind
		// does not take ("endpoints mismatch"), and nothing is sent after the handshake.
		dev.DisableSomeRoamingForBrokenMobileSemantics()
	}
	if err := dev.IpcSet(cfg.uapi()); err != nil {
		dev.Close()
		return nil, nil, fmt.Errorf("apply config: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, nil, fmt.Errorf("device up: %w", err)
	}
	if manager != nil {
		manager.Start(dev)
		// The device is up already. This only tells the manager to act on errors: when there is
		// no network, the next restart fails too, and it tries again.
		manager.SetNetworkAvailable(true)
		go func() {
			for manager.GetState() >= 0 {
				// The states have to be read, or its goroutines pile up.
			}
		}()
	}
	return tnet, dev, nil
}

func (c *wgConfig) uapi() string {
	var b strings.Builder
	fmt.Fprintf(&b, "private_key=%s\n", c.privateKey)
	fmt.Fprintf(&b, "public_key=%s\n", c.peerKey)
	if c.presharedKey != "" {
		fmt.Fprintf(&b, "preshared_key=%s\n", c.presharedKey)
	}
	fmt.Fprintf(&b, "endpoint=%s\n", c.endpoint)
	keepalive := c.keepalive
	if keepalive == 0 {
		keepalive = 25
	}
	fmt.Fprintf(&b, "persistent_keepalive_interval=%d\n", keepalive)
	for _, p := range c.allowedIPs {
		fmt.Fprintf(&b, "allowed_ip=%s\n", p)
	}
	return b.String()
}

// parseConfig reads a wg-quick style configuration, as Proton's account page exports it.
func parseConfig(text string) (*wgConfig, error) {
	cfg := &wgConfig{}
	section := ""
	for i, raw := range strings.Split(text, "\n") {
		line := strings.TrimSpace(raw)
		if idx := strings.IndexAny(line, "#;"); idx >= 0 {
			line = strings.TrimSpace(line[:idx])
		}
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
			section = strings.ToLower(line[1 : len(line)-1])
			continue
		}
		key, value, ok := strings.Cut(line, "=")
		if !ok {
			return nil, fmt.Errorf("line %d: expected key = value", i+1)
		}
		key = strings.ToLower(strings.TrimSpace(key))
		value = strings.TrimSpace(value)

		var err error
		switch section + "." + key {
		case "interface.privatekey":
			cfg.privateKey, err = keyToHex(value)
		case "interface.address":
			for _, v := range splitList(value) {
				var p netip.Prefix
				if p, err = parsePrefixOrAddr(v); err == nil {
					cfg.addresses = append(cfg.addresses, p.Addr())
				}
			}
		case "interface.dns":
			for _, v := range splitList(value) {
				if a, e := netip.ParseAddr(v); e == nil {
					cfg.dns = append(cfg.dns, a)
				} // Search domains are ignored.
			}
		case "interface.mtu":
			cfg.mtu, err = strconv.Atoi(value)
		case "peer.publickey":
			cfg.peerKey, err = keyToHex(value)
		case "peer.presharedkey":
			cfg.presharedKey, err = keyToHex(value)
		case "peer.endpoint":
			cfg.endpoint, err = netip.ParseAddrPort(value)
			if err != nil {
				err = fmt.Errorf("endpoint must be IP:port (%v)", err)
			}
		case "peer.allowedips":
			for _, v := range splitList(value) {
				var p netip.Prefix
				if p, err = parsePrefixOrAddr(v); err == nil {
					cfg.allowedIPs = append(cfg.allowedIPs, p)
				}
			}
		case "peer.persistentkeepalive":
			cfg.keepalive, err = strconv.Atoi(value)
		default:
			// Keys wg-quick uses that do not apply here (ListenPort, PostUp, ...).
		}
		if err != nil {
			return nil, fmt.Errorf("line %d (%s): %w", i+1, key, err)
		}
	}

	switch {
	case cfg.privateKey == "":
		return nil, errors.New("missing [Interface] PrivateKey")
	case len(cfg.addresses) == 0:
		return nil, errors.New("missing [Interface] Address")
	case cfg.peerKey == "":
		return nil, errors.New("missing [Peer] PublicKey")
	case !cfg.endpoint.IsValid():
		return nil, errors.New("missing [Peer] Endpoint")
	}
	if len(cfg.allowedIPs) == 0 {
		cfg.allowedIPs = []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0")}
	}
	return cfg, nil
}

func splitList(v string) []string {
	var out []string
	for _, s := range strings.Split(v, ",") {
		if s = strings.TrimSpace(s); s != "" {
			out = append(out, s)
		}
	}
	return out
}

func parsePrefixOrAddr(v string) (netip.Prefix, error) {
	if strings.Contains(v, "/") {
		return netip.ParsePrefix(v)
	}
	a, err := netip.ParseAddr(v)
	if err != nil {
		return netip.Prefix{}, err
	}
	return netip.PrefixFrom(a, a.BitLen()), nil
}

func keyToHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		return "", err
	}
	if len(raw) != 32 {
		return "", fmt.Errorf("key must be 32 bytes, got %d", len(raw))
	}
	return hex.EncodeToString(raw), nil
}

// proxyServer is a minimal HTTP proxy (CONNECT plus plain HTTP forwarding) that dials
// every connection through the WireGuard tunnel. DNS is resolved inside the tunnel.
type proxyServer struct {
	tnet     *netstack.Net
	user     string
	password string
}

func (p *proxyServer) authorized(r *http.Request) bool {
	if p.user == "" && p.password == "" {
		return true
	}
	header := r.Header.Get("Proxy-Authorization")
	encoded, ok := strings.CutPrefix(header, "Basic ")
	if !ok {
		return false
	}
	decoded, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil {
		return false
	}
	return string(decoded) == p.user+":"+p.password
}

func (p *proxyServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if !p.authorized(r) {
		w.Header().Set("Proxy-Authenticate", `Basic realm="protonwg"`)
		http.Error(w, "proxy authentication required", http.StatusProxyAuthRequired)
		return
	}
	if r.Method == http.MethodConnect {
		p.handleConnect(w, r)
		return
	}
	p.handleForward(w, r)
}

func (p *proxyServer) dial(ctx context.Context, network, address string) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	return p.tnet.DialContext(ctx, network, address)
}

func (p *proxyServer) handleConnect(w http.ResponseWriter, r *http.Request) {
	upstream, err := p.dial(r.Context(), "tcp", r.Host)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	hijacker, ok := w.(http.Hijacker)
	if !ok {
		upstream.Close()
		http.Error(w, "hijacking not supported", http.StatusInternalServerError)
		return
	}
	client, buffered, err := hijacker.Hijack()
	if err != nil {
		upstream.Close()
		return
	}
	_, _ = client.Write([]byte("HTTP/1.1 200 Connection established\r\n\r\n"))

	// Bytes the client sent after the CONNECT request, if any, go first.
	if n := buffered.Reader.Buffered(); n > 0 {
		pending, _ := buffered.Reader.Peek(n)
		if _, err := upstream.Write(pending); err != nil {
			client.Close()
			upstream.Close()
			return
		}
	}
	pipe(client, upstream)
}

func pipe(a, b net.Conn) {
	var wg sync.WaitGroup
	wg.Add(2)
	copyHalf := func(dst, src net.Conn) {
		defer wg.Done()
		_, _ = io.Copy(dst, src)
		if c, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = c.CloseWrite()
		} else {
			_ = dst.Close()
		}
	}
	go copyHalf(a, b)
	go copyHalf(b, a)
	wg.Wait()
	a.Close()
	b.Close()
}

var hopHeaders = []string{
	"Connection", "Proxy-Connection", "Keep-Alive", "Proxy-Authenticate",
	"Proxy-Authorization", "Te", "Trailer", "Transfer-Encoding", "Upgrade",
}

func (p *proxyServer) handleForward(w http.ResponseWriter, r *http.Request) {
	if r.URL.Scheme != "http" || r.URL.Host == "" {
		http.Error(w, "only absolute http:// URLs are proxied", http.StatusBadRequest)
		return
	}
	out := r.Clone(r.Context())
	out.RequestURI = ""
	for _, h := range hopHeaders {
		out.Header.Del(h)
	}
	transport := &http.Transport{DialContext: p.dial, DisableKeepAlives: true}
	resp, err := transport.RoundTrip(out)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	for _, h := range hopHeaders {
		resp.Header.Del(h)
	}
	for k, vs := range resp.Header {
		for _, v := range vs {
			w.Header().Add(k, v)
		}
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = io.Copy(w, resp.Body)
}
