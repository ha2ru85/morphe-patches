/* SPDX-License-Identifier: MIT
 *
 * Copyright 2026 Morphe.
 *
 * Additions to the resolver of tun.go: backup servers, TCP when UDP gets no answer, a small
 * cache, and checks for the status screen. Every query still goes through the tunnel.
 */

package netstack

import (
	"context"
	"errors"
	"net/netip"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	// Per server: how long a UDP query, and then a TCP query, may take.
	dnsUDPTimeout = 2500 * time.Millisecond
	dnsTCPTimeout = 3 * time.Second
	// How long answers are kept. Short, so a server that moves is found again soon.
	dnsCacheTTL     = 60 * time.Second
	dnsCacheMaxSize = 512
	// While a backup server is in use, how often the first server is asked again.
	dnsPrimaryRecheck = 2 * time.Minute
	// Name asked when the first server is checked again.
	dnsRecheckName = "music.youtube.com."
)

type dnsCacheKey struct {
	host string
}

type dnsCacheEntry struct {
	addrs   []string
	expires time.Time
}

type dnsState struct {
	sync.Mutex
	// Index in dnsServers of the server that answered last. Queries start with it.
	preferred      int
	protocol       string
	lastError      string
	lastErrorAt    time.Time
	primaryCheckAt time.Time
	primaryCheck   bool
	cache          map[dnsCacheKey]dnsCacheEntry
}

// DNSStatus is what the resolver last saw.
type DNSStatus struct {
	// The server queries go to now, and the protocol it last answered on ("udp" or "tcp").
	Server   string
	Protocol string
	// True when Server is not the first one of the list (the configuration's own).
	Fallback bool
	// The last failure of any server, and when it happened.
	LastError   string
	LastErrorAt time.Time
}

// SetDNSServers sets the servers asked, in order. The first is the main one; the others are
// asked when it does not answer.
func (tnet *Net) SetDNSServers(servers []netip.Addr) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	tnet.dnsServers = append([]netip.Addr(nil), servers...)
	tnet.dns.preferred = 0
	tnet.dns.cache = map[dnsCacheKey]dnsCacheEntry{}
}

// DNSServers returns the servers asked, in order.
func (tnet *Net) DNSServers() []netip.Addr {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	return append([]netip.Addr(nil), tnet.dnsServers...)
}

// DNSState returns what the resolver last saw.
func (tnet *Net) DNSState() DNSStatus {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	status := DNSStatus{
		Protocol:    tnet.dns.protocol,
		Fallback:    tnet.dns.preferred != 0,
		LastError:   tnet.dns.lastError,
		LastErrorAt: tnet.dns.lastErrorAt,
	}
	if tnet.dns.preferred < len(tnet.dnsServers) {
		status.Server = tnet.dnsServers[tnet.dns.preferred].String()
	}
	return status
}

// dnsOrder returns the servers and the index to start with. While a backup server is in
// use, it asks the first server again now and then, in the background, and goes back to it
// once it answers.
func (tnet *Net) dnsOrder() ([]netip.Addr, int) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	servers := tnet.dnsServers
	first := tnet.dns.preferred
	if first >= len(servers) {
		first = 0
	}
	if first != 0 && !tnet.dns.primaryCheck && time.Since(tnet.dns.primaryCheckAt) >= dnsPrimaryRecheck {
		tnet.dns.primaryCheck = true
		tnet.dns.primaryCheckAt = time.Now()
		primary := servers[0]
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), dnsUDPTimeout+dnsTCPTimeout)
			defer cancel()
			_, protocol, err := tnet.ProbeDNS(ctx, primary, dnsRecheckName, false)
			tnet.dns.Lock()
			defer tnet.dns.Unlock()
			tnet.dns.primaryCheck = false
			if err == nil && len(tnet.dnsServers) > 0 && tnet.dnsServers[0] == primary {
				tnet.dns.preferred = 0
				tnet.dns.protocol = protocol
			}
		}()
	}
	return servers, first
}

func (tnet *Net) dnsAnswered(index int, protocol string) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	tnet.dns.preferred = index
	tnet.dns.protocol = protocol
	if index != 0 && tnet.dns.primaryCheckAt.IsZero() {
		// The first server just failed, so wait a while before asking it again.
		tnet.dns.primaryCheckAt = time.Now()
	}
}

func (tnet *Net) dnsFailed(index int, err error) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	tnet.dns.lastError = err.Error()
	tnet.dns.lastErrorAt = time.Now()
	if index == 0 && tnet.dns.preferred == 0 {
		tnet.dns.primaryCheckAt = time.Now()
	}
}

func (tnet *Net) cachedLookup(host string) ([]string, bool) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	entry, ok := tnet.dns.cache[dnsCacheKey{host}]
	if !ok {
		return nil, false
	}
	if time.Now().After(entry.expires) {
		delete(tnet.dns.cache, dnsCacheKey{host})
		return nil, false
	}
	return append([]string(nil), entry.addrs...), true
}

func (tnet *Net) cacheLookup(host string, addrs []string) {
	tnet.dns.Lock()
	defer tnet.dns.Unlock()
	if len(tnet.dns.cache) >= dnsCacheMaxSize {
		tnet.dns.cache = map[dnsCacheKey]dnsCacheEntry{}
	}
	tnet.dns.cache[dnsCacheKey{host}] = dnsCacheEntry{
		addrs:   append([]string(nil), addrs...),
		expires: time.Now().Add(dnsCacheTTL),
	}
}

// ProbeDNS asks one server for the IPv4 addresses of name, through the tunnel, without the
// cache: UDP first, then TCP, or TCP alone when tcpOnly is set. It returns the protocol
// that answered.
func (tnet *Net) ProbeDNS(ctx context.Context, server netip.Addr, name string, tcpOnly bool) ([]netip.Addr, string, error) {
	if len(name) == 0 || name[len(name)-1] != '.' {
		name += "."
	}
	n, err := dnsmessage.NewName(name)
	if err != nil {
		return nil, "", err
	}
	q := dnsmessage.Question{Name: n, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}
	udpTimeout := dnsUDPTimeout
	if tcpOnly {
		udpTimeout = 0
	}
	p, h, protocol, err := tnet.exchange(ctx, server, q, udpTimeout, dnsTCPTimeout)
	if err != nil {
		return nil, protocol, err
	}
	if err := checkHeader(&p, h); err != nil {
		return nil, protocol, err
	}
	var addrs []netip.Addr
	for {
		rh, err := p.AnswerHeader()
		if err == dnsmessage.ErrSectionDone {
			break
		}
		if err != nil {
			return nil, protocol, errCannotUnmarshalDNSMessage
		}
		if rh.Type != dnsmessage.TypeA {
			if err := p.SkipAnswer(); err != nil {
				return nil, protocol, errCannotUnmarshalDNSMessage
			}
			continue
		}
		a, err := p.AResource()
		if err != nil {
			return nil, protocol, errCannotUnmarshalDNSMessage
		}
		addrs = append(addrs, netip.AddrFrom4(a.A))
	}
	if len(addrs) == 0 {
		return nil, protocol, errors.New("answer has no address")
	}
	return addrs, protocol, nil
}

// ProbeTCP opens a TCP connection to an address, through the tunnel, without DNS. It shows
// whether the tunnel carries any traffic when DNS fails.
func (tnet *Net) ProbeTCP(ctx context.Context, addr netip.AddrPort) error {
	c, err := tnet.DialContextTCPAddrPort(ctx, addr)
	if err != nil {
		if ctx.Err() == context.DeadlineExceeded {
			return errTimeout
		}
		return err
	}
	return c.Close()
}
