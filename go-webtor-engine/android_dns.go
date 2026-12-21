package webtorengine

import (
	"context"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

var (
	dnsMu         sync.RWMutex
	customDNSList []string

	fallbackDNSList = []string{
		"1.1.1.1:53",
		"8.8.8.8:53",
		"9.9.9.9:53",
		"8.8.4.4:53",
		"1.0.0.1:53",
	}

	androidDNSResolver = &net.Resolver{
		PreferGo: true,
		Dial:     androidDNSDial,
	}
)

func init() {
	// CRITICAL FOR ANDROID (GOOS=android / gomobile c-shared):
	// Android does NOT have /etc/resolv.conf, so Go's pure-Go resolver defaults to
	// 127.0.0.1:53 / [::1]:53 ("connection refused"), which breaks ALL DNS resolution
	// for DHT bootstrap nodes, UDP/HTTP trackers, and HTTPS .torrent metadata mirrors!
	// Installing a resilient custom Dialer on net.DefaultResolver fixes every magnet link.
	net.DefaultResolver = androidDNSResolver

	if dt, ok := http.DefaultTransport.(*http.Transport); ok {
		cloned := dt.Clone()
		dialer := &net.Dialer{
			Timeout:   5 * time.Second,
			KeepAlive: 30 * time.Second,
			Resolver:  androidDNSResolver,
		}
		cloned.DialContext = dialer.DialContext
		http.DefaultTransport = cloned
	}
}

// SetDNSServers registers active Android network DNS servers (comma-separated IPs or host:port)
// fetched from ConnectivityManager.getLinkProperties(activeNetwork).dnsServers.
// Public resolvers (1.1.1.1, 8.8.8.8, 9.9.9.9) always remain as automatic fallbacks.
func SetDNSServers(csv string) {
	parts := strings.Split(csv, ",")
	seen := make(map[string]bool, len(parts))
	cleaned := make([]string, 0, len(parts))
	for _, raw := range parts {
		s := strings.TrimSpace(raw)
		if s == "" {
			continue
		}
		// Reject loopback addresses since Android doesn't run a DNS server on 127.0.0.1:53
		if strings.HasPrefix(s, "127.") || s == "::1" || strings.HasPrefix(s, "[::1]") {
			continue
		}
		hostPort := normalizeDNSServer(s)
		if hostPort == "" || seen[hostPort] {
			continue
		}
		seen[hostPort] = true
		cleaned = append(cleaned, hostPort)
	}

	dnsMu.Lock()
	customDNSList = cleaned
	dnsMu.Unlock()
}

func normalizeDNSServer(raw string) string {
	// Already host:port?
	if h, p, err := net.SplitHostPort(raw); err == nil && h != "" && p != "" {
		if ip := net.ParseIP(h); ip != nil {
			return net.JoinHostPort(ip.String(), p)
		}
		return ""
	}
	// Plain IPv4 or IPv6 literal?
	ip := net.ParseIP(strings.Trim(raw, "[]"))
	if ip == nil {
		return ""
	}
	return net.JoinHostPort(ip.String(), "53")
}

func currentDNSServers() []string {
	dnsMu.RLock()
	custom := make([]string, len(customDNSList))
	copy(custom, customDNSList)
	dnsMu.RUnlock()

	out := make([]string, 0, len(custom)+len(fallbackDNSList))
	seen := make(map[string]bool, len(custom)+len(fallbackDNSList))
	for _, s := range custom {
		if !seen[s] {
			seen[s] = true
			out = append(out, s)
		}
	}
	for _, s := range fallbackDNSList {
		if !seen[s] {
			seen[s] = true
			out = append(out, s)
		}
	}
	return out
}

func androidDNSDial(ctx context.Context, network, _ string) (net.Conn, error) {
	servers := currentDNSServers()
	dialNet := network
	if dialNet == "" {
		dialNet = "udp"
	}

	var lastErr error
	for _, srv := range servers {
		d := &net.Dialer{Timeout: 2500 * time.Millisecond}
		conn, err := d.DialContext(ctx, dialNet, srv)
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	// If UDP failed (e.g. restrictive firewall), fall back to TCP DNS on first public resolver
	if strings.HasPrefix(dialNet, "udp") {
		for _, srv := range servers {
			d := &net.Dialer{Timeout: 3000 * time.Millisecond}
			conn, err := d.DialContext(ctx, "tcp", srv)
			if err == nil {
				return conn, nil
			}
			lastErr = err
		}
	}
	return nil, lastErr
}
