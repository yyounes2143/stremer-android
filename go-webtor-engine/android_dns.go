package webtorengine

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	dnsCacheMaxEntries  = 256
	dnsCacheMinTTL      = 30 * time.Second
	dnsCacheMaxTTL      = 5 * time.Minute
	dnsFailCooldown     = 30 * time.Second
	dnsMaxLookupBudget  = 4 * time.Second
	dnsTCPQueryTimeout  = 2 * time.Second
	dnsMaxPointerHops   = 16
	dnsRcodeFormatError = 1
	dnsRcodeServFail    = 2
	dnsRcodeNXDomain    = 3
	dnsRcodeRefused     = 5
)

type dnsServerEntry struct {
	addr        string
	failedUntil atomic.Int64 // UnixNano deadline while server is in cooldown
}

func (e *dnsServerEntry) isHealthy(nowNano int64) bool {
	until := e.failedUntil.Load()
	return until == 0 || nowNano >= until
}

func (e *dnsServerEntry) markFailed() {
	e.failedUntil.Store(time.Now().Add(dnsFailCooldown).UnixNano())
}

func (e *dnsServerEntry) markHealthy() {
	e.failedUntil.Store(0)
}

type dnsCacheEntry struct {
	ips       []net.IP
	expiresAt time.Time
}

var (
	dnsMu              sync.RWMutex
	customDNSList      []string
	mergedDNSAddrs     []string
	mergedDNSEntries   []*dnsServerEntry
	dnsQueryUDPTimeout = 900 * time.Millisecond

	dnsCacheMu sync.Mutex
	dnsCache   = make(map[string]dnsCacheEntry, 64)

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
	rebuildMergedDNSLocked(nil)

	// CRITICAL FOR ANDROID (GOOS=android / gomobile c-shared):
	// Android does NOT have /etc/resolv.conf, so Go's pure-Go resolver defaults to
	// 127.0.0.1:53 / [::1]:53 ("connection refused"), which breaks ALL DNS resolution
	// for DHT bootstrap nodes, UDP/HTTP trackers, and HTTPS .torrent metadata mirrors!
	// Installing a resilient caching/failover resolver and DialContext fixes every magnet link.
	net.DefaultResolver = androidDNSResolver

	if dt, ok := http.DefaultTransport.(*http.Transport); ok {
		cloned := dt.Clone()
		cloned.DialContext = androidDialContext
		cloned.ForceAttemptHTTP2 = true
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
		hostPort := normalizeDNSServer(s)
		if hostPort == "" || seen[hostPort] {
			continue
		}
		seen[hostPort] = true
		cleaned = append(cleaned, hostPort)
	}

	dnsMu.Lock()
	changed := !stringSlicesEqual(customDNSList, cleaned)
	if changed {
		customDNSList = cleaned
		rebuildMergedDNSLocked(cleaned)
	}
	dnsMu.Unlock()

	if changed {
		clearDNSCache()
	}
}

func rebuildMergedDNSLocked(custom []string) {
	total := len(custom) + len(fallbackDNSList)
	addrs := make([]string, 0, total)
	entries := make([]*dnsServerEntry, 0, total)
	seen := make(map[string]bool, total)

	appendUnique := func(srv string) {
		if seen[srv] {
			return
		}
		seen[srv] = true
		addrs = append(addrs, srv)
		entries = append(entries, &dnsServerEntry{addr: srv})
	}
	for _, s := range custom {
		appendUnique(s)
	}
	for _, s := range fallbackDNSList {
		appendUnique(s)
	}
	mergedDNSAddrs = addrs
	mergedDNSEntries = entries
}

func stringSlicesEqual(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func normalizeDNSServer(raw string) string {
	var host, port string
	if h, p, err := net.SplitHostPort(raw); err == nil && h != "" && p != "" {
		host = h
		port = p
	} else {
		host = strings.Trim(raw, "[]")
		port = "53"
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return ""
	}
	// Reject loopback (including IPv4-mapped ::ffff:127.0.0.1) and unspecified addresses (0.0.0.0 / ::)
	if ip.IsLoopback() || ip.IsUnspecified() {
		return ""
	}
	if v4 := ip.To4(); v4 != nil {
		if v4.IsLoopback() || v4.IsUnspecified() {
			return ""
		}
		return net.JoinHostPort(v4.String(), port)
	}
	return net.JoinHostPort(ip.String(), port)
}

// currentDNSServers returns the pre-merged deduplicated DNS server slice with zero allocations.
func currentDNSServers() []string {
	dnsMu.RLock()
	out := mergedDNSAddrs
	dnsMu.RUnlock()
	return out
}

func currentDNSEntries() []*dnsServerEntry {
	dnsMu.RLock()
	out := mergedDNSEntries
	dnsMu.RUnlock()
	return out
}

// orderedDNSEntries returns healthy servers first, followed by servers currently in cooldown.
func orderedDNSEntries() []*dnsServerEntry {
	entries := currentDNSEntries()
	if len(entries) <= 1 {
		return entries
	}
	nowNano := time.Now().UnixNano()
	allHealthy := true
	for _, e := range entries {
		if !e.isHealthy(nowNano) {
			allHealthy = false
			break
		}
	}
	if allHealthy {
		return entries
	}
	ordered := make([]*dnsServerEntry, 0, len(entries))
	for _, e := range entries {
		if e.isHealthy(nowNano) {
			ordered = append(ordered, e)
		}
	}
	for _, e := range entries {
		if !e.isHealthy(nowNano) {
			ordered = append(ordered, e)
		}
	}
	return ordered
}

func clearDNSCache() {
	dnsCacheMu.Lock()
	clear(dnsCache)
	dnsCacheMu.Unlock()
}

func getCachedDNS(host string, now time.Time) ([]net.IP, bool) {
	dnsCacheMu.Lock()
	defer dnsCacheMu.Unlock()
	entry, ok := dnsCache[host]
	if !ok {
		return nil, false
	}
	if now.After(entry.expiresAt) {
		delete(dnsCache, host)
		return nil, false
	}
	return entry.ips, true
}

func putCachedDNS(host string, ips []net.IP, ttl time.Duration, now time.Time) {
	if len(ips) == 0 {
		return
	}
	if ttl < dnsCacheMinTTL {
		ttl = dnsCacheMinTTL
	}
	if ttl > dnsCacheMaxTTL {
		ttl = dnsCacheMaxTTL
	}
	copied := make([]net.IP, len(ips))
	copy(copied, ips)

	dnsCacheMu.Lock()
	defer dnsCacheMu.Unlock()
	if _, exists := dnsCache[host]; !exists && len(dnsCache) >= dnsCacheMaxEntries {
		var oldestKey string
		var oldestExp time.Time
		evictedExpired := false
		for k, v := range dnsCache {
			if now.After(v.expiresAt) {
				delete(dnsCache, k)
				evictedExpired = true
				break
			}
			if oldestKey == "" || v.expiresAt.Before(oldestExp) {
				oldestKey = k
				oldestExp = v.expiresAt
			}
		}
		if !evictedExpired && oldestKey != "" {
			delete(dnsCache, oldestKey)
		}
	}
	dnsCache[host] = dnsCacheEntry{
		ips:       copied,
		expiresAt: now.Add(ttl),
	}
}

func androidDialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		d := &net.Dialer{Timeout: 4 * time.Second, KeepAlive: 30 * time.Second, Resolver: androidDNSResolver}
		return d.DialContext(ctx, network, addr)
	}
	if ip := net.ParseIP(host); ip != nil {
		d := &net.Dialer{Timeout: 4 * time.Second, KeepAlive: 30 * time.Second}
		return d.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
	}

	ips, err := lookupIPsWithFailover(ctx, host)
	if err != nil || len(ips) == 0 {
		// Last-chance fallback to standard resolver if custom query failed unexpectedly
		d := &net.Dialer{Timeout: 4 * time.Second, KeepAlive: 30 * time.Second, Resolver: androidDNSResolver}
		return d.DialContext(ctx, network, addr)
	}

	var lastErr error
	for _, ip := range ips {
		d := &net.Dialer{Timeout: 2500 * time.Millisecond, KeepAlive: 30 * time.Second}
		conn, dialErr := d.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
		if dialErr == nil {
			return conn, nil
		}
		lastErr = dialErr
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
	}
	return nil, lastErr
}

// lookupIPsWithFailover resolves host using real UDP DNS queries (not local connect()-only checks),
// rotating past dead/timeout/SERVFAIL servers into public fallbacks, with TCP fallback and TTL caching.
func lookupIPsWithFailover(parentCtx context.Context, host string) ([]net.IP, error) {
	clean := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	if clean == "" {
		return nil, errors.New("empty dns hostname")
	}
	if ip := net.ParseIP(clean); ip != nil {
		return []net.IP{ip}, nil
	}

	now := time.Now()
	if cached, ok := getCachedDNS(clean, now); ok {
		return cached, nil
	}

	ctx := parentCtx
	if _, hasDeadline := parentCtx.Deadline(); !hasDeadline {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(parentCtx, dnsMaxLookupBudget)
		defer cancel()
	}

	entries := orderedDNSEntries()
	if len(entries) == 0 {
		return nil, errors.New("no dns servers configured")
	}

	ips, ttl, err := queryDNSServers(ctx, entries, clean, 1) // A (IPv4)
	if err == nil && len(ips) > 0 {
		putCachedDNS(clean, ips, ttl, time.Now())
		return ips, nil
	}
	// If A returned NOERROR with 0 answers (e.g. IPv6-only host), try AAAA (28)
	if err == nil && len(ips) == 0 && ctx.Err() == nil {
		ips6, ttl6, err6 := queryDNSServers(ctx, entries, clean, 28)
		if err6 == nil && len(ips6) > 0 {
			putCachedDNS(clean, ips6, ttl6, time.Now())
			return ips6, nil
		}
		if err6 != nil {
			err = err6
		}
	}
	if err == nil {
		err = errors.New("no dns records found for " + clean)
	}
	return nil, err
}

func queryDNSServers(ctx context.Context, entries []*dnsServerEntry, host string, qtype uint16) ([]net.IP, time.Duration, error) {
	var lastErr error
	var truncated bool

	// Phase 1: Real UDP DNS query with fast per-server timeout and automatic failover
	for _, entry := range entries {
		if ctx.Err() != nil {
			return nil, 0, ctx.Err()
		}
		ips, ttl, tc, err := exchangeDNSUDP(ctx, entry.addr, host, qtype, dnsQueryUDPTimeout)
		if err == nil {
			entry.markHealthy()
			if tc {
				truncated = true
				break
			}
			return ips, ttl, nil
		}
		if errors.Is(err, errDNSNXDomain) {
			entry.markHealthy()
			return nil, 0, err
		}
		entry.markFailed()
		lastErr = err
	}

	// Phase 2: TCP DNS fallback (if UDP responses truncated or every UDP server timed out/failed)
	if truncated || lastErr != nil {
		for _, entry := range entries {
			if ctx.Err() != nil {
				return nil, 0, ctx.Err()
			}
			ips, ttl, err := exchangeDNSTCP(ctx, entry.addr, host, qtype, dnsTCPQueryTimeout)
			if err == nil {
				entry.markHealthy()
				return ips, ttl, nil
			}
			if errors.Is(err, errDNSNXDomain) {
				entry.markHealthy()
				return nil, 0, err
			}
			entry.markFailed()
			lastErr = err
		}
	}
	return nil, 0, lastErr
}

var (
	errDNSNXDomain = errors.New("dns nxdomain")
	errDNSBadRcode = errors.New("dns error rcode")
)

func exchangeDNSUDP(ctx context.Context, server, host string, qtype uint16, timeout time.Duration) ([]net.IP, time.Duration, bool, error) {
	txID, query, err := buildDNSQuery(host, qtype)
	if err != nil {
		return nil, 0, false, err
	}
	deadline := time.Now().Add(timeout)
	if ctxDL, ok := ctx.Deadline(); ok && ctxDL.Before(deadline) {
		deadline = ctxDL
	}
	d := &net.Dialer{Deadline: deadline}
	conn, err := d.DialContext(ctx, "udp", server)
	if err != nil {
		return nil, 0, false, err
	}
	defer conn.Close()
	_ = conn.SetDeadline(deadline)

	if _, err := conn.Write(query); err != nil {
		return nil, 0, false, err
	}
	buf := make([]byte, 1500)
	n, err := conn.Read(buf)
	if err != nil {
		return nil, 0, false, err
	}
	return parseDNSResponse(buf[:n], txID, qtype)
}

func exchangeDNSTCP(ctx context.Context, server, host string, qtype uint16, timeout time.Duration) ([]net.IP, time.Duration, error) {
	txID, query, err := buildDNSQuery(host, qtype)
	if err != nil {
		return nil, 0, err
	}
	deadline := time.Now().Add(timeout)
	if ctxDL, ok := ctx.Deadline(); ok && ctxDL.Before(deadline) {
		deadline = ctxDL
	}
	d := &net.Dialer{Deadline: deadline}
	conn, err := d.DialContext(ctx, "tcp", server)
	if err != nil {
		return nil, 0, err
	}
	defer conn.Close()
	_ = conn.SetDeadline(deadline)

	frame := make([]byte, 2+len(query))
	binary.BigEndian.PutUint16(frame[:2], uint16(len(query)))
	copy(frame[2:], query)
	if _, err := conn.Write(frame); err != nil {
		return nil, 0, err
	}
	var lenBuf [2]byte
	if _, err := io.ReadFull(conn, lenBuf[:]); err != nil {
		return nil, 0, err
	}
	msgLen := int(binary.BigEndian.Uint16(lenBuf[:]))
	if msgLen < 12 || msgLen > 65535 {
		return nil, 0, errors.New("invalid tcp dns message length")
	}
	resp := make([]byte, msgLen)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, 0, err
	}
	ips, ttl, _, err := parseDNSResponse(resp, txID, qtype)
	return ips, ttl, err
}

func buildDNSQuery(host string, qtype uint16) (uint16, []byte, error) {
	var idBytes [2]byte
	if _, err := rand.Read(idBytes[:]); err != nil {
		return 0, nil, err
	}
	txID := binary.BigEndian.Uint16(idBytes[:])

	var buf bytes.Buffer
	buf.Grow(64)
	header := make([]byte, 12)
	binary.BigEndian.PutUint16(header[0:2], txID)
	binary.BigEndian.PutUint16(header[2:4], 0x0100) // RD (recursion desired)
	binary.BigEndian.PutUint16(header[4:6], 1)      // QDCOUNT = 1
	buf.Write(header)

	labels := strings.Split(host, ".")
	for _, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return 0, nil, errors.New("invalid dns label")
		}
		buf.WriteByte(byte(len(label)))
		buf.WriteString(label)
	}
	buf.WriteByte(0)

	var tail [4]byte
	binary.BigEndian.PutUint16(tail[0:2], qtype)
	binary.BigEndian.PutUint16(tail[2:4], 1) // IN class
	buf.Write(tail[:])
	return txID, buf.Bytes(), nil
}

func parseDNSResponse(msg []byte, expectedID, qtype uint16) ([]net.IP, time.Duration, bool, error) {
	if len(msg) < 12 {
		return nil, 0, false, errors.New("short dns response")
	}
	if binary.BigEndian.Uint16(msg[0:2]) != expectedID {
		return nil, 0, false, errors.New("dns transaction id mismatch")
	}
	flags := binary.BigEndian.Uint16(msg[2:4])
	if flags&0x8000 == 0 {
		return nil, 0, false, errors.New("not a dns response")
	}
	truncated := flags&0x0200 != 0
	rcode := flags & 0x000F
	switch rcode {
	case 0:
	case dnsRcodeNXDomain:
		return nil, 0, truncated, errDNSNXDomain
	case dnsRcodeFormatError, dnsRcodeServFail, dnsRcodeRefused:
		return nil, 0, truncated, errDNSBadRcode
	default:
		return nil, 0, truncated, errors.New("dns rcode " + strconv.Itoa(int(rcode)))
	}

	qdCount := int(binary.BigEndian.Uint16(msg[4:6]))
	anCount := int(binary.BigEndian.Uint16(msg[6:8]))

	off := 12
	for i := 0; i < qdCount; i++ {
		next, ok := skipDNSName(msg, off)
		if !ok || next+4 > len(msg) {
			return nil, 0, truncated, errors.New("malformed dns question")
		}
		off = next + 4
	}

	var ips []net.IP
	minTTL := dnsCacheMaxTTL
	for i := 0; i < anCount; i++ {
		next, ok := skipDNSName(msg, off)
		if !ok || next+10 > len(msg) {
			return nil, 0, truncated, errors.New("malformed dns answer header")
		}
		rType := binary.BigEndian.Uint16(msg[next : next+2])
		rClass := binary.BigEndian.Uint16(msg[next+2 : next+4])
		rTTL := time.Duration(binary.BigEndian.Uint32(msg[next+4:next+8])) * time.Second
		rdLen := int(binary.BigEndian.Uint16(msg[next+8 : next+10]))
		off = next + 10
		if off+rdLen > len(msg) {
			return nil, 0, truncated, errors.New("malformed dns rdata")
		}
		if rClass == 1 && rType == qtype {
			if qtype == 1 && rdLen == 4 {
				ip := make(net.IP, 4)
				copy(ip, msg[off:off+4])
				ips = append(ips, ip)
				if rTTL < minTTL {
					minTTL = rTTL
				}
			} else if qtype == 28 && rdLen == 16 {
				ip := make(net.IP, 16)
				copy(ip, msg[off:off+16])
				ips = append(ips, ip)
				if rTTL < minTTL {
					minTTL = rTTL
				}
			}
		}
		off += rdLen
	}
	return ips, minTTL, truncated, nil
}

func skipDNSName(msg []byte, off int) (int, bool) {
	hops := 0
	for {
		if off >= len(msg) {
			return 0, false
		}
		l := int(msg[off])
		if l == 0 {
			return off + 1, true
		}
		if l&0xC0 == 0xC0 {
			if off+1 >= len(msg) {
				return 0, false
			}
			// Pointer ends this encoded name in the packet stream; validate target jump depth only.
			if hops >= dnsMaxPointerHops {
				return 0, false
			}
			return off + 2, true
		}
		if l&0xC0 != 0 {
			return 0, false
		}
		off += 1 + l
		if off > len(msg) {
			return 0, false
		}
		hops++
		if hops > dnsMaxPointerHops*8 {
			return 0, false
		}
	}
}

// healthTrackedDNSConn wraps UDP DNS connections returned to Go's net.Resolver.
// Because UDP DialContext succeeds locally without sending packets, we detect query timeouts,
// network errors, and SERVFAIL/REFUSED responses on Read and place the dead server into cooldown
// so subsequent resolver retries automatically rotate to healthy fallback resolvers.
type healthTrackedDNSConn struct {
	net.Conn
	entry *dnsServerEntry
}

func (c *healthTrackedDNSConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if err != nil {
		c.entry.markFailed()
		return n, err
	}
	if n >= 12 {
		flags := binary.BigEndian.Uint16(p[2:4])
		rcode := flags & 0x000F
		if rcode == dnsRcodeServFail || rcode == dnsRcodeRefused {
			c.entry.markFailed()
		} else {
			c.entry.markHealthy()
		}
	}
	return n, nil
}

func androidDNSDial(ctx context.Context, network, _ string) (net.Conn, error) {
	entries := orderedDNSEntries()
	dialNet := network
	if dialNet == "" {
		dialNet = "udp"
	}

	budgetCtx := ctx
	if _, hasDeadline := ctx.Deadline(); !hasDeadline {
		var cancel context.CancelFunc
		budgetCtx, cancel = context.WithTimeout(ctx, dnsMaxLookupBudget)
		defer cancel()
	}

	var lastErr error
	for _, entry := range entries {
		if budgetCtx.Err() != nil {
			return nil, budgetCtx.Err()
		}
		d := &net.Dialer{Timeout: 1000 * time.Millisecond}
		conn, err := d.DialContext(budgetCtx, dialNet, entry.addr)
		if err == nil {
			if strings.HasPrefix(dialNet, "udp") {
				return &healthTrackedDNSConn{Conn: conn, entry: entry}, nil
			}
			return conn, nil
		}
		entry.markFailed()
		lastErr = err
	}
	// If UDP failed (e.g. restrictive firewall / no UDP route), fall back to TCP DNS
	if strings.HasPrefix(dialNet, "udp") {
		for _, entry := range entries {
			if budgetCtx.Err() != nil {
				return nil, budgetCtx.Err()
			}
			d := &net.Dialer{Timeout: dnsTCPQueryTimeout}
			conn, err := d.DialContext(budgetCtx, "tcp", entry.addr)
			if err == nil {
				return conn, nil
			}
			entry.markFailed()
			lastErr = err
		}
	}
	return nil, lastErr
}
